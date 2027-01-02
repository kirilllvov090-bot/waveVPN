package com.wavevpn.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.wavevpn.app.data.preferences.SettingsDataStore
import com.wavevpn.app.data.repository.SubscriptionRepository
import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.SplitTunnelMode
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class WaveVpnService : VpnService() {

    companion object {
        const val ACTION_CONNECT = "com.wavevpn.app.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.wavevpn.app.ACTION_DISCONNECT"
        const val ACTION_WIDGET_CONNECT = "com.wavevpn.app.ACTION_WIDGET_CONNECT"
        const val ACTION_WIDGET_SWITCH = "com.wavevpn.app.ACTION_WIDGET_SWITCH"
        const val ACTION_WIDGET_SELECT_MODE = "com.wavevpn.app.ACTION_WIDGET_SELECT_MODE"
        const val EXTRA_SERVER_ID = "extra_server_id"
        const val EXTRA_SELECTION_MODE = "extra_selection_mode"
        const val EXTRA_COUNTRY_CODE = "extra_country_code"
        const val EXTRA_CONNECT_GENERATION = "extra_connect_generation"
        const val EXTRA_CANCEL_GENERATION = "extra_cancel_generation"
        const val EXTRA_SILENT_HANDOFF = "extra_silent_handoff"
        const val EXTRA_SPLIT_MODE = "extra_split_mode"
        const val EXTRA_SPLIT_PACKAGES = "extra_split_packages"
        const val EXTRA_FROM_NOTIFICATION = "extra_from_notification"

        private const val CHANNEL_ID = "wave_vpn_tunnel_channel"
        private const val NOTIFICATION_ID = 4201
        private const val ESTABLISH_CORE_TIMEOUT_MS = 14_000L
    }

    @Inject lateinit var tunnelManager: TunnelManager
    @Inject lateinit var settingsDataStore: SettingsDataStore
    @Inject lateinit var subscriptionRepository: SubscriptionRepository
    @Inject lateinit var xrayCoreWrapper: XrayCoreWrapper
    @Inject lateinit var dnsTunnelEngine: DnsTunnelEngine
    @Inject lateinit var realDelayPinger: RealDelayPinger
    @Inject lateinit var okHttpClient: okhttp3.OkHttpClient

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val establishMutex = Mutex()
    private val tunLock = Any()
    private var tunInterface: ParcelFileDescriptor? = null
    private var establishJob: Job? = null
    private var monitorJob: Job? = null
    private var tunPumpJob: Job? = null
    private var networkHandoffJob: Job? = null
    private var widgetBootstrapJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var currentServer: ServerNode? = null
    private var currentMode: SelectionMode = SelectionMode.AUTO_FRANCE

    @Volatile
    private var currentGeneration: Long = 0L

    @Volatile
    private var minAcceptedGeneration: Long = 0L

    @Volatile
    private var lastStartId: Int = -1

    @Volatile
    private var lastPhysicalNetworkHandle: Long = -1L

    @Volatile
    private var establishedNetworkHandle: Long = -1L

    @Volatile
    private var lastPhysicalIsCellular: Boolean = false

    @Volatile
    private var isStopping: Boolean = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Only bind the lightweight socket-protect callback on Main Thread; never load libgojni.so
        // synchronously in onCreate(), which otherwise stalls Compose wave animations on Connect tap.
        xrayCoreWrapper.registerProtectCallback(applicationContext) { socketFd ->
            protect(socketFd)
        }
        serviceScope.launch {
            xrayCoreWrapper.warmUpNativeCore()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            null -> {
                // System restarted service with null intent; stop cleanly to avoid Android 12+ FGS timeout crash
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            ACTION_DISCONNECT -> {
                val cancelGen = intent.getLongExtra(EXTRA_CANCEL_GENERATION, 0L)
                val silentHandoff = intent.getBooleanExtra(EXTRA_SILENT_HANDOFF, false)
                minAcceptedGeneration = maxOf(minAcceptedGeneration, cancelGen, currentGeneration + 1L)
                isStopping = true
                if (intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)) {
                    tunnelManager.onExternalDisconnectRequested(null)
                }
                widgetBootstrapJob?.cancel()
                establishJob?.cancel()
                networkHandoffJob?.cancel()
                monitorJob?.cancel()
                tunPumpJob?.cancel()
                val reportGen = if (cancelGen != 0L) cancelGen else currentGeneration
                scheduleStopTunnelAndSelf(
                    errorMessage = null,
                    generation = reportGen,
                    stopStartId = startId,
                    notifyManager = !silentHandoff
                )
                return START_NOT_STICKY
            }
            ACTION_WIDGET_CONNECT,
            ACTION_WIDGET_SWITCH,
            ACTION_WIDGET_SELECT_MODE -> {
                isStopping = false
                // Immediately enter foreground while Android 12–16 widget FGS exemption is active
                val promoted = promoteForeground(
                    buildNotification(
                        title = "WaveVPN • Подключение…",
                        subtitle = "Подбираем лучший сервер…"
                    )
                )
                if (!promoted) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                val widgetAction = intent.action
                val modeName = intent.getStringExtra(EXTRA_SELECTION_MODE)
                val countryCode = intent.getStringExtra(EXTRA_COUNTRY_CODE)
                when (widgetAction) {
                    ACTION_WIDGET_CONNECT -> tunnelManager.connect()
                    ACTION_WIDGET_SWITCH -> tunnelManager.refreshOrSwitchServer()
                    ACTION_WIDGET_SELECT_MODE -> {
                        val mode = modeName?.let { runCatching { SelectionMode.valueOf(it) }.getOrNull() }
                        if (mode != null) {
                            tunnelManager.connectWithMode(
                                mode = mode,
                                serverId = null,
                                autoCountryCode = countryCode
                            )
                        } else {
                            tunnelManager.connect()
                        }
                    }
                }
                widgetBootstrapJob?.cancel()
                widgetBootstrapJob = serviceScope.launch {
                    // Wait until connect starts, then stop bootstrap notification if it errors, disconnects, or hands off to AWG
                    delay(450L)
                    tunnelManager.connectionState.collect { state ->
                        val hasTun = synchronized(tunLock) { tunInterface != null }
                        val shouldReleaseBootstrap = when (state) {
                            is com.wavevpn.app.domain.model.ConnectionState.Disconnected,
                            is com.wavevpn.app.domain.model.ConnectionState.Error -> !hasTun
                            is com.wavevpn.app.domain.model.ConnectionState.Connected ->
                                state.server.protocol.isWireGuardFamily && !hasTun
                            else -> false
                        }
                        if (shouldReleaseBootstrap && lastStartId == startId) {
                            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                            stopSelfResult(startId)
                            cancel()
                        }
                    }
                }
            }
            ACTION_CONNECT -> {
                widgetBootstrapJob?.cancel()
                val serverId = intent.getStringExtra(EXTRA_SERVER_ID)
                val modeName = intent.getStringExtra(EXTRA_SELECTION_MODE)
                val mode = modeName?.let { runCatching { SelectionMode.valueOf(it) }.getOrNull() }
                    ?: SelectionMode.AUTO_FRANCE
                val generation = intent.getLongExtra(EXTRA_CONNECT_GENERATION, 0L)
                val splitModeOverride = intent.getStringExtra(EXTRA_SPLIT_MODE)
                    ?.let { runCatching { SplitTunnelMode.valueOf(it) }.getOrNull() }
                val splitPackagesOverride = if (intent.hasExtra(EXTRA_SPLIT_PACKAGES)) {
                    intent.getStringArrayListExtra(EXTRA_SPLIT_PACKAGES)?.toSet()
                } else null

                val staleBeforeStart = generation != 0L && (
                    generation < minAcceptedGeneration ||
                        !tunnelManager.isCurrentGeneration(generation)
                    )

                // Always satisfy Android O+ startForegroundService() contract before stopping
                val promoted = promoteForeground(
                    buildNotification(
                        title = "WaveVPN • Подключение…",
                        subtitle = "Настраиваем защищённый туннель"
                    )
                )
                if (staleBeforeStart) {
                    Timber.d("Discarding stale ACTION_CONNECT generation #%d (min=%d)", generation, minAcceptedGeneration)
                    if (isStopping || synchronized(tunLock) { tunInterface == null }) {
                        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                        stopSelfResult(startId)
                    }
                    return START_NOT_STICKY
                }
                if (!promoted) {
                    tunnelManager.onServiceDisconnected(
                        "Система ограничила запуск VPN в фоне. Откройте приложение.",
                        generation
                    )
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }

                isStopping = false
                currentGeneration = generation

                networkHandoffJob?.cancel()
                establishJob?.cancel()
                establishJob = serviceScope.launch {
                    establishMutex.withLock {
                        if (isStaleConnect(generation)) {
                            releaseForegroundIfIdle(startId, generation)
                            return@withLock
                        }
                        establishTunnel(
                            serverId = serverId,
                            mode = mode,
                            generation = generation,
                            startId = startId,
                            splitModeOverride = splitModeOverride,
                            splitPackagesOverride = splitPackagesOverride
                        )
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Timber.w("VPN permission revoked by system")
        minAcceptedGeneration = maxOf(minAcceptedGeneration, currentGeneration + 1L)
        isStopping = true
        tunnelManager.onExternalDisconnectRequested("Разрешение VPN было отозвано системой")
        widgetBootstrapJob?.cancel()
        establishJob?.cancel()
        networkHandoffJob?.cancel()
        monitorJob?.cancel()
        tunPumpJob?.cancel()
        scheduleStopTunnelAndSelf(
            errorMessage = "Разрешение VPN было отозвано системой",
            generation = currentGeneration,
            stopStartId = null
        )
        super.onRevoke()
    }

    override fun onDestroy() {
        minAcceptedGeneration = maxOf(minAcceptedGeneration, currentGeneration + 1L)
        isStopping = true
        unregisterNetworkMonitor()
        widgetBootstrapJob?.cancel()
        establishJob?.cancel()
        networkHandoffJob?.cancel()
        monitorJob?.cancel()
        tunPumpJob?.cancel()
        // Never block the Android Main Thread in onDestroy(); tear down native hev-socks5-tunnel +
        // Xray BEFORE closing TUN fd on an IO coroutine, falling back to non-mutex forceStopTunnelNow().
        val scopeToCancel = serviceScope
        CoroutineScope(Dispatchers.IO).launch(NonCancellable) {
            val locked = withTimeoutOrNull(800L) {
                establishMutex.withLock {
                    runCatching { dnsTunnelEngine.stop() }
                    withTimeoutOrNull(800L) { runCatching { xrayCoreWrapper.stopTunnel() } }
                        ?: runCatching { xrayCoreWrapper.forceStopTunnelNow() }
                    closeTunQuietly()
                    xrayCoreWrapper.clearProtectCallback()
                }
                true
            }
            if (locked == null) {
                runCatching { dnsTunnelEngine.stop() }
                runCatching { xrayCoreWrapper.forceStopTunnelNow() }
                closeTunQuietly()
                xrayCoreWrapper.clearProtectCallback()
            }
            scopeToCancel.cancel()
        }
        super.onDestroy()
    }

    private fun isStaleConnect(generation: Long): Boolean {
        if (isStopping) return true
        if (generation != 0L) {
            if (generation < minAcceptedGeneration) return true
            if (!tunnelManager.isCurrentGeneration(generation)) return true
        }
        return false
    }

    private fun releaseForegroundIfIdle(startId: Int, generation: Long) {
        if (!isStaleConnect(generation)) return
        val shouldStopService = isStopping || lastStartId == startId
        if (shouldStopService) {
            closeTunQuietly()
            currentServer = null
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            if (lastStartId == startId) {
                stopSelfResult(startId)
            } else if (isStopping) {
                stopSelf()
            }
        }
    }

    private suspend fun establishTunnel(
        serverId: String?,
        mode: SelectionMode,
        generation: Long,
        startId: Int,
        splitModeOverride: SplitTunnelMode? = null,
        splitPackagesOverride: Set<String>? = null
    ) {
        try {
            currentCoroutineContext().ensureActive()
            if (isStaleConnect(generation)) {
                releaseForegroundIfIdle(startId, generation)
                return
            }

            val server = serverId?.let { subscriptionRepository.getServerById(it) }
                ?: tunnelManager.activeServer.value
            if (server == null) {
                tearDownLocked("Сервер для подключения не найден", generation, stopStartId = startId)
                return
            }

            val storedSettings = settingsDataStore.getCurrentSettings()
            val settings = storedSettings.copy(
                splitTunnelMode = splitModeOverride ?: storedSettings.splitTunnelMode,
                splitTunnelPackages = splitPackagesOverride ?: storedSettings.splitTunnelPackages
            )
            currentMode = mode

            // Unregister network monitor BEFORE closing old TUN so Android's transient
            // network change cannot trigger a stale networkHandoffJob back to the old server.
            unregisterNetworkMonitor()
            networkHandoffJob?.cancel()
            monitorJob?.cancel()
            tunPumpJob?.cancel()
            runCatching { dnsTunnelEngine.stop() }
            val stoppedOld = withTimeoutOrNull(1200L) {
                runCatching { xrayCoreWrapper.stopTunnel() }
                true
            }
            if (stoppedOld == null) {
                runCatching { xrayCoreWrapper.forceStopTunnelNow() }
            }
            closeTunQuietly()

            currentCoroutineContext().ensureActive()
            if (isStaleConnect(generation)) {
                releaseForegroundIfIdle(startId, generation)
                return
            }

            if (server.isDnsOnly) {
                establishDnsOnlyTunnel(server, mode, settings, generation, startId)
            } else {
                establishXrayTunnel(server, mode, settings, generation, startId)
            }
        } catch (ce: CancellationException) {
            Timber.d("establishTunnel cancelled")
            // Ensure partial native tunnel / TUN fd is never leaked on mid-connect cancellation
            withContext(NonCancellable) {
                runCatching { dnsTunnelEngine.stop() }
                val stopped = withTimeoutOrNull(900L) {
                    runCatching { xrayCoreWrapper.stopTunnel() }
                    true
                }
                if (stopped == null) {
                    runCatching { xrayCoreWrapper.forceStopTunnelNow() }
                }
                closeTunQuietly()
                releaseForegroundIfIdle(startId, generation)
            }
            throw ce
        } catch (e: Throwable) {
            Timber.e(e, "Failed to establish VPN tunnel")
            tearDownLocked(
                "Сбой туннеля: ${e.localizedMessage ?: e.javaClass.simpleName}",
                generation,
                stopStartId = startId
            )
        }
    }

    private suspend fun establishXrayTunnel(
        server: ServerNode,
        mode: SelectionMode,
        settings: AppSettings,
        generation: Long,
        startId: Int
    ) {
        val primaryDns = XrayConfigGenerator.sanitizeDnsServer(settings.dnsPrimary, "1.1.1.1")
        val secondaryDns = XrayConfigGenerator.sanitizeDnsServer(settings.dnsSecondary, "8.8.8.8")
        val builder = Builder()
            .setSession("WaveVPN • ${server.name}")
            .setMtu(XrayConfigGenerator.TUN_MTU)
            .addAddress(XrayConfigGenerator.TUN_IPV4, 30)
            .addRoute("0.0.0.0", 0)
        var addedDns = false
        runCatching { builder.addDnsServer(primaryDns); addedDns = true }
        if (secondaryDns != primaryDns) {
            runCatching { builder.addDnsServer(secondaryDns); addedDns = true }
        }
        if (!addedDns) {
            runCatching { builder.addDnsServer("1.1.1.1") }
            runCatching { builder.addDnsServer("8.8.8.8") }
        }

        // Capture IPv6 inside TUN only when IPv6 is explicitly enabled
        if (settings.ipv6Enabled) {
            runCatching {
                builder.addAddress(XrayConfigGenerator.TUN_IPV6, 126)
                builder.addRoute("::", 0)
                builder.addDnsServer("2606:4700:4700::1111")
            }.onFailure { err ->
                Timber.w(err, "IPv6 TUN route setup skipped")
            }
        }

        val activeNet = findActivePhysicalNetwork()
        val isCellular = isNetworkCellular(activeNet)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(isCellular)
        }

        applySplitTunneling(builder, settings, excludeSelf = true)

        if (isStaleConnect(generation)) {
            releaseForegroundIfIdle(startId, generation)
            return
        }

        var coreAsyncError: String? = null
        // Defer builder.establish() until Xray-core's local SOCKS5 proxy is confirmed listening!
        // That way DNS stalls, Xray errors, or mid-connect Cancel NEVER leave an open Android VPN TUN.
        val coreResult = withTimeoutOrNull(ESTABLISH_CORE_TIMEOUT_MS) {
            xrayCoreWrapper.startCoreWithDeferredTun(
                server = server,
                settings = settings,
                onError = { err -> coreAsyncError = err },
                openTun = {
                    if (isStaleConnect(generation)) return@startCoreWithDeferredTun null
                    closeTunQuietly()
                    val pfd = builder.establish() ?: return@startCoreWithDeferredTun null
                    if (isStaleConnect(generation)) {
                        runCatching { pfd.close() }
                        return@startCoreWithDeferredTun null
                    }
                    synchronized(tunLock) {
                        tunInterface = pfd
                    }
                    currentServer = server
                    bindUnderlyingPhysicalNetwork(activeNet)
                    pfd
                }
            )
        }

        if (coreResult == null) {
            Timber.w("establishXrayTunnel timed out after %dms for %s", ESTABLISH_CORE_TIMEOUT_MS, server.name)
            runCatching { xrayCoreWrapper.forceStopTunnelNow() }
            closeTunQuietly()
            if (isStaleConnect(generation)) {
                releaseForegroundIfIdle(startId, generation)
            } else {
                tearDownLocked(
                    "Превышено время запуска VPN-ядра. Попробуйте другой сервер.",
                    generation,
                    stopStartId = startId
                )
            }
            return
        }

        if (isStaleConnect(generation)) {
            tearDownLocked(null, generation, stopStartId = startId)
            return
        }

        if (coreResult.isFailure) {
            val msg = coreAsyncError ?: coreResult.exceptionOrNull()?.localizedMessage ?: "неизвестная ошибка"
            tearDownLocked("Ошибка запуска Xray-core: $msg", generation, stopStartId = startId)
            return
        }

        val coreLabel = coreResult.getOrDefault("Xray-core")
        tunnelManager.onServiceConnected(server, mode, coreLabel, generation)
        updateNotification(
            title = "WaveVPN • ${server.flagEmoji} ${server.name}",
            subtitle = "${server.protocolBadge} • Защищено ($coreLabel)"
        )

        registerNetworkMonitor()
        startStatsAndFailoverMonitor(server, settings, generation)
    }

    private suspend fun establishDnsOnlyTunnel(
        server: ServerNode,
        mode: SelectionMode,
        settings: AppSettings,
        generation: Long,
        startId: Int
    ) {
        val builder = Builder()
            .setSession("WaveVPN DNS • ${server.name}")
            .setMtu(DnsTunnelEngine.DNS_TUN_MTU)
            .addAddress(DnsTunnelEngine.DNS_TUN_IPV4, 30)
            .addDnsServer(DnsTunnelEngine.DNS_VIRTUAL_SERVER_IPV4)
            .addRoute(DnsTunnelEngine.DNS_VIRTUAL_SERVER_IPV4, 32)

        val activeNet = findActivePhysicalNetwork()
        val isCellular = isNetworkCellular(activeNet)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(isCellular)
        }

        applySplitTunneling(builder, settings, excludeSelf = true)

        if (isStaleConnect(generation)) {
            releaseForegroundIfIdle(startId, generation)
            return
        }

        val dnsResult = withTimeoutOrNull(ESTABLISH_CORE_TIMEOUT_MS) {
            dnsTunnelEngine.startWithDeferredTun(
                server = server,
                settings = settings,
                protectSocket = { sock -> protect(sock) },
                protectDatagram = { dg -> protect(dg) },
                openTun = {
                    if (isStaleConnect(generation)) return@startWithDeferredTun null
                    closeTunQuietly()
                    val pfd = builder.establish() ?: return@startWithDeferredTun null
                    if (isStaleConnect(generation)) {
                        runCatching { pfd.close() }
                        return@startWithDeferredTun null
                    }
                    synchronized(tunLock) {
                        tunInterface = pfd
                    }
                    currentServer = server
                    bindUnderlyingPhysicalNetwork(activeNet)
                    pfd
                }
            )
        }

        if (dnsResult == null) {
            runCatching { dnsTunnelEngine.stop() }
            closeTunQuietly()
            if (isStaleConnect(generation)) {
                releaseForegroundIfIdle(startId, generation)
            } else {
                tearDownLocked(
                    "Превышено время подключения к DNS-серверу ${server.address}",
                    generation,
                    stopStartId = startId
                )
            }
            return
        }

        if (isStaleConnect(generation)) {
            tearDownLocked(null, generation, stopStartId = startId)
            return
        }

        if (dnsResult.isFailure) {
            val msg = dnsResult.exceptionOrNull()?.localizedMessage ?: "не удалось запустить DNS-туннель"
            tearDownLocked("Ошибка DNS: $msg", generation, stopStartId = startId)
            return
        }

        val coreLabel = dnsResult.getOrDefault("DNS")
        tunnelManager.onServiceConnected(server, mode, coreLabel, generation)
        updateNotification(
            title = "WaveVPN DNS • ${server.name}",
            subtitle = "$coreLabel • Только DNS"
        )

        registerNetworkMonitor()
        startStatsAndFailoverMonitor(server, settings, generation)
    }

    private fun findActivePhysicalNetwork(): Network? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                return active
            }
        }
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }

    private fun isNetworkCellular(network: Network?): Boolean {
        if (network == null) return false
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    private fun bindUnderlyingPhysicalNetwork(network: Network?) {
        runCatching {
            // Passing null lets Android dynamically follow the active system default network
            // so having Wi-Fi AND Mobile Data enabled simultaneously works smoothly without flapping.
            setUnderlyingNetworks(null)
            if (network != null) {
                lastPhysicalNetworkHandle = network.networkHandle
                establishedNetworkHandle = network.networkHandle
                lastPhysicalIsCellular = isNetworkCellular(network)
            }
        }.onFailure { err ->
            Timber.w(err, "setUnderlyingNetworks failed")
        }
    }

    /**
     * Tracks ONLY the system default physical network (via `registerDefaultNetworkCallback`)
     * so having BOTH Wi-Fi and Mobile 4G/5G enabled at the same time never causes spurious
     * tunnel restarts or port collisions. Refreshes sockets cleanly when the actual default
     * physical network changes (Wi-Fi <-> 4G/5G handoff, Wi-Fi AP roam, or carrier IP renewal).
     */
    private fun registerNetworkMonitor() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network) ?: return
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return

                val handle = network.networkHandle
                val isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                val previousEstablished = establishedNetworkHandle
                val previousCellular = lastPhysicalIsCellular

                runCatching { setUnderlyingNetworks(null) }
                lastPhysicalNetworkHandle = handle
                lastPhysicalIsCellular = isCellular

                // Refresh when the default physical network genuinely changed from the one our TUN
                // was established on (covering Wi-Fi <-> 4G/5G AND carrier/Wi-Fi reconnection drops).
                val genuinelySwitched = previousEstablished != -1L && handle != previousEstablished
                val activeSrv = currentServer
                val activeGen = currentGeneration
                if (genuinelySwitched && activeSrv != null && !isStopping) {
                    Timber.i(
                        "Default physical network changed (handle=%d -> %d, cellular=%s -> %s); scheduling serialized tunnel refresh",
                        previousEstablished,
                        handle,
                        previousCellular,
                        isCellular
                    )
                    networkHandoffJob?.cancel()
                    networkHandoffJob = serviceScope.launch {
                        // Debounce brief cellular tower / Wi-Fi transitions
                        delay(1800L)
                        if (isStopping || (activeGen != 0L && !tunnelManager.isCurrentGeneration(activeGen))) {
                            return@launch
                        }
                        // Skip refresh if the network bounced back to the already-established handle
                        val livePhysical = findActivePhysicalNetwork()?.networkHandle ?: lastPhysicalNetworkHandle
                        if (livePhysical == establishedNetworkHandle) {
                            return@launch
                        }
                        val srv = currentServer ?: return@launch
                        val hasTun = synchronized(tunLock) { tunInterface != null }
                        if (hasTun) {
                            establishMutex.withLock {
                                if (!isStopping && (activeGen == 0L || tunnelManager.isCurrentGeneration(activeGen))) {
                                    establishTunnel(srv.id, currentMode, activeGen, lastStartId)
                                }
                            }
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                if (network.networkHandle == lastPhysicalNetworkHandle) {
                    runCatching { setUnderlyingNetworks(null) }
                }
            }
        }

        runCatching {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }.onFailure { err ->
            Timber.w(err, "Failed to register default network callback")
        }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        }.onFailure { err ->
            Timber.w(err, "Failed to unregister network monitor callback")
        }
    }

    private fun applySplitTunneling(builder: Builder, settings: AppSettings, excludeSelf: Boolean = true) {
        val cleanedPackages = settings.splitTunnelPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        when (settings.splitTunnelMode) {
            SplitTunnelMode.ALL_APPS -> {
                if (excludeSelf) {
                    // Exclude WaveVPN itself for Xray-core so local Xray sockets never loop into TUN
                    runCatching { builder.addDisallowedApplication(packageName) }
                }
            }
            SplitTunnelMode.ALLOW_SELECTED -> {
                val allowed = cleanedPackages.filter { !excludeSelf || it != packageName }
                var addedCount = 0
                allowed.forEach { pkg ->
                    runCatching {
                        builder.addAllowedApplication(pkg)
                        addedCount++
                    }.onFailure { Timber.w("Skip missing allowed app %s", pkg) }
                }
                if (addedCount == 0 && excludeSelf) {
                    // Fallback to ALL_APPS excluding self only if zero valid apps were selected
                    runCatching { builder.addDisallowedApplication(packageName) }
                }
                Timber.d("Applied ALLOW_SELECTED split tunneling for %d apps", addedCount)
            }
            SplitTunnelMode.DISALLOW_SELECTED -> {
                if (excludeSelf) {
                    runCatching { builder.addDisallowedApplication(packageName) }
                }
                var excludedCount = 0
                cleanedPackages.forEach { pkg ->
                    if (pkg != packageName) {
                        runCatching {
                            builder.addDisallowedApplication(pkg)
                            excludedCount++
                        }.onFailure { Timber.w("Skip missing disallowed app %s", pkg) }
                    }
                }
                Timber.d("Applied DISALLOW_SELECTED split tunneling excluding %d apps", excludedCount)
            }
        }
    }

    private fun startStatsAndFailoverMonitor(
        server: ServerNode,
        initialSettings: AppSettings,
        generation: Long
    ) {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            val uid = Process.myUid()
            var lastRx = 0L
            var lastTx = 0L
            val startDeviceRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
            val startDeviceTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
            var initialized = false
            var ticks = 0
            var consecutiveFailures = 0
            var consecutiveCoreDead = 0
            var rxBytesSinceLastProbe = 0L
            var liveSettings = initialSettings
            var wasShowingSpeed = initialSettings.showSpeedInNotification

            while (
                isActive &&
                !isStopping &&
                synchronized(tunLock) { tunInterface != null } &&
                (generation == 0L || tunnelManager.isCurrentGeneration(generation))
            ) {
                delay(1000L)
                if (isStopping || (generation != 0L && !tunnelManager.isCurrentGeneration(generation))) {
                    break
                }
                ticks++

                // Refresh live settings periodically so toggling failover or speed notification
                // takes effect immediately without requiring a manual reconnect.
                if (ticks % 5 == 0) {
                    liveSettings = runCatching { settingsDataStore.getCurrentSettings() }
                        .getOrDefault(liveSettings)
                    if (wasShowingSpeed && !liveSettings.showSpeedInNotification) {
                        updateNotification(
                            title = if (server.isDnsOnly) "WaveVPN DNS • ${server.name}" else "WaveVPN • ${server.flagEmoji} ${server.name}",
                            subtitle = if (server.isDnsOnly) "${server.protocolBadge} • Только DNS" else "${server.protocolBadge} • Защищено"
                        )
                    }
                    wasShowingSpeed = liveSettings.showSpeedInNotification

                    // Live native core watchdog: if Xray/hev-tunnel (or DNS engine) stopped unexpectedly while TUN is up,
                    // recover automatically instead of staying falsely "Connected".
                    val engineAlive = if (server.isDnsOnly) dnsTunnelEngine.isRunning else xrayCoreWrapper.isCoreHealthy()
                    if (!engineAlive) {
                        consecutiveCoreDead++
                        if (consecutiveCoreDead >= 2) {
                            Timber.w("Tunnel engine became unhealthy while connected to %s; triggering recovery", server.name)
                            if (!server.isDnsOnly && liveSettings.autoFailover && tunnelManager.isNetworkAvailable()) {
                                tunnelManager.triggerFailover(server.id)
                            } else {
                                tearDownLocked(
                                    errorMessage = if (server.isDnsOnly) {
                                        "DNS-туннель был остановлен. Подключитесь повторно."
                                    } else {
                                        "Соединение VPN-ядра прервано. Подключитесь повторно."
                                    },
                                    generation = generation,
                                    stopStartId = lastStartId
                                )
                            }
                            break
                        }
                    } else {
                        consecutiveCoreDead = 0
                    }
                }

                val tunnelStats = if (server.isDnsOnly) {
                    dnsTunnelEngine.getTrafficBytes()
                } else {
                    xrayCoreWrapper.getTunnelTrafficBytes()
                }
                val (curRx, curTx) = if (tunnelStats != null) {
                    tunnelStats
                } else {
                    val devRx = (TrafficStats.getTotalRxBytes().coerceAtLeast(0L) - startDeviceRx).coerceAtLeast(0L)
                    val devTx = (TrafficStats.getTotalTxBytes().coerceAtLeast(0L) - startDeviceTx).coerceAtLeast(0L)
                    devRx to devTx
                }

                val downBps = if (initialized) (curRx - lastRx).coerceAtLeast(0L) else 0L
                val upBps = if (initialized) (curTx - lastTx).coerceAtLeast(0L) else 0L
                rxBytesSinceLastProbe += downBps
                lastRx = curRx
                lastTx = curTx
                initialized = true

                tunnelManager.onServiceStatsUpdated(
                    downloadSpeedBps = downBps,
                    uploadSpeedBps = upBps,
                    totalRxBytes = curRx,
                    totalTxBytes = curTx
                )

                if (liveSettings.showSpeedInNotification && ticks % 2 == 0) {
                    val speedLine = "↓ ${formatSpeed(downBps)}   ↑ ${formatSpeed(upBps)} • ${server.protocolBadge}"
                    updateNotification(
                        title = if (server.isDnsOnly) "WaveVPN DNS • ${server.name}" else "WaveVPN • ${server.flagEmoji} ${server.name}",
                        subtitle = speedLine
                    )
                }

                // Traffic-aware end-to-end health watchdog every 45 seconds for automatic failover:
                // - Skipped for DNS-only tunnels (user explicitly chose a DNS server).
                // - Skips probing completely if real downlink traffic is actively flowing through the tunnel.
                if (ticks % 45 == 0) {
                    val hadRecentDownload = rxBytesSinceLastProbe > 512L
                    rxBytesSinceLastProbe = 0L
                    if (!liveSettings.autoFailover || server.isDnsOnly) {
                        consecutiveFailures = 0
                    } else if (hadRecentDownload) {
                        consecutiveFailures = 0
                    } else if (
                        !server.protocol.isWireGuardFamily &&
                        tunnelManager.isNetworkAvailable()
                    ) {
                        val failureThreshold = if (lastPhysicalIsCellular) 4 else 3
                        val tunnelAlive = xrayCoreWrapper.probeActiveTunnelMs(
                            baseClient = okHttpClient,
                            timeoutMs = if (lastPhysicalIsCellular) 5_000L else 3_800L
                        ) != null
                        if (!tunnelAlive && tunnelManager.isNetworkAvailable()) {
                            consecutiveFailures++
                            Timber.d(
                                "Idle tunnel health probe failed for %s (%d/%d)",
                                server.name,
                                consecutiveFailures,
                                failureThreshold
                            )
                            if (consecutiveFailures >= failureThreshold) {
                                Timber.w("Server %s failed %d end-to-end health checks; invoking failover", server.name, consecutiveFailures)
                                tunnelManager.triggerFailover(server.id)
                                break
                            }
                        } else {
                            consecutiveFailures = 0
                        }
                    }
                }
                if (uid < 0) break
            }
        }
    }

    /**
     * Schedules async, timeout-bounded tunnel teardown so onStartCommand(ACTION_DISCONNECT)
     * and onRevoke() NEVER hang even if a native JNI call is temporarily stuck holding establishMutex.
     */
    private fun scheduleStopTunnelAndSelf(
        errorMessage: String? = null,
        generation: Long = currentGeneration,
        stopStartId: Int? = null,
        notifyManager: Boolean = true
    ) {
        serviceScope.launch(NonCancellable) {
            val acquired = withTimeoutOrNull(550L) {
                establishMutex.withLock {
                    // If a newer ACTION_CONNECT arrived while we waited for establishMutex, let the new
                    // connect flow take over without firing a stale disconnect or killing the service.
                    if (!isStopping) return@withLock
                    tearDownLocked(errorMessage, generation, stopStartId, notifyManager)
                }
                true
            }
            if (acquired == null && isStopping) {
                Timber.w("establishMutex timed out during disconnect; forcing immediate non-mutex teardown")
                unregisterNetworkMonitor()
                networkHandoffJob?.cancel()
                monitorJob?.cancel()
                tunPumpJob?.cancel()
                lastPhysicalNetworkHandle = -1L
                runCatching { dnsTunnelEngine.stop() }
                runCatching { xrayCoreWrapper.forceStopTunnelNow() }
                closeTunQuietly()
                currentServer = null
                if (notifyManager) {
                    tunnelManager.onServiceDisconnected(errorMessage, generation)
                }
                if (isStopping) {
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    stopSelf()
                }
            }
        }
    }

    private suspend fun tearDownLocked(
        errorMessage: String? = null,
        generation: Long = currentGeneration,
        stopStartId: Int? = null,
        notifyManager: Boolean = true
    ) = withContext(NonCancellable) {
        unregisterNetworkMonitor()
        networkHandoffJob?.cancel()
        monitorJob?.cancel()
        tunPumpJob?.cancel()
        lastPhysicalNetworkHandle = -1L
        runCatching { dnsTunnelEngine.stop() }
        val stopped = withTimeoutOrNull(1100L) {
            runCatching { xrayCoreWrapper.stopTunnel() }
            true
        }
        if (stopped == null) {
            runCatching { xrayCoreWrapper.forceStopTunnelNow() }
        }
        closeTunQuietly()
        currentServer = null
        if (notifyManager) {
            tunnelManager.onServiceDisconnected(errorMessage, generation)
        }

        val stillOwnsLifecycle = isStopping ||
            (generation == 0L || currentGeneration == generation) ||
            (generation != 0L && !tunnelManager.isCurrentGeneration(generation))
        val noNewerStartCommand = isStopping || stopStartId == null || lastStartId == stopStartId
        if (stillOwnsLifecycle && noNewerStartCommand) {
            isStopping = true
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            if (stopStartId != null && lastStartId == stopStartId) {
                stopSelfResult(stopStartId)
            } else {
                stopSelf()
            }
        }
    }

    private fun closeTunQuietly() {
        val pfdToClose = synchronized(tunLock) {
            val current = tunInterface
            tunInterface = null
            current
        }
        runCatching { pfdToClose?.close() }
    }

    private fun promoteForeground(notification: Notification): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    }.onFailure { err ->
        Timber.e(err, "promoteForeground failed")
    }.getOrDefault(false)

    private fun updateNotification(title: String, subtitle: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(title, subtitle))
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, WaveVpnService::class.java).apply {
                action = ACTION_DISCONNECT
                putExtra(EXTRA_FROM_NOTIFICATION, true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wave_notification)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .addAction(
                R.drawable.ic_wave_notification,
                getString(R.string.action_disconnect),
                disconnectIntent
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String = when {
        bytesPerSec >= 1_048_576L -> "%.1f МБ/с".format(bytesPerSec / 1_048_576.0)
        bytesPerSec >= 1_024L -> "%.0f КБ/с".format(bytesPerSec / 1_024.0)
        else -> "$bytesPerSec Б/с"
    }
}
