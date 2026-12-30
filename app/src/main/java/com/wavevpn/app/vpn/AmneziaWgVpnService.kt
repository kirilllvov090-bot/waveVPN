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
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.Process
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.wavevpn.app.domain.model.SplitTunnelMode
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

/**
 * Isolated VPN Service running in its own Linux process (`android:process=":awg"`) exclusively
 * for WireGuard and AmneziaWG (`libam-go.so`).
 *
 * Isolating `libam-go.so` into `:awg` guarantees that Go runtime #2 (AmneziaWG) NEVER shares a
 * process with Go runtime #1 (`libXray` / `libgojni.so`), eliminating POSIX signal-handler
 * crashes (`SIGSEGV` / `SIGABRT`) when connecting via WireGuard / AmneziaWG `.conf` config files.
 */
class AmneziaWgVpnService : VpnService() {

    companion object {
        private const val TAG = "AmneziaWgVpnService"

        const val ACTION_CONNECT = "com.wavevpn.app.AWG_ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.wavevpn.app.AWG_ACTION_DISCONNECT"

        const val EXTRA_SERVER_ID = "extra_server_id"
        const val EXTRA_SERVER_NAME = "extra_server_name"
        const val EXTRA_SERVER_FLAG = "extra_server_flag"
        const val EXTRA_PROTOCOL_BADGE = "extra_protocol_badge"
        const val EXTRA_INI_CONFIG = "extra_ini_config"
        const val EXTRA_SELECTION_MODE = "extra_selection_mode"
        const val EXTRA_CONNECT_GENERATION = "extra_connect_generation"
        const val EXTRA_CANCEL_GENERATION = "extra_cancel_generation"
        const val EXTRA_SILENT_HANDOFF = "extra_silent_handoff"
        const val EXTRA_IPV6_ENABLED = "extra_ipv6_enabled"
        const val EXTRA_DNS_PRIMARY = "extra_dns_primary"
        const val EXTRA_DNS_SECONDARY = "extra_dns_secondary"
        const val EXTRA_SPLIT_MODE = "extra_split_mode"
        const val EXTRA_SPLIT_PACKAGES = "extra_split_packages"
        const val EXTRA_SHOW_SPEED = "extra_show_speed"
        const val EXTRA_FROM_NOTIFICATION = "extra_from_notification"

        // Package-scoped IPC broadcasts back to TunnelManager in the main process
        const val BROADCAST_CONNECTED = "com.wavevpn.app.BROADCAST_AWG_CONNECTED"
        const val BROADCAST_STATS = "com.wavevpn.app.BROADCAST_AWG_STATS"
        const val BROADCAST_DISCONNECTED = "com.wavevpn.app.BROADCAST_AWG_DISCONNECTED"

        const val EXTRA_CORE_LABEL = "extra_core_label"
        const val EXTRA_ERROR_MESSAGE = "extra_error_message"
        const val EXTRA_FORCE_DISCONNECT = "extra_force_disconnect"
        const val EXTRA_DOWN_BPS = "extra_down_bps"
        const val EXTRA_UP_BPS = "extra_up_bps"
        const val EXTRA_TOTAL_RX = "extra_total_rx"
        const val EXTRA_TOTAL_TX = "extra_total_tx"

        private const val CHANNEL_ID = "wave_vpn_tunnel_channel"
        private const val NOTIFICATION_ID = 4202
        private const val CONFIG_PREP_TIMEOUT_MS = 5_000L
        private const val AWG_START_TIMEOUT_MS = 10_000L
    }

    private data class ActiveAwgRequest(
        val serverId: String,
        val serverName: String,
        val serverFlag: String,
        val protocolBadge: String,
        val rawIni: String,
        val modeName: String,
        val generation: Long,
        val ipv6Enabled: Boolean,
        val dnsPrimary: String,
        val dnsSecondary: String,
        val splitMode: SplitTunnelMode,
        val splitPackages: Set<String>,
        val showSpeed: Boolean
    )

    private lateinit var awgCore: AmneziaWgCoreWrapper
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val establishMutex = Mutex()
    private var establishJob: Job? = null
    private var monitorJob: Job? = null
    private var networkHandoffJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var activeRequest: ActiveAwgRequest? = null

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
        awgCore = AmneziaWgCoreWrapper(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            null -> {
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            ACTION_DISCONNECT -> {
                val cancelGen = intent.getLongExtra(EXTRA_CANCEL_GENERATION, 0L)
                val silentHandoff = intent.getBooleanExtra(EXTRA_SILENT_HANDOFF, false)
                minAcceptedGeneration = maxOf(minAcceptedGeneration, cancelGen, currentGeneration + 1L)
                isStopping = true
                val fromNotification = intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)
                establishJob?.cancel()
                networkHandoffJob?.cancel()
                monitorJob?.cancel()
                val reportGen = if (cancelGen != 0L) cancelGen else currentGeneration
                scheduleStopTunnelAndSelf(
                    errorMessage = null,
                    generation = reportGen,
                    stopStartId = startId,
                    forceExternalBroadcast = fromNotification,
                    notifyManager = !silentHandoff
                )
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val req = ActiveAwgRequest(
                    serverId = intent.getStringExtra(EXTRA_SERVER_ID).orEmpty(),
                    serverName = intent.getStringExtra(EXTRA_SERVER_NAME).orEmpty().ifBlank { "AmneziaWG" },
                    serverFlag = intent.getStringExtra(EXTRA_SERVER_FLAG).orEmpty().ifBlank { "\uD83C\uDF10" },
                    protocolBadge = intent.getStringExtra(EXTRA_PROTOCOL_BADGE).orEmpty().ifBlank { "AmneziaWG" },
                    rawIni = intent.getStringExtra(EXTRA_INI_CONFIG).orEmpty(),
                    modeName = intent.getStringExtra(EXTRA_SELECTION_MODE).orEmpty(),
                    generation = intent.getLongExtra(EXTRA_CONNECT_GENERATION, 0L),
                    ipv6Enabled = intent.getBooleanExtra(EXTRA_IPV6_ENABLED, false),
                    dnsPrimary = intent.getStringExtra(EXTRA_DNS_PRIMARY).orEmpty().ifBlank { "1.1.1.1" },
                    dnsSecondary = intent.getStringExtra(EXTRA_DNS_SECONDARY).orEmpty().ifBlank { "8.8.8.8" },
                    splitMode = intent.getStringExtra(EXTRA_SPLIT_MODE)
                        ?.let { runCatching { SplitTunnelMode.valueOf(it) }.getOrNull() }
                        ?: SplitTunnelMode.ALL_APPS,
                    splitPackages = intent.getStringArrayListExtra(EXTRA_SPLIT_PACKAGES)?.toSet().orEmpty(),
                    showSpeed = intent.getBooleanExtra(EXTRA_SHOW_SPEED, true)
                )

                val staleBeforeStart = req.generation != 0L && req.generation < minAcceptedGeneration

                // Always promote before stopping to satisfy Android O+ startForegroundService() rule
                val promoted = promoteForeground(
                    buildNotification(
                        title = "WaveVPN • Подключение…",
                        subtitle = "Запускаем защищённый туннель ${req.protocolBadge}"
                    )
                )
                if (staleBeforeStart) {
                    Log.d(TAG, "Discarding stale AWG ACTION_CONNECT gen=${req.generation} (min=$minAcceptedGeneration)")
                    if (isStopping || !awgCore.isRunning) {
                        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                        stopSelfResult(startId)
                    }
                    return START_NOT_STICKY
                }
                if (!promoted) {
                    sendDisconnectedBroadcast(
                        req.generation,
                        "Система ограничила запуск VPN в фоне. Откройте приложение."
                    )
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }

                isStopping = false
                currentGeneration = req.generation
                activeRequest = req

                networkHandoffJob?.cancel()
                establishJob?.cancel()
                establishJob = serviceScope.launch {
                    establishMutex.withLock {
                        if (isStaleConnect(req.generation)) {
                            releaseForegroundIfIdle(startId, req.generation)
                            return@withLock
                        }
                        establishAwgTunnel(req, startId)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by system")
        minAcceptedGeneration = maxOf(minAcceptedGeneration, currentGeneration + 1L)
        isStopping = true
        establishJob?.cancel()
        networkHandoffJob?.cancel()
        monitorJob?.cancel()
        scheduleStopTunnelAndSelf(
            errorMessage = "Разрешение VPN было отозвано системой",
            generation = currentGeneration,
            stopStartId = null,
            forceExternalBroadcast = true
        )
        super.onRevoke()
    }

    override fun onDestroy() {
        minAcceptedGeneration = maxOf(minAcceptedGeneration, currentGeneration + 1L)
        isStopping = true
        unregisterNetworkMonitor()
        establishJob?.cancel()
        networkHandoffJob?.cancel()
        monitorJob?.cancel()
        val scopeToCancel = serviceScope
        CoroutineScope(Dispatchers.IO).launch(NonCancellable) {
            var cleanStop = true
            val locked = withTimeoutOrNull(750L) {
                establishMutex.withLock {
                    val stopped = withTimeoutOrNull(850L) {
                        runCatching { awgCore.stopTunnel() }.getOrDefault(false)
                    }
                    if (stopped != true) {
                        cleanStop = runCatching { awgCore.forceTurnOffNow() }.getOrDefault(false)
                    }
                }
                true
            }
            if (locked == null) {
                cleanStop = runCatching { awgCore.forceTurnOffNow() }.getOrDefault(false)
            }
            scopeToCancel.cancel()
            if (!cleanStop) {
                Log.w(TAG, "Native AWG teardown hung in onDestroy; terminating isolated :awg process to release TUN fd")
                delay(120L)
                Process.killProcess(Process.myPid())
            }
        }
        super.onDestroy()
    }

    private fun isStaleConnect(generation: Long): Boolean {
        if (isStopping) return true
        if (generation != 0L && (generation < minAcceptedGeneration || currentGeneration != generation)) {
            return true
        }
        return false
    }

    private fun releaseForegroundIfIdle(startId: Int, generation: Long) {
        if (!isStaleConnect(generation)) return
        if (isStopping || lastStartId == startId) {
            activeRequest = null
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            if (lastStartId == startId) {
                stopSelfResult(startId)
            } else if (isStopping) {
                stopSelf()
            }
        }
    }

    private suspend fun establishAwgTunnel(req: ActiveAwgRequest, startId: Int) {
        try {
            currentCoroutineContext().ensureActive()
            if (isStaleConnect(req.generation)) {
                releaseForegroundIfIdle(startId, req.generation)
                return
            }

            // Unregister network monitor BEFORE stopping old TUN so switching servers
            // never triggers a stale networkHandoffJob back to the previous config.
            unregisterNetworkMonitor()
            networkHandoffJob?.cancel()
            monitorJob?.cancel()
            val stoppedOld = withTimeoutOrNull(1200L) {
                runCatching { awgCore.stopTunnel() }
                true
            }
            if (stoppedOld == null) {
                runCatching { awgCore.forceTurnOffNow() }
            }

            if (req.rawIni.isBlank()) {
                tearDownLocked("Пустая конфигурация WireGuard / AmneziaWG", req.generation, stopStartId = startId)
                return
            }

            // 1. Parse, sanitize, pre-resolve endpoint IP, load libam-go.so, and build AWG-Quick INI string
            //    with a strict cancellable timeout BEFORE establishing/detaching TUN FD.
            val prepared = NativeBlockingGuard.runCancellable(timeoutMs = CONFIG_PREP_TIMEOUT_MS) {
                val awgConfig = awgCore.parseSanitizedConfig(req.rawIni, preferIpv6 = req.ipv6Enabled)
                val awgQuickConfig = awgCore.prepareAwgTurnOnConfig(awgConfig, preferIpv6 = req.ipv6Enabled)
                awgConfig to awgQuickConfig
            }
            val (awgConfig, awgQuickConfig) = when (prepared) {
                is BlockingCallResult.Success -> prepared.value
                is BlockingCallResult.Failure -> throw prepared.error
                BlockingCallResult.TimedOut -> {
                    tearDownLocked(
                        "Превышено время подготовки конфигурации AmneziaWG",
                        req.generation,
                        stopStartId = startId
                    )
                    return
                }
            }

            currentCoroutineContext().ensureActive()
            if (isStaleConnect(req.generation)) {
                releaseForegroundIfIdle(startId, req.generation)
                return
            }

            val iface = awgConfig.`interface`
            val mtu = iface.mtu.orElse(1280).coerceIn(1200, 1420)

            val builder = Builder()
                .setSession("WaveVPN • ${req.serverName}")
                .setMtu(mtu)

            var hasIpv4 = false
            var hasIpv6 = false
            if (iface.addresses.isEmpty()) {
                builder.addAddress("10.0.0.2", 32)
                hasIpv4 = true
            } else {
                val ipv4Addrs = iface.addresses.filter { it.address.hostAddress?.contains(":") == false }
                iface.addresses.forEach { net ->
                    val hostAddr = net.address.hostAddress ?: return@forEach
                    val isV6 = hostAddr.contains(":")
                    if (isV6 && !req.ipv6Enabled && ipv4Addrs.isNotEmpty()) return@forEach
                    runCatching {
                        builder.addAddress(hostAddr, net.mask)
                        if (isV6) hasIpv6 = true else hasIpv4 = true
                    }.onFailure { err ->
                        Log.w(TAG, "Skipping invalid TUN address $hostAddr/${net.mask}: ${err.message}")
                    }
                }
                if (!hasIpv4 && !hasIpv6) {
                    builder.addAddress("10.0.0.2", 32)
                    hasIpv4 = true
                }
            }

            var addedDns = false
            if (iface.dnsServers.isNotEmpty()) {
                iface.dnsServers.forEach { dns ->
                    val dnsAddr = dns.hostAddress ?: return@forEach
                    if (dnsAddr.contains(":") && !req.ipv6Enabled) return@forEach
                    runCatching {
                        builder.addDnsServer(dnsAddr)
                        addedDns = true
                    }.onFailure { err ->
                        Log.w(TAG, "Skipping invalid DNS server $dnsAddr: ${err.message}")
                    }
                }
            }
            if (!addedDns) {
                var fallbackOk = false
                runCatching { builder.addDnsServer(req.dnsPrimary); fallbackOk = true }
                runCatching { builder.addDnsServer(req.dnsSecondary); fallbackOk = true }
                if (!fallbackOk) {
                    runCatching { builder.addDnsServer("1.1.1.1") }
                    runCatching { builder.addDnsServer("8.8.8.8") }
                }
            }

            var addedRoutes = false
            awgConfig.peers.forEach { peer ->
                peer.allowedIps.forEach { allowed ->
                    val addr = allowed.address.hostAddress ?: return@forEach
                    val isV6 = addr.contains(":")
                    if ((!isV6 && hasIpv4) || (isV6 && hasIpv6 && req.ipv6Enabled)) {
                        runCatching {
                            builder.addRoute(addr, allowed.mask)
                            addedRoutes = true
                        }.onFailure { err ->
                            Log.w(TAG, "Skipping invalid route $addr/${allowed.mask}: ${err.message}")
                        }
                    }
                }
            }
            if (!addedRoutes) {
                if (hasIpv4) builder.addRoute("0.0.0.0", 0)
                if (hasIpv6 && req.ipv6Enabled) builder.addRoute("::", 0)
            }

            val activeNet = findActivePhysicalNetwork()
            val isCellular = isNetworkCellular(activeNet)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(isCellular)
            }
            // Match org.amnezia.awg.backend.GoBackend: allow AF_INET/AF_INET6 and require blocking TUN FD
            runCatching { builder.allowFamily(OsConstants.AF_INET) }
            runCatching { builder.allowFamily(OsConstants.AF_INET6) }
            builder.setBlocking(true)

            applySplitTunneling(builder, req)

            if (isStaleConnect(req.generation)) {
                releaseForegroundIfIdle(startId, req.generation)
                return
            }

            val pfd = builder.establish()
            if (pfd == null) {
                tearDownLocked(
                    "Не удалось создать TUN-интерфейс AmneziaWG. Проверьте VPN-разрешение.",
                    req.generation,
                    stopStartId = startId
                )
                return
            }
            if (isStaleConnect(req.generation)) {
                runCatching { pfd.close() }
                releaseForegroundIfIdle(startId, req.generation)
                return
            }

            bindUnderlyingPhysicalNetwork(activeNet)

            // Detach FD for GoBackend ownership (closed automatically inside startTunnel on failure)
            val detachedFd = pfd.detachFd()
            val coreResult = withTimeoutOrNull(AWG_START_TIMEOUT_MS) {
                awgCore.startTunnel(
                    awgQuickConfig = awgQuickConfig,
                    detachedTunFd = detachedFd,
                    protectSocket = { socketFd -> protect(socketFd) }
                )
            }
            if (coreResult == null) {
                val clean = runCatching { awgCore.forceTurnOffNow() }.getOrDefault(false)
                tearDownLocked(
                    "Превышено время запуска AmneziaWG. Попробуйте другой сервер.",
                    req.generation,
                    stopStartId = startId
                )
                if (!clean && isStopping) {
                    delay(180L)
                    Process.killProcess(Process.myPid())
                }
                return
            }
            if (coreResult.isFailure) {
                val msg = coreResult.exceptionOrNull()?.localizedMessage ?: "неизвестная ошибка"
                tearDownLocked("Ошибка запуска AmneziaWG: $msg", req.generation, stopStartId = startId)
                return
            }

            if (isStaleConnect(req.generation)) {
                tearDownLocked(null, req.generation, stopStartId = startId)
                return
            }

            val coreLabel = coreResult.getOrDefault("AmneziaWG")
            sendConnectedBroadcast(req.generation, coreLabel)
            updateNotification(
                title = "WaveVPN • ${req.serverFlag} ${req.serverName}",
                subtitle = "${req.protocolBadge} • Защищено ($coreLabel)"
            )

            registerNetworkMonitor()
            startStatsMonitor(req)
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                val stopped = withTimeoutOrNull(900L) {
                    runCatching { awgCore.stopTunnel() }.getOrDefault(false)
                }
                if (stopped != true) {
                    runCatching { awgCore.forceTurnOffNow() }
                }
                releaseForegroundIfIdle(startId, req.generation)
            }
            throw ce
        } catch (err: Throwable) {
            Log.e(TAG, "establishAwgTunnel failed: ${err.message}", err)
            tearDownLocked(
                "Сбой туннеля AmneziaWG: ${err.localizedMessage ?: err.javaClass.simpleName}",
                req.generation,
                stopStartId = startId
            )
        }
    }

    private fun startStatsMonitor(req: ActiveAwgRequest) {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            var lastRx = 0L
            var lastTx = 0L
            val startDeviceRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
            val startDeviceTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
            var initialized = false
            var ticks = 0

            while (isActive && !isStopping && awgCore.isRunning && currentGeneration == req.generation) {
                delay(1000L)
                ticks++

                val tunnelStats = awgCore.getTrafficBytes()
                val (curRx, curTx) = if (tunnelStats != null) {
                    tunnelStats
                } else {
                    val devRx = (TrafficStats.getTotalRxBytes().coerceAtLeast(0L) - startDeviceRx).coerceAtLeast(0L)
                    val devTx = (TrafficStats.getTotalTxBytes().coerceAtLeast(0L) - startDeviceTx).coerceAtLeast(0L)
                    devRx to devTx
                }

                val downBps = if (initialized) (curRx - lastRx).coerceAtLeast(0L) else 0L
                val upBps = if (initialized) (curTx - lastTx).coerceAtLeast(0L) else 0L
                lastRx = curRx
                lastTx = curTx
                initialized = true

                sendStatsBroadcast(req.generation, downBps, upBps, curRx, curTx)

                if (req.showSpeed && ticks % 2 == 0) {
                    val speedLine = "↓ ${formatSpeed(downBps)}   ↑ ${formatSpeed(upBps)} • ${req.protocolBadge}"
                    updateNotification(
                        title = "WaveVPN • ${req.serverFlag} ${req.serverName}",
                        subtitle = speedLine
                    )
                }
            }

            // If native AmneziaWG stopped unexpectedly while this session was still active, clean up UI/notification
            if (isActive && !isStopping && currentGeneration == req.generation && !awgCore.isRunning) {
                Log.w(TAG, "AmneziaWG core stopped unexpectedly for gen=${req.generation}; tearing down cleanly")
                establishMutex.withLock {
                    if (!isStopping && currentGeneration == req.generation && !awgCore.isRunning) {
                        tearDownLocked(
                            errorMessage = "Туннель AmneziaWG неожиданно остановился",
                            generation = req.generation,
                            stopStartId = lastStartId
                        )
                    }
                }
            }
        }
    }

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

                // Re-protect active WG UDP sockets immediately on any network event
                awgCore.protectCurrentSockets { fd -> protect(fd) }

                val genuinelySwitched = previousEstablished != -1L && handle != previousEstablished
                val req = activeRequest
                if (genuinelySwitched && req != null && !isStopping) {
                    Log.i(TAG, "Physical network changed (handle=$previousEstablished -> $handle, cellular=$previousCellular -> $isCellular); refreshing AWG tunnel")
                    networkHandoffJob?.cancel()
                    networkHandoffJob = serviceScope.launch {
                        delay(1800L)
                        if (isStopping || currentGeneration != req.generation) return@launch
                        val livePhysical = findActivePhysicalNetwork()?.networkHandle ?: lastPhysicalNetworkHandle
                        if (livePhysical == establishedNetworkHandle) {
                            return@launch
                        }
                        val latestReq = activeRequest ?: req
                        if (awgCore.isRunning) {
                            establishMutex.withLock {
                                if (!isStopping && currentGeneration == latestReq.generation) {
                                    establishAwgTunnel(latestReq, lastStartId)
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
            Log.w(TAG, "Failed to register default network callback: ${err.message}")
        }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        }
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
            setUnderlyingNetworks(null)
            if (network != null) {
                lastPhysicalNetworkHandle = network.networkHandle
                establishedNetworkHandle = network.networkHandle
                lastPhysicalIsCellular = isNetworkCellular(network)
            }
        }
    }

    private fun applySplitTunneling(builder: Builder, req: ActiveAwgRequest) {
        val cleanedPackages = req.splitPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        when (req.splitMode) {
            SplitTunnelMode.ALL_APPS -> {
                // AmneziaWG protects its own UDP sockets via protect(fd); keeping WaveVPN inside TUN
                // ensures IP checks reflect the real VPN exit IP.
            }
            SplitTunnelMode.ALLOW_SELECTED -> {
                cleanedPackages.forEach { pkg ->
                    runCatching { builder.addAllowedApplication(pkg) }
                }
            }
            SplitTunnelMode.DISALLOW_SELECTED -> {
                cleanedPackages.forEach { pkg ->
                    runCatching { builder.addDisallowedApplication(pkg) }
                }
            }
        }
    }

    private fun scheduleStopTunnelAndSelf(
        errorMessage: String? = null,
        generation: Long = currentGeneration,
        stopStartId: Int? = null,
        forceExternalBroadcast: Boolean = false,
        notifyManager: Boolean = true
    ) {
        serviceScope.launch(NonCancellable) {
            val acquired = withTimeoutOrNull(600L) {
                establishMutex.withLock {
                    if (!isStopping) return@withLock
                    tearDownLocked(errorMessage, generation, stopStartId, forceExternalBroadcast, notifyManager)
                }
                true
            }
            if (acquired == null && isStopping) {
                Log.w(TAG, "establishMutex timed out during AWG disconnect; forcing immediate teardown")
                unregisterNetworkMonitor()
                networkHandoffJob?.cancel()
                monitorJob?.cancel()
                lastPhysicalNetworkHandle = -1L
                val clean = runCatching { awgCore.forceTurnOffNow() }.getOrDefault(false)
                activeRequest = null
                if (notifyManager) {
                    sendDisconnectedBroadcast(generation, errorMessage, forceExternalBroadcast)
                }
                if (isStopping) {
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    stopSelf()
                    // Isolated :awg process emergency kill if native Go hung while holding a detached TUN fd
                    if (!clean || awgCore.isRunning) {
                        Log.w(TAG, "Native AWG core hung during disconnect; killing isolated :awg process to drop TUN")
                        delay(200L)
                        if (isStopping) {
                            Process.killProcess(Process.myPid())
                        }
                    }
                }
            }
        }
    }

    private suspend fun tearDownLocked(
        errorMessage: String? = null,
        generation: Long = currentGeneration,
        stopStartId: Int? = null,
        forceExternalBroadcast: Boolean = false,
        notifyManager: Boolean = true
    ) = withContext(NonCancellable) {
        unregisterNetworkMonitor()
        networkHandoffJob?.cancel()
        monitorJob?.cancel()
        lastPhysicalNetworkHandle = -1L
        var clean = true
        val stopped = withTimeoutOrNull(1100L) {
            runCatching { awgCore.stopTunnel() }.getOrDefault(false)
        }
        if (stopped != true) {
            clean = runCatching { awgCore.forceTurnOffNow() }.getOrDefault(false)
        }
        activeRequest = null
        if (notifyManager) {
            sendDisconnectedBroadcast(generation, errorMessage, forceExternalBroadcast)
        }

        val stillOwnsLifecycle = isStopping ||
            (generation == 0L || currentGeneration == generation) ||
            (generation != 0L && generation < minAcceptedGeneration)
        val noNewerStartCommand = isStopping || stopStartId == null || lastStartId == stopStartId
        if (stillOwnsLifecycle && noNewerStartCommand) {
            isStopping = true
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            if (stopStartId != null && lastStartId == stopStartId) {
                stopSelfResult(stopStartId)
            } else {
                stopSelf()
            }
            if (!clean) {
                Log.w(TAG, "Native AWG stopTunnel timed out; killing isolated :awg process to guarantee TUN close")
                delay(180L)
                if (isStopping) {
                    Process.killProcess(Process.myPid())
                }
            }
        }
    }

    private fun sendConnectedBroadcast(generation: Long, coreLabel: String) {
        sendBroadcast(
            Intent(BROADCAST_CONNECTED).apply {
                setPackage(packageName)
                putExtra(EXTRA_CONNECT_GENERATION, generation)
                putExtra(EXTRA_CORE_LABEL, coreLabel)
            }
        )
    }

    private fun sendStatsBroadcast(
        generation: Long,
        downBps: Long,
        upBps: Long,
        totalRx: Long,
        totalTx: Long
    ) {
        sendBroadcast(
            Intent(BROADCAST_STATS).apply {
                setPackage(packageName)
                putExtra(EXTRA_CONNECT_GENERATION, generation)
                putExtra(EXTRA_DOWN_BPS, downBps)
                putExtra(EXTRA_UP_BPS, upBps)
                putExtra(EXTRA_TOTAL_RX, totalRx)
                putExtra(EXTRA_TOTAL_TX, totalTx)
            }
        )
    }

    private fun sendDisconnectedBroadcast(
        generation: Long,
        errorMessage: String?,
        forceExternal: Boolean = false
    ) {
        sendBroadcast(
            Intent(BROADCAST_DISCONNECTED).apply {
                setPackage(packageName)
                putExtra(EXTRA_CONNECT_GENERATION, generation)
                putExtra(EXTRA_FORCE_DISCONNECT, forceExternal)
                if (errorMessage != null) {
                    putExtra(EXTRA_ERROR_MESSAGE, errorMessage)
                }
            }
        )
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
        Log.e(TAG, "promoteForeground failed: ${err.message}", err)
    }.getOrDefault(false)

    private fun updateNotification(title: String, subtitle: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(title, subtitle))
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, AmneziaWgVpnService::class.java).apply {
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
