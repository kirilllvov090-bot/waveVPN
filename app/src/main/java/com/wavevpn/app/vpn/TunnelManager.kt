package com.wavevpn.app.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.wavevpn.app.data.preferences.SettingsDataStore
import com.wavevpn.app.data.repository.SubscriptionRepository
import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.ConnectionState
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.usecase.AutoSelectResult
import com.wavevpn.app.domain.usecase.AutoSelectServerUseCase
import com.wavevpn.app.widget.WaveWidgetStyle
import com.wavevpn.app.widget.WaveWidgetUpdater
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Central VPN tunnel coordinator linking UI, WaveVpnService, Auto-Selection (France, Except-Moscow, Global),
 * instant non-blocking cancellation, live failover, subscription hot-reload, and split tunneling reconfiguration.
 */
@Singleton
class TunnelManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsDataStore: SettingsDataStore,
    private val subscriptionRepository: SubscriptionRepository,
    private val autoSelectServerUseCase: AutoSelectServerUseCase,
    val xrayCoreWrapper: XrayCoreWrapper
) {
    companion object {
        private const val AUTO_SELECT_TIMEOUT_MS = 22_000L
        private const val MANUAL_SELECT_TIMEOUT_MS = 5_000L
        private const val OVERALL_CONNECT_WATCHDOG_MS = 32_000L
        private const val SERVICE_CONNECT_WATCHDOG_MS = 16_000L
        private const val FAILED_SERVER_TTL_MS = 5 * 60_000L
        private const val MAX_FAILOVERS_PER_WINDOW = 5
        private const val FAILOVER_WINDOW_MS = 2 * 60_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectGeneration = AtomicLong(0L)
    private val lastConnectRequestMs = AtomicLong(0L)
    private val jobLock = Any()
    private val serviceDispatchLock = Any()
    private var activeConnectJob: Job? = null
    private var reapplySettingsJob: Job? = null
    private var connectWatchdogJob: Job? = null

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _activeServer = MutableStateFlow<ServerNode?>(null)
    val activeServer: StateFlow<ServerNode?> = _activeServer.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    // Remember recently failed servers with a 5-minute TTL so failover never ping-pongs A -> B -> A
    private val failedServerTimestamps = ConcurrentHashMap<String, Long>()
    private val failoverBurstCount = AtomicInteger(0)
    private val failoverWindowStartMs = AtomicLong(0L)

    @Volatile
    private var activeServiceIsAwg: Boolean = false

    @Volatile
    private var xrayServiceStarted: Boolean = false

    @Volatile
    private var awgServiceStarted: Boolean = false

    @Volatile
    private var serviceLaunchInFlight: Boolean = false

    @Volatile
    private var pendingAwgServer: ServerNode? = null

    @Volatile
    private var pendingAwgMode: SelectionMode = SelectionMode.MANUAL

    private val awgStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val generation = intent.getLongExtra(AmneziaWgVpnService.EXTRA_CONNECT_GENERATION, 0L)
            when (action) {
                AmneziaWgVpnService.BROADCAST_CONNECTED -> {
                    if (generation != 0L && !isCurrentGeneration(generation)) {
                        val stateNow = _connectionState.value
                        if (stateNow is ConnectionState.Disconnected ||
                            stateNow is ConnectionState.Disconnecting ||
                            stateNow is ConnectionState.Error
                        ) {
                            sendDisconnectIntent(connectGeneration.get())
                        }
                        return
                    }
                    val srv = pendingAwgServer ?: _activeServer.value ?: return
                    val coreLabel = intent.getStringExtra(AmneziaWgVpnService.EXTRA_CORE_LABEL) ?: "AmneziaWG"
                    onServiceConnected(srv, pendingAwgMode, coreLabel, generation)
                }
                AmneziaWgVpnService.BROADCAST_STATS -> {
                    if (generation != 0L && !isCurrentGeneration(generation)) return
                    onServiceStatsUpdated(
                        downloadSpeedBps = intent.getLongExtra(AmneziaWgVpnService.EXTRA_DOWN_BPS, 0L),
                        uploadSpeedBps = intent.getLongExtra(AmneziaWgVpnService.EXTRA_UP_BPS, 0L),
                        totalRxBytes = intent.getLongExtra(AmneziaWgVpnService.EXTRA_TOTAL_RX, 0L),
                        totalTxBytes = intent.getLongExtra(AmneziaWgVpnService.EXTRA_TOTAL_TX, 0L)
                    )
                }
                AmneziaWgVpnService.BROADCAST_DISCONNECTED -> {
                    val err = intent.getStringExtra(AmneziaWgVpnService.EXTRA_ERROR_MESSAGE)
                    val forceExternal = intent.getBooleanExtra(AmneziaWgVpnService.EXTRA_FORCE_DISCONNECT, false)
                    if (forceExternal) {
                        onExternalDisconnectRequested(err)
                    } else {
                        onServiceDisconnected(err, generation)
                    }
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(AmneziaWgVpnService.BROADCAST_CONNECTED)
            addAction(AmneziaWgVpnService.BROADCAST_STATS)
            addAction(AmneziaWgVpnService.BROADCAST_DISCONNECTED)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                awgStatusReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure { err ->
            Timber.w(err, "Failed to register AWG IPC receiver")
        }

        // Synchronously restore active VPN state BEFORE first UI frame if Android's VPN transport
        // is already up (e.g., app reopened after process kill while VPN remained active)
        restoreActiveSessionIfVpnRunningSync()

        // Pre-warm native LibXray runtime off the main thread after startup so the very first
        // Connect tap runs silky-smooth wave animations without a Go-runtime initialization hitch
        scope.launch {
            delay(450L)
            xrayCoreWrapper.warmUpNativeCore()
        }

        // Keep Android Quick Settings tile & home screen widgets synchronized with live VPN state transitions
        scope.launch {
            var lastTileKey: String? = null
            var lastMonitorStatsPushMs = 0L
            _connectionState.collect { state ->
                val tileKey = when (state) {
                    is ConnectionState.Connected -> "CONNECTED:${state.server.id}"
                    is ConnectionState.Connecting -> "CONNECTING:${state.targetServer?.id.orEmpty()}:${state.statusHint}"
                    is ConnectionState.Disconnecting -> "DISCONNECTING"
                    is ConnectionState.Disconnected -> "DISCONNECTED"
                    is ConnectionState.Error -> "ERROR:${state.message}"
                }
                if (tileKey != lastTileKey) {
                    lastTileKey = tileKey
                    lastMonitorStatsPushMs = System.currentTimeMillis()
                    WaveVpnTileService.requestTileUpdate(context)
                    WaveWidgetUpdater.requestUpdateAll(context)
                } else if (state is ConnectionState.Connected && WaveWidgetUpdater.hasActiveMonitorWidgets(context)) {
                    val now = System.currentTimeMillis()
                    if (now - lastMonitorStatsPushMs >= 2_000L) {
                        lastMonitorStatsPushMs = now
                        WaveWidgetUpdater.requestUpdateStyle(context, WaveWidgetStyle.MONITOR)
                    }
                }
            }
        }

        // Sync home screen widgets immediately when user picks another server, auto-mode, or theme in the app
        scope.launch {
            settingsDataStore.settingsFlow
                .map { s ->
                    listOf(
                        s.selectionMode,
                        s.selectedServerId,
                        s.autoCountryCode,
                        s.selectedCustomAutoId,
                        s.themeMode,
                        s.customAutoSelectGroups,
                        s.nonMoscowExcludedServerNames
                    )
                }
                .distinctUntilChanged()
                .collect {
                    WaveWidgetUpdater.requestUpdateAll(context)
                }
        }

        // Sync home screen widgets when subscription servers or ping/favorite status change (throttled
        // so bulk ping sweeps never storm AppWidget IPC broadcasts)
        scope.launch {
            subscriptionRepository.serversFlow
                .map { list ->
                    Triple(
                        list.size,
                        list.count { it.isFavorite },
                        list.take(24).map { "${it.id}:${it.name}:${it.latencyMs}" }
                    )
                }
                .distinctUntilChanged()
                .conflate()
                .collect {
                    WaveWidgetUpdater.requestUpdateAll(context)
                    delay(1_200L)
                }
        }
    }

    fun prepareVpnIntent(): Intent? = VpnService.prepare(context)

    fun clearBanner() {
        _statusBanner.value = null
    }

    internal fun isCurrentGeneration(generation: Long): Boolean =
        connectGeneration.get() == generation

    fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        if (activeCaps != null && activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return true
        }
        // Fallback during mobile cellular handoffs or dual-SIM switches when activeNetwork is transitioning
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }

    fun connect(forceServerId: String? = null) {
        resetFailoverHistory()
        launchConnectJob { generation ->
            connectInternal(
                generation = generation,
                forceServerId = forceServerId,
                isFailover = false
            )
        }
    }

    private fun resetFailoverHistory() {
        failedServerTimestamps.clear()
        failoverBurstCount.set(0)
        failoverWindowStartMs.set(0L)
    }

    private fun activeFailedServerIds(nowMs: Long = SystemClock.elapsedRealtime()): Set<String> {
        val expired = mutableListOf<String>()
        val active = HashSet<String>()
        for ((id, failedAt) in failedServerTimestamps) {
            if (nowMs - failedAt > FAILED_SERVER_TTL_MS) {
                expired.add(id)
            } else {
                active.add(id)
            }
        }
        expired.forEach { failedServerTimestamps.remove(it) }
        return active
    }

    /**
     * Triggered by the Home screen circular refresh button:
     * Re-evaluates the current mode (excluding the currently active server when alternatives exist
     * so users can instantly rotate away from a lagging node) and reconnects cleanly.
     */
    fun refreshOrSwitchServer() {
        val currentActiveId = (_connectionState.value as? ConnectionState.Connected)?.server?.id
            ?: _activeServer.value?.id
        launchConnectJob { generation ->
            val settings = settingsDataStore.getCurrentSettings()
            val extraExclusions = if (settings.selectionMode != SelectionMode.MANUAL && currentActiveId != null) {
                setOf(currentActiveId)
            } else {
                emptySet()
            }
            connectInternal(
                generation = generation,
                forceServerId = if (settings.selectionMode == SelectionMode.MANUAL) {
                    currentActiveId ?: settings.selectedServerId
                } else {
                    null
                },
                isFailover = false,
                extraExclusions = extraExclusions
            )
        }
    }

    /**
     * Immediately cancels any in-flight connection/auto-selection/reapply attempt (never blocked on mutex!)
     * and reliably tears down BOTH VPN services so a stuck tunnel can never remain active.
     */
    fun disconnect() {
        val cancelGeneration: Long
        val shouldDispatchStop: Boolean
        synchronized(serviceDispatchLock) {
            cancelGeneration = connectGeneration.incrementAndGet()
            synchronized(jobLock) {
                activeConnectJob?.cancel()
                activeConnectJob = null
                reapplySettingsJob?.cancel()
                reapplySettingsJob = null
                connectWatchdogJob?.cancel()
                connectWatchdogJob = null
            }

            val previousState = _connectionState.value
            val hasLingeringVpn = xrayServiceStarted ||
                awgServiceStarted ||
                activeServiceIsAwg ||
                serviceLaunchInFlight ||
                isVpnTransportActive()
            pendingAwgServer = null
            serviceLaunchInFlight = false
            settingsDataStore.cacheActiveSessionSync(connected = false)

            when (previousState) {
                is ConnectionState.Disconnected -> {
                    shouldDispatchStop = hasLingeringVpn
                }
                is ConnectionState.Connecting,
                is ConnectionState.Error -> {
                    // Instant cancellation feedback for the user
                    _connectionState.value = ConnectionState.Disconnected
                    _statusBanner.value = null
                    _activeServer.value = null
                    shouldDispatchStop = true
                }
                is ConnectionState.Connected -> {
                    _connectionState.value = ConnectionState.Disconnecting
                    _activeServer.value = null
                    shouldDispatchStop = true
                }
                is ConnectionState.Disconnecting -> {
                    _activeServer.value = null
                    shouldDispatchStop = true
                }
            }

            // Dispatch ACTION_DISCONNECT synchronously under serviceDispatchLock so no concurrent
            // startVpnService() can ever enqueue ACTION_CONNECT after ACTION_DISCONNECT!
            if (shouldDispatchStop) {
                sendDisconnectIntentLocked(cancelGeneration)
            }
        }

        if (!shouldDispatchStop) return

        scope.launch {
            if (isCurrentGeneration(cancelGeneration)) {
                runCatching { settingsDataStore.setLastConnectedState(false) }
            }
            delay(300L)
            if (isCurrentGeneration(cancelGeneration) &&
                _connectionState.value is ConnectionState.Disconnecting
            ) {
                _connectionState.value = ConnectionState.Disconnected
            }
            // Multi-stage post-cancel watchdog: catches late-arriving TUN creation or hung native teardown
            delay(450L)
            if (isCurrentGeneration(cancelGeneration) && isVpnTransportActive()) {
                Timber.w("VPN transport still active 750ms after cancel; resending disconnect")
                sendDisconnectIntent(cancelGeneration)
            }
            delay(950L)
            if (isCurrentGeneration(cancelGeneration) && isVpnTransportActive()) {
                Timber.w("VPN transport still active 1.7s after cancel; forcing service stop")
                sendDisconnectIntent(cancelGeneration)
                forceStopBothServices()
            }
            delay(1500L)
            if (isCurrentGeneration(cancelGeneration) && isVpnTransportActive()) {
                Timber.w("VPN transport still active 3.2s after cancel; repeating force service stop")
                sendDisconnectIntent(cancelGeneration)
                forceStopBothServices()
            }
        }
    }

    /**
     * Called when disconnect is initiated externally (notification button or system VPN revoke)
     * so any in-flight connect or settings-reapply job is cancelled immediately.
     */
    internal fun onExternalDisconnectRequested(errorMessage: String? = null) {
        synchronized(serviceDispatchLock) {
            connectGeneration.incrementAndGet()
            synchronized(jobLock) {
                activeConnectJob?.cancel()
                activeConnectJob = null
                reapplySettingsJob?.cancel()
                reapplySettingsJob = null
                connectWatchdogJob?.cancel()
                connectWatchdogJob = null
            }
            pendingAwgServer = null
            xrayServiceStarted = false
            awgServiceStarted = false
            activeServiceIsAwg = false
            serviceLaunchInFlight = false
            _activeServer.value = null
            settingsDataStore.cacheActiveSessionSync(connected = false)
            _connectionState.value = if (errorMessage != null) {
                ConnectionState.Error(errorMessage)
            } else {
                ConnectionState.Disconnected
            }
            _statusBanner.value = errorMessage
        }
        scope.launch {
            runCatching { settingsDataStore.setLastConnectedState(false) }
        }
    }

    fun connectWithMode(
        mode: SelectionMode,
        serverId: String? = null,
        autoCountryCode: String? = null,
        customAutoId: String? = null
    ) {
        resetFailoverHistory()
        launchConnectJob { generation ->
            settingsDataStore.setSelectionMode(mode, serverId, autoCountryCode, customAutoId)
            connectInternal(
                generation = generation,
                forceServerId = serverId,
                isFailover = false
            )
        }
    }

    fun selectModeOnly(
        mode: SelectionMode,
        serverId: String? = null,
        autoCountryCode: String? = null,
        customAutoId: String? = null
    ) {
        synchronized(jobLock) {
            reapplySettingsJob?.cancel()
            reapplySettingsJob = null
        }
        resetFailoverHistory()
        scope.launch {
            settingsDataStore.setSelectionMode(mode, serverId, autoCountryCode, customAutoId)
        }
    }

    fun switchModeAndReconnectIfActive(
        mode: SelectionMode,
        serverId: String? = null,
        autoCountryCode: String? = null,
        customAutoId: String? = null,
        targetServer: ServerNode? = null
    ) {
        val currentState = _connectionState.value
        val isCurrentlyActive = currentState is ConnectionState.Connected ||
            currentState is ConnectionState.Connecting
        val isAlreadyConnectedToSameManual = currentState is ConnectionState.Connected &&
            mode == SelectionMode.MANUAL &&
            serverId != null &&
            currentState.mode == SelectionMode.MANUAL &&
            currentState.server.id == serverId
        val isAlreadyConnectingToSameManual = currentState is ConnectionState.Connecting &&
            mode == SelectionMode.MANUAL &&
            serverId != null &&
            currentState.targetServer?.id == serverId
        if (isCurrentlyActive && !isAlreadyConnectedToSameManual && !isAlreadyConnectingToSameManual) {
            // Update active target synchronously on frame 0 so the old server immediately
            // un-highlights and ONLY the newly tapped server highlights (zero double-highlight!).
            _statusBanner.value = null
            if (targetServer != null) {
                _activeServer.value = targetServer
                _connectionState.value = ConnectionState.Connecting(
                    statusHint = "Подключение к ${targetServer.flagEmoji} ${targetServer.name}…",
                    targetServer = targetServer
                )
            } else {
                _activeServer.value = null
                _connectionState.value = ConnectionState.Connecting(
                    statusHint = "Переключение…",
                    targetServer = null
                )
            }
            resetFailoverHistory()
            launchConnectJob { generation ->
                settingsDataStore.setSelectionMode(mode, serverId, autoCountryCode, customAutoId)
                connectInternal(
                    generation = generation,
                    forceServerId = serverId,
                    isFailover = false
                )
            }
        } else if (!isCurrentlyActive) {
            synchronized(jobLock) {
                reapplySettingsJob?.cancel()
                reapplySettingsJob = null
            }
            resetFailoverHistory()
            scope.launch {
                settingsDataStore.setSelectionMode(mode, serverId, autoCountryCode, customAutoId)
            }
        }
    }

    /**
     * Called automatically after background or swipe subscription refresh.
     * Re-evaluates Auto-France / Auto-Country / Auto-Global / Custom Auto or updates active server config seamlessly (matching by ID or name).
     */
    fun onSubscriptionsUpdated(changed: Boolean) {
        if (!changed) return
        scope.launch {
            val current = _connectionState.value
            if (current !is ConnectionState.Connected) return@launch
            Timber.d("Subscriptions changed while connected; re-evaluating active server")
            val settings = settingsDataStore.getCurrentSettings()
            when (settings.selectionMode) {
                SelectionMode.AUTO_FRANCE,
                SelectionMode.AUTO_COUNTRY,
                SelectionMode.AUTO_EXCEPT_MOSCOW,
                SelectionMode.AUTO_GLOBAL,
                SelectionMode.AUTO_CUSTOM -> {
                    _statusBanner.value = "Подписка обновлена — подбираем лучший сервер…"
                    launchConnectJob { generation ->
                        connectInternal(
                            generation = generation,
                            forceServerId = null,
                            isFailover = false,
                            seamless = true
                        )
                    }
                }
                SelectionMode.MANUAL -> {
                    val refreshed = subscriptionRepository.getServerById(current.server.id)
                        ?: subscriptionRepository.findServerByNormalizedName(current.server.name)
                    if (refreshed != null && refreshed.rawUri != current.server.rawUri) {
                        if (refreshed.id != current.server.id) {
                            settingsDataStore.setSelectionMode(SelectionMode.MANUAL, refreshed.id)
                        }
                        _statusBanner.value = "Конфигурация сервера обновлена — переподключаем…"
                        launchConnectJob { generation ->
                            connectInternal(
                                generation = generation,
                                forceServerId = refreshed.id,
                                isFailover = false,
                                seamless = true
                            )
                        }
                    } else if (refreshed == null) {
                        _statusBanner.value = "Текущий сервер удалён из подписки — автоподбор…"
                        launchConnectJob { generation ->
                            connectInternal(
                                generation = generation,
                                forceServerId = null,
                                isFailover = true,
                                seamless = true
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Background failover triggered by WaveVpnService watchdog on connection drop.
     */
    fun triggerFailover(failedServerId: String) {
        scope.launch {
            val settings = settingsDataStore.getCurrentSettings()
            if (!settings.autoFailover) return@launch
            if (_connectionState.value !is ConnectionState.Connected) return@launch

            val now = SystemClock.elapsedRealtime()
            val windowStart = failoverWindowStartMs.get()
            if (windowStart == 0L || now - windowStart > FAILOVER_WINDOW_MS) {
                failoverWindowStartMs.set(now)
                failoverBurstCount.set(1)
            } else {
                val count = failoverBurstCount.incrementAndGet()
                if (count > MAX_FAILOVERS_PER_WINDOW) {
                    Timber.w("Failover burst limit (%d) reached; disconnecting cleanly to avoid loop", MAX_FAILOVERS_PER_WINDOW)
                    _statusBanner.value = "Не удалось найти стабильный сервер. Проверьте сеть и попробуйте снова."
                    disconnect()
                    return@launch
                }
            }

            Timber.w("Failover triggered for server %s", failedServerId)
            failedServerTimestamps[failedServerId] = now
            _statusBanner.value = "Обрыв связи — переключаемся на следующий быстрый сервер…"
            launchConnectJob { generation ->
                connectInternal(
                    generation = generation,
                    forceServerId = null,
                    isFailover = true,
                    seamless = true
                )
            }
        }
    }

    /**
     * Re-applies Split Tunneling or Mobile Network (IPv6 / TLS Fragment) settings reliably
     * when modified while connected or connecting. Debounced so tapping multiple app checkboxes
     * in Split Tunneling coalesces into ONE clean, serialized TUN rebuild with a fresh generation.
     */
    fun applySplitTunnelingIfConnected() {
        applyTunnelSettingsIfConnected()
    }

    fun applyTunnelSettingsIfConnected() {
        synchronized(jobLock) {
            reapplySettingsJob?.cancel()
            reapplySettingsJob = scope.launch {
                delay(550L)
                val current = _connectionState.value
                val (targetServer, targetMode) = when (current) {
                    is ConnectionState.Connected -> current.server to current.mode
                    is ConnectionState.Connecting -> {
                        val srv = current.targetServer ?: _activeServer.value
                        val settings = settingsDataStore.getCurrentSettings()
                        if (srv != null) srv to settings.selectionMode else return@launch
                    }
                    else -> return@launch
                }
                val gen = connectGeneration.incrementAndGet()
                val settings = settingsDataStore.getCurrentSettings()
                startVpnService(targetServer, targetMode, gen, settings)
            }
        }
    }

    internal fun onServiceConnected(
        server: ServerNode,
        mode: SelectionMode,
        coreLabel: String,
        generation: Long = 0L
    ) {
        if (generation != 0L && !isCurrentGeneration(generation)) {
            Timber.d("Ignoring stale onServiceConnected for cancelled generation #%d", generation)
            // Only send disconnect if user is actually disconnected/disconnecting/error;
            // NEVER fire ACTION_DISCONNECT if a newer generation is already Connecting/Connected!
            val stateNow = _connectionState.value
            if (stateNow is ConnectionState.Disconnected ||
                stateNow is ConnectionState.Disconnecting ||
                stateNow is ConnectionState.Error
            ) {
                sendDisconnectIntent(connectGeneration.get())
            }
            return
        }
        synchronized(jobLock) {
            connectWatchdogJob?.cancel()
            connectWatchdogJob = null
        }
        serviceLaunchInFlight = false
        failedServerTimestamps.remove(server.id)
        _activeServer.value = server
        _statusBanner.value = null
        val connectedAt = System.currentTimeMillis()
        _connectionState.value = ConnectionState.Connected(
            server = server,
            mode = mode,
            connectedSinceMs = connectedAt,
            coreEngineLabel = coreLabel
        )
        settingsDataStore.cacheActiveSessionSync(
            connected = true,
            server = server,
            mode = mode,
            connectedSinceMs = connectedAt,
            coreLabel = coreLabel
        )
        scope.launch {
            if (generation == 0L || isCurrentGeneration(generation)) {
                runCatching { settingsDataStore.setLastConnectedState(true) }
            }
        }
    }

    internal fun onServiceStatsUpdated(
        downloadSpeedBps: Long,
        uploadSpeedBps: Long,
        totalRxBytes: Long,
        totalTxBytes: Long
    ) {
        val current = _connectionState.value
        if (current is ConnectionState.Connected) {
            _connectionState.value = current.copy(
                downloadSpeedBps = downloadSpeedBps,
                uploadSpeedBps = uploadSpeedBps,
                totalRxBytes = totalRxBytes,
                totalTxBytes = totalTxBytes
            )
        }
    }

    internal fun onServiceDisconnected(errorMessage: String? = null, generation: Long = 0L) {
        if (generation != 0L && !isCurrentGeneration(generation)) {
            Timber.d("Ignoring stale onServiceDisconnected for older generation #%d", generation)
            return
        }
        if (generation == 0L && errorMessage == null) {
            val cur = _connectionState.value
            if (cur is ConnectionState.Connecting || cur is ConnectionState.Connected) {
                Timber.d("Ignoring generation-0 silent disconnect while %s", cur::class.simpleName)
                return
            }
        }
        synchronized(jobLock) {
            connectWatchdogJob?.cancel()
            connectWatchdogJob = null
        }
        serviceLaunchInFlight = false
        _activeServer.value = null
        settingsDataStore.cacheActiveSessionSync(connected = false)
        _connectionState.value = if (errorMessage != null) {
            ConnectionState.Error(errorMessage)
        } else {
            ConnectionState.Disconnected
        }
        if (errorMessage != null) {
            _statusBanner.value = errorMessage
        }
    }

    private fun isVpnTransportActive(): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        @Suppress("DEPRECATION")
        cm.allNetworks.any { network ->
            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }.getOrDefault(false)

    private fun restoreActiveSessionIfVpnRunningSync() {
        val cached = settingsDataStore.getCachedActiveSession() ?: return
        if (isVpnTransportActive()) {
            val isAwg = cached.server.protocol.isWireGuardFamily
            activeServiceIsAwg = isAwg
            awgServiceStarted = isAwg
            xrayServiceStarted = !isAwg
            _activeServer.value = cached.server
            _connectionState.value = ConnectionState.Connected(
                server = cached.server,
                mode = cached.mode,
                connectedSinceMs = cached.connectedSinceMs,
                coreEngineLabel = cached.coreEngineLabel
            )
        } else {
            settingsDataStore.cacheActiveSessionSync(connected = false)
        }
    }

    private fun armConnectWatchdog(generation: Long, timeoutMs: Long) {
        synchronized(jobLock) {
            connectWatchdogJob?.cancel()
            connectWatchdogJob = scope.launch {
                delay(timeoutMs)
                val timedOutGen: Long? = synchronized(serviceDispatchLock) {
                    if (!isCurrentGeneration(generation)) return@synchronized null
                    if (_connectionState.value !is ConnectionState.Connecting) return@synchronized null
                    val cancelGen = connectGeneration.incrementAndGet()
                    synchronized(jobLock) {
                        activeConnectJob?.cancel()
                        activeConnectJob = null
                    }
                    serviceLaunchInFlight = false
                    pendingAwgServer = null
                    _activeServer.value = null
                    settingsDataStore.cacheActiveSessionSync(connected = false)
                    val msg = "Превышено время подключения. Попробуйте другой сервер."
                    _connectionState.value = ConnectionState.Error(msg)
                    _statusBanner.value = msg
                    sendDisconnectIntentLocked(cancelGen)
                    cancelGen
                }
                if (timedOutGen != null) {
                    Timber.w("Connect watchdog timed out for generation #%d after %dms", generation, timeoutMs)
                    delay(1_200L)
                    if (isCurrentGeneration(timedOutGen) && isVpnTransportActive()) {
                        sendDisconnectIntent(timedOutGen)
                        forceStopBothServices()
                    }
                }
            }
        }
    }

    private fun launchConnectJob(block: suspend (generation: Long) -> Unit) {
        val now = SystemClock.elapsedRealtime()
        val prevMs = lastConnectRequestMs.getAndSet(now)
        val isRapidBurst = prevMs > 0L && (now - prevMs) < 350L
        val generation = connectGeneration.incrementAndGet()
        synchronized(jobLock) {
            reapplySettingsJob?.cancel()
            reapplySettingsJob = null
            activeConnectJob?.cancel()
            activeConnectJob = scope.launch {
                try {
                    // Single tap starts immediately (0ms); rapid bursts settle briefly so only the
                    // final chosen server boots native Xray/AmneziaWG instead of thrashing FGS/TUN
                    if (isRapidBurst) {
                        delay(160L)
                        currentCoroutineContext().ensureActive()
                        if (!isCurrentGeneration(generation)) return@launch
                    }
                    block(generation)
                } catch (ce: CancellationException) {
                    Timber.d("Connect job #%d cancelled", generation)
                    throw ce
                } catch (err: Throwable) {
                    Timber.e(err, "Unhandled error in connect job #%d", generation)
                    failConnect(generation, err.localizedMessage ?: "Ошибка подключения VPN")
                }
            }
        }
        armConnectWatchdog(generation, OVERALL_CONNECT_WATCHDOG_MS)
    }

    private fun failConnect(generation: Long, message: String) {
        synchronized(serviceDispatchLock) {
            if (!isCurrentGeneration(generation)) return
            synchronized(jobLock) {
                connectWatchdogJob?.cancel()
                connectWatchdogJob = null
            }
            val hadActiveVpn = xrayServiceStarted ||
                awgServiceStarted ||
                activeServiceIsAwg ||
                serviceLaunchInFlight ||
                isVpnTransportActive()
            serviceLaunchInFlight = false
            pendingAwgServer = null
            _activeServer.value = null
            settingsDataStore.cacheActiveSessionSync(connected = false)
            _connectionState.value = ConnectionState.Error(message)
            _statusBanner.value = message
            if (hadActiveVpn) {
                val cancelGen = connectGeneration.incrementAndGet()
                sendDisconnectIntentLocked(cancelGen)
            }
        }
    }

    private suspend fun connectInternal(
        generation: Long,
        forceServerId: String?,
        isFailover: Boolean,
        seamless: Boolean = false,
        extraExclusions: Set<String> = emptySet()
    ) {
        currentCoroutineContext().ensureActive()
        if (!isCurrentGeneration(generation)) return

        // Provide instant visual feedback (0ms lag) before Binder/DataStore I/O completes
        if (!seamless && _connectionState.value !is ConnectionState.Connecting) {
            _statusBanner.value = null
            _connectionState.value = ConnectionState.Connecting(statusHint = "Подключение…")
        }

        if (!isNetworkAvailable()) {
            // Brief settle retry: during a server switch Android ConnectivityManager may
            // transiently report no active network right as the previous TUN closes.
            delay(250L)
            currentCoroutineContext().ensureActive()
            if (!isCurrentGeneration(generation)) return
            if (!isNetworkAvailable()) {
                failConnect(generation, "Нет подключения к интернету. Проверьте Wi-Fi или мобильную сеть.")
                return
            }
        }

        if (VpnService.prepare(context) != null) {
            failConnect(generation, "Требуется системное разрешение VPN")
            return
        }

        val settings = settingsDataStore.getCurrentSettings()
        if (!isCurrentGeneration(generation)) return

        val effectiveMode = if (forceServerId != null) SelectionMode.MANUAL else settings.selectionMode
        val countrySpec = com.wavevpn.app.domain.model.AutoSelectCountries.findByCode(settings.autoCountryCode)
        val customGroup = settings.customAutoSelectGroups.firstOrNull { it.id == settings.selectedCustomAutoId }
        val targetHint = when (effectiveMode) {
            SelectionMode.AUTO_FRANCE -> "Проверка серверов Франции 🇫🇷…"
            SelectionMode.AUTO_COUNTRY -> {
                val flag = countrySpec?.flagEmoji ?: "\uD83C\uDF0D"
                val title = countrySpec?.displayName ?: settings.autoCountryCode.orEmpty()
                "Поиск быстрого сервера: $title $flag…"
            }
            SelectionMode.AUTO_EXCEPT_MOSCOW -> "Поиск быстрого сервера (все страны кроме Москвы) 🌍…"
            SelectionMode.AUTO_GLOBAL -> "Поиск самого быстрого сервера (кроме Москвы) ⚡…"
            SelectionMode.AUTO_CUSTOM -> {
                val title = customGroup?.name?.takeIf { it.isNotBlank() } ?: "Свой автовыбор"
                "Поиск быстрого сервера: $title ⚡…"
            }
            SelectionMode.MANUAL -> "Подготовка туннеля…"
        }
        if (!seamless) {
            val preservedTarget = (_connectionState.value as? ConnectionState.Connecting)?.targetServer
                ?.takeIf { effectiveMode == SelectionMode.MANUAL && (forceServerId == null || it.id == forceServerId) }
            _statusBanner.value = null
            _connectionState.value = ConnectionState.Connecting(
                statusHint = preservedTarget?.let { "Подключение к ${it.flagEmoji} ${it.name}…" } ?: targetHint,
                targetServer = preservedTarget
            )
        }

        val allServers = subscriptionRepository.getAllServers()
        currentCoroutineContext().ensureActive()
        if (!isCurrentGeneration(generation)) return

        if (allServers.isEmpty()) {
            failConnect(generation, "Нет доступных серверов. Добавьте подписку на вкладке «Серверы».")
            return
        }

        val exclusions = buildSet {
            if (isFailover) {
                addAll(activeFailedServerIds())
            }
            addAll(extraExclusions)
        }
        val selectTimeoutMs = if (effectiveMode == SelectionMode.MANUAL) {
            MANUAL_SELECT_TIMEOUT_MS
        } else {
            AUTO_SELECT_TIMEOUT_MS
        }
        val measuredLatencies = ConcurrentHashMap<String, Long>()
        val selection = withTimeoutOrNull(selectTimeoutMs) {
            autoSelectServerUseCase.selectForMode(
                mode = effectiveMode,
                allServers = allServers,
                manualServerId = forceServerId ?: settings.selectedServerId,
                autoCountryCode = settings.autoCountryCode,
                excludeServerIds = exclusions,
                hardExcludedServerNames = settings.nonMoscowExcludedServerNames,
                customAutoGroup = customGroup,
                onLatencyMeasured = { id, ms ->
                    measuredLatencies[id] = ms
                }
            )
        }
        if (measuredLatencies.isNotEmpty()) {
            val batch = HashMap(measuredLatencies)
            scope.launch {
                runCatching { subscriptionRepository.updateServerLatenciesBatch(batch) }
            }
        }

        currentCoroutineContext().ensureActive()
        if (!isCurrentGeneration(generation)) return

        if (selection == null) {
            failConnect(generation, "Превышено время подбора сервера. Попробуйте ещё раз.")
            return
        }

        val chosenServer: ServerNode = when (selection) {
            is AutoSelectResult.Selected -> selection.server
            AutoSelectResult.NoFranceServers -> {
                failConnect(
                    generation,
                    "🇫🇷 Нет доступных серверов Франции. Проверьте исключения в настройках или обновите подписку."
                )
                return
            }
            is AutoSelectResult.NoCountryServers -> {
                val spec = com.wavevpn.app.domain.model.AutoSelectCountries.findByCode(selection.countryCode)
                val label = spec?.let { "${it.flagEmoji} ${it.displayName}" } ?: selection.countryCode
                failConnect(
                    generation,
                    "Нет доступных серверов для $label. Проверьте исключения в настройках или обновите подписку."
                )
                return
            }
            AutoSelectResult.NoNonMoscowServers -> {
                failConnect(
                    generation,
                    "🌍 Не найдено доступных серверов (кроме Москвы и исключений). Проверьте исключения или обновите подписку."
                )
                return
            }
            is AutoSelectResult.NoCustomGroupServers -> {
                failConnect(
                    generation,
                    "В автовыборе «${selection.groupName}» нет доступных серверов. Проверьте его в настройках или обновите подписку."
                )
                return
            }
            AutoSelectResult.NoServersAvailable -> {
                failConnect(generation, "Список серверов пуст. Добавьте подписку.")
                return
            }
            is AutoSelectResult.AllServersUnreachable -> {
                val msg = when (effectiveMode) {
                    SelectionMode.AUTO_FRANCE ->
                        "🇫🇷 Рабочие серверы Франции не ответили (проверено: ${selection.testedCount})."
                    SelectionMode.AUTO_COUNTRY -> {
                        val label = countrySpec?.let { "${it.flagEmoji} ${it.displayName}" } ?: settings.autoCountryCode.orEmpty()
                        "Рабочие серверы $label не ответили (проверено: ${selection.testedCount})."
                    }
                    SelectionMode.AUTO_EXCEPT_MOSCOW ->
                        "🌍 Рабочие серверы (кроме Москвы) не ответили (проверено: ${selection.testedCount})."
                    SelectionMode.AUTO_CUSTOM -> {
                        val title = customGroup?.name?.takeIf { it.isNotBlank() } ?: "Свой автовыбор"
                        "Рабочие серверы из «$title» не ответили (проверено: ${selection.testedCount})."
                    }
                    else ->
                        "Рабочие серверы не найдены (проверено: ${selection.testedCount}). Проверьте сеть или обновите подписку."
                }
                failConnect(generation, msg)
                return
            }
        }

        if (!isCurrentGeneration(generation)) return
        _activeServer.value = chosenServer
        if (!seamless) {
            _connectionState.value = ConnectionState.Connecting(
                statusHint = "Подключение к ${chosenServer.flagEmoji} ${chosenServer.name}…",
                targetServer = chosenServer
            )
        }

        startVpnService(chosenServer, effectiveMode, generation, settings)
    }

    private fun sendDisconnectIntent(cancelGeneration: Long = connectGeneration.get()) {
        synchronized(serviceDispatchLock) {
            sendDisconnectIntentLocked(cancelGeneration)
        }
    }

    private fun sendDisconnectIntentLocked(cancelGeneration: Long) {
        xrayServiceStarted = false
        awgServiceStarted = false
        activeServiceIsAwg = false
        serviceLaunchInFlight = false

        // Always signal BOTH VPN services with cancelGeneration so neither engine can ever accept
        // a late-arriving older ACTION_CONNECT or remain orphaned after mid-connect cancellation.
        val xrayIntent = Intent(context, WaveVpnService::class.java).apply {
            action = WaveVpnService.ACTION_DISCONNECT
            putExtra(WaveVpnService.EXTRA_CANCEL_GENERATION, cancelGeneration)
        }
        runCatching { context.startService(xrayIntent) }
            .onFailure {
                Timber.d("WaveVpnService startService(DISCONNECT) fallback to stopService: %s", it.message)
                runCatching { context.stopService(Intent(context, WaveVpnService::class.java)) }
            }

        val awgIntent = Intent(context, AmneziaWgVpnService::class.java).apply {
            action = AmneziaWgVpnService.ACTION_DISCONNECT
            putExtra(AmneziaWgVpnService.EXTRA_CANCEL_GENERATION, cancelGeneration)
        }
        runCatching { context.startService(awgIntent) }
            .onFailure {
                Timber.d("AmneziaWgVpnService startService(DISCONNECT) fallback to stopService: %s", it.message)
                runCatching { context.stopService(Intent(context, AmneziaWgVpnService::class.java)) }
            }
    }

    private fun forceStopBothServices() {
        synchronized(serviceDispatchLock) {
            xrayServiceStarted = false
            awgServiceStarted = false
            activeServiceIsAwg = false
            serviceLaunchInFlight = false
            runCatching { context.stopService(Intent(context, WaveVpnService::class.java)) }
            runCatching { context.stopService(Intent(context, AmneziaWgVpnService::class.java)) }
        }
    }

    private suspend fun startVpnService(
        server: ServerNode,
        mode: SelectionMode,
        generation: Long,
        settings: AppSettings
    ) {
        val useAwgService = server.protocol.isWireGuardFamily

        // Clean cross-engine handoff: stop the opposite engine first so both VpnServices never contend for TUN
        val needStopXray = useAwgService && (xrayServiceStarted || (!activeServiceIsAwg && isVpnTransportActive()))
        val needStopAwg = !useAwgService && (awgServiceStarted || activeServiceIsAwg)
        if (needStopXray) {
            synchronized(serviceDispatchLock) {
                if (!isCurrentGeneration(generation)) return
                xrayServiceStarted = false
                runCatching {
                    context.startService(
                        Intent(context, WaveVpnService::class.java).apply {
                            action = WaveVpnService.ACTION_DISCONNECT
                            putExtra(WaveVpnService.EXTRA_CANCEL_GENERATION, generation)
                            putExtra(WaveVpnService.EXTRA_SILENT_HANDOFF, true)
                        }
                    )
                }.onFailure {
                    runCatching { context.stopService(Intent(context, WaveVpnService::class.java)) }
                }
            }
            delay(220L)
        } else if (needStopAwg) {
            synchronized(serviceDispatchLock) {
                if (!isCurrentGeneration(generation)) return
                awgServiceStarted = false
                runCatching {
                    context.startService(
                        Intent(context, AmneziaWgVpnService::class.java).apply {
                            action = AmneziaWgVpnService.ACTION_DISCONNECT
                            putExtra(AmneziaWgVpnService.EXTRA_CANCEL_GENERATION, generation)
                            putExtra(AmneziaWgVpnService.EXTRA_SILENT_HANDOFF, true)
                        }
                    )
                }.onFailure {
                    runCatching { context.stopService(Intent(context, AmneziaWgVpnService::class.java)) }
                }
            }
            delay(220L)
        }

        currentCoroutineContext().ensureActive()

        val intent = if (useAwgService) {
            Intent(context, AmneziaWgVpnService::class.java).apply {
                action = AmneziaWgVpnService.ACTION_CONNECT
                putExtra(AmneziaWgVpnService.EXTRA_SERVER_ID, server.id)
                putExtra(AmneziaWgVpnService.EXTRA_SERVER_NAME, server.name)
                putExtra(AmneziaWgVpnService.EXTRA_SERVER_FLAG, server.flagEmoji)
                putExtra(AmneziaWgVpnService.EXTRA_PROTOCOL_BADGE, server.protocolBadge)
                putExtra(AmneziaWgVpnService.EXTRA_INI_CONFIG, AmneziaWgCoreWrapper.buildIniForServer(server))
                putExtra(AmneziaWgVpnService.EXTRA_SELECTION_MODE, mode.name)
                putExtra(AmneziaWgVpnService.EXTRA_CONNECT_GENERATION, generation)
                putExtra(AmneziaWgVpnService.EXTRA_IPV6_ENABLED, settings.ipv6Enabled)
                putExtra(AmneziaWgVpnService.EXTRA_DNS_PRIMARY, settings.dnsPrimary)
                putExtra(AmneziaWgVpnService.EXTRA_DNS_SECONDARY, settings.dnsSecondary)
                putExtra(AmneziaWgVpnService.EXTRA_SPLIT_MODE, settings.splitTunnelMode.name)
                putStringArrayListExtra(
                    AmneziaWgVpnService.EXTRA_SPLIT_PACKAGES,
                    ArrayList(settings.splitTunnelPackages)
                )
                putExtra(AmneziaWgVpnService.EXTRA_SHOW_SPEED, settings.showSpeedInNotification)
            }
        } else {
            Intent(context, WaveVpnService::class.java).apply {
                action = WaveVpnService.ACTION_CONNECT
                putExtra(WaveVpnService.EXTRA_SERVER_ID, server.id)
                putExtra(WaveVpnService.EXTRA_SELECTION_MODE, mode.name)
                putExtra(WaveVpnService.EXTRA_CONNECT_GENERATION, generation)
                putExtra(WaveVpnService.EXTRA_SPLIT_MODE, settings.splitTunnelMode.name)
                putStringArrayListExtra(
                    WaveVpnService.EXTRA_SPLIT_PACKAGES,
                    ArrayList(settings.splitTunnelPackages)
                )
            }
        }

        var dispatchError: Throwable? = null
        val dispatched = synchronized(serviceDispatchLock) {
            if (!isCurrentGeneration(generation)) return@synchronized false
            activeServiceIsAwg = useAwgService
            serviceLaunchInFlight = true
            if (useAwgService) {
                awgServiceStarted = true
                pendingAwgServer = server
                pendingAwgMode = mode
            } else {
                xrayServiceStarted = true
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (err: Throwable) {
                dispatchError = err
                serviceLaunchInFlight = false
                if (useAwgService) awgServiceStarted = false else xrayServiceStarted = false
                false
            }
        }

        if (dispatched) {
            armConnectWatchdog(generation, SERVICE_CONNECT_WATCHDOG_MS)
        } else if (dispatchError != null) {
            val err = dispatchError!!
            Timber.e(err, "Failed to start VPN service (awg=%s)", useAwgService)
            onServiceDisconnected(
                "Не удалось запустить VPN-сервис: ${err.localizedMessage ?: err.javaClass.simpleName}",
                generation
            )
        }
    }
}
