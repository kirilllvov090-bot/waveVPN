package com.wavevpn.app.vpn

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.wavevpn.app.data.preferences.SettingsDataStore
import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.VpnProtocol
import com.wavevpn.app.domain.usecase.ServerPinger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import libXray.DialerController
import libXray.LibXray
import okhttp3.OkHttpClient
import okhttp3.Request
import org.amnezia.awg.hevtunnel.TProxyService
import timber.log.Timber
import java.io.File
import java.io.FileDescriptor
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Native Xray-core (`libXray.LibXray`) + `hev-socks5-tunnel` (`TProxyService`) tunnel engine.
 *
 * Lifecycle:
 * 1. `init(context, socketProtector)` registers Android `VpnService.protect(fd)` callback via `DialerController`.
 * 2. `startTunnel(jsonConfig, fd, onError)` starts native Xray-core SOCKS5 proxy (`127.0.0.1:10808`),
 *    verifies the SOCKS5 port is listening, then starts `TProxyService.TProxyStartService(hevConfig, fd)`.
 * 3. `stopTunnel()` cleanly stops `hev-socks5-tunnel` and `LibXray.stopXray()`.
 */
@Singleton
class XrayCoreWrapper @Inject constructor(
    @ApplicationContext private val appContext: Context
) {
    companion object {
        private const val TAG = "XrayCoreWrapper"
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val tunnelMutex = Mutex()
    private val hevNativeLock = Any()

    @Volatile
    private var contextRef: Context = appContext

    @Volatile
    private var protectSocketCallback: ((Int) -> Boolean)? = null

    @Volatile
    private var isXrayRunning: Boolean = false

    @Volatile
    private var isHevTunnelRunning: Boolean = false

    @Volatile
    var activeSocksPort: Int = 0
        private set

    private val dialerController by lazy {
        DialerController { fd ->
            protectSocketCallback?.invoke(fd.toInt()) ?: true
        }
    }

    private val nativeInitLock = Any()

    @Volatile
    private var nativeTouched: Boolean = false

    @Volatile
    private var cachedVersion: String? = null

    private fun ensureNativeTouched() {
        if (nativeTouched) return
        synchronized(nativeInitLock) {
            if (nativeTouched) return
            // gomobile's mobileinit inside libgojni.so redirects process stderr (fd 2) to a pipe
            // logged as E/GoLog. In an Android UI process, Skia/GLES drivers emit benign traces
            // (such as s_glBindAttribLocation) to stderr; restoring the original stderr fd right
            // after Go runtime init prevents false E/GoLog errors while keeping libXray intact.
            val savedStderr = runCatching { Os.dup(FileDescriptor.err) }.getOrNull()
            try {
                runCatching {
                    LibXray.touch()
                    nativeTouched = true
                }.onFailure { Timber.w(it, "LibXray.touch() failed") }
            } finally {
                if (savedStderr != null) {
                    runCatching { Os.dup2(savedStderr, OsConstants.STDERR_FILENO) }
                    runCatching { Os.close(savedStderr) }
                }
            }
        }
    }

    val isNativeLibXrayAvailable: Boolean
        get() = runCatching {
            ensureNativeTouched()
            nativeTouched
        }.getOrDefault(false)

    val coreVersion: String
        get() = "Xray-core ${getVersion()} (libXray + hev-tunnel)"

    fun registerProtectCallback(context: Context, protectSocket: ((Int) -> Boolean)? = null) {
        contextRef = context.applicationContext
        if (protectSocket != null) {
            protectSocketCallback = protectSocket
        }
    }

    fun warmUpNativeCore() {
        runCatching {
            ensureNativeTouched()
            LibXray.registerDialerController(dialerController)
            LibXray.registerListenerController(dialerController)
        }.onFailure { err ->
            Log.w(TAG, "warmUpNativeCore warning: ${err.message}", err)
        }
    }

    fun init(context: Context, protectSocket: ((Int) -> Boolean)? = null) {
        registerProtectCallback(context, protectSocket)
        warmUpNativeCore()
    }

    fun clearProtectCallback() {
        protectSocketCallback = null
    }

    fun getVersion(): String {
        cachedVersion?.let { return it }
        ensureNativeTouched()
        val raw = runCatching { LibXray.xrayVersion() }.getOrNull().orEmpty()
        val parsed = decodeCallResponse(raw)
        val version = parsed?.dataString?.takeIf { it.isNotBlank() } ?: "26.6.27"
        cachedVersion = version
        return version
    }

    fun buildXrayConfig(
        server: ServerNode,
        settings: AppSettings = AppSettings(),
        socksPort: Int = XrayConfigGenerator.LOCAL_SOCKS_PORT,
        systemDnsServers: List<String> = AndroidNetworkResolver.getSystemDnsServers(contextRef, settings.ipv6Enabled),
        preResolvedHosts: Map<String, String> = resolveServerHostsMap(server, settings)
    ): String = XrayConfigGenerator.buildXrayConfig(
        server = server,
        settings = settings,
        socksPort = socksPort,
        systemDnsServers = systemDnsServers,
        preResolvedHosts = preResolvedHosts
    )

    private fun resolveServerHostsMap(server: ServerNode, settings: AppSettings): Map<String, String> = runCatching {
        if (server.isRawXrayJson) {
            AndroidNetworkResolver.preResolveRawXrayHosts(
                context = contextRef,
                rawJson = server.extraConfig,
                preferIpv6 = settings.ipv6Enabled
            )
        } else if (!AndroidNetworkResolver.isIpLiteral(server.address)) {
            val ip = AndroidNetworkResolver.resolvePreferredIp(
                context = contextRef,
                host = server.address,
                preferIpv6 = settings.ipv6Enabled
            )
            if (!ip.isNullOrBlank()) mapOf(server.address.trim() to ip) else emptyMap()
        } else {
            emptyMap()
        }
    }.getOrDefault(emptyMap())

    fun writeConfigFile(server: ServerNode, settings: AppSettings): File {
        val configDir = File(contextRef.filesDir, "xray").apply { mkdirs() }
        val configFile = File(configDir, "active_config.json")
        configFile.writeText(buildXrayConfig(server, settings))
        return configFile
    }

    suspend fun startTunnel(
        jsonConfig: String,
        fd: Int,
        socksPort: Int = XrayConfigGenerator.LOCAL_SOCKS_PORT,
        enableIpv6: Boolean = false,
        onError: (String) -> Unit = {}
    ): Result<String> = withContext(Dispatchers.IO) {
        tunnelMutex.withLock {
            startTunnelLocked(
                jsonConfig = jsonConfig,
                fd = fd,
                socksPort = socksPort,
                enableIpv6 = enableIpv6,
                onError = onError
            )
        }
    }

    suspend fun startCore(
        server: ServerNode,
        settings: AppSettings,
        tunFd: Int,
        onError: (String) -> Unit = {}
    ): Result<String> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        // Resolve system DNS and server host IPs BEFORE acquiring tunnelMutex so slow mobile DNS
        // never blocks stopTunnel() or subsequent server switches
        val systemDns = AndroidNetworkResolver.getSystemDnsServers(contextRef, settings.ipv6Enabled)
        val preResolvedHosts = resolveServerHostsMap(server, settings)
        currentCoroutineContext().ensureActive()

        tunnelMutex.withLock {
            currentCoroutineContext().ensureActive()
            stopTunnelLocked()
            currentCoroutineContext().ensureActive()

            var socksPort = allocateFreeLocalPort(preferredPort = XrayConfigGenerator.LOCAL_SOCKS_PORT)
            var jsonConfig = buildXrayConfig(
                server = server,
                settings = settings,
                socksPort = socksPort,
                systemDnsServers = systemDns,
                preResolvedHosts = preResolvedHosts
            )
            var result = startTunnelLocked(
                jsonConfig = jsonConfig,
                fd = tunFd,
                socksPort = socksPort,
                enableIpv6 = settings.ipv6Enabled,
                onError = {}
            )

            // If a race condition caused "address already in use", immediately retry on an OS-assigned free port
            val firstErr = result.exceptionOrNull()?.message.orEmpty()
            if (result.isFailure && firstErr.contains("address already in use", ignoreCase = true)) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Port $socksPort busy on startCore; retrying with ephemeral port")
                stopTunnelLocked()
                currentCoroutineContext().ensureActive()
                socksPort = allocateFreeLocalPort(preferredPort = -1)
                jsonConfig = buildXrayConfig(
                    server = server,
                    settings = settings,
                    socksPort = socksPort,
                    systemDnsServers = systemDns,
                    preResolvedHosts = preResolvedHosts
                )
                result = startTunnelLocked(
                    jsonConfig = jsonConfig,
                    fd = tunFd,
                    socksPort = socksPort,
                    enableIpv6 = settings.ipv6Enabled,
                    onError = onError
                )
            } else if (result.isFailure) {
                onError(firstErr.ifBlank { "Ошибка запуска VPN-ядра" })
            }

            result
        }
    }

    private suspend fun startTunnelLocked(
        jsonConfig: String,
        fd: Int,
        socksPort: Int,
        enableIpv6: Boolean,
        onError: (String) -> Unit
    ): Result<String> {
        return try {
            currentCoroutineContext().ensureActive()
            stopTunnelLocked()
            currentCoroutineContext().ensureActive()

            val workDir = File(contextRef.filesDir, "xray").apply { mkdirs() }
            File(workDir, "active_config.json").writeText(jsonConfig)
            val hevConfigFile = File(workDir, "hev_tunnel.yml").apply {
                writeText(
                    XrayConfigGenerator.buildHevTunnelConfig(
                        socksPort = socksPort,
                        enableIpv6 = enableIpv6
                    )
                )
            }

            // Register socket protector with libXray before starting core
            // (hev-socks5-tunnel owns the Android TUN fd and forwards packets to 127.0.0.1:$socksPort)
            ensureNativeTouched()
            LibXray.registerDialerController(dialerController)
            LibXray.registerListenerController(dialerController)

            currentCoroutineContext().ensureActive()
            val runRequestBase64 = LibXray.newXrayRunFromJSONRequest(
                workDir.absolutePath,
                jsonConfig
            )
            val rawResponse = LibXray.runXrayFromJSON(runRequestBase64)
            val response = decodeCallResponse(rawResponse)
            Log.d(
                TAG,
                "runXrayFromJSON(port=$socksPort) response: success=${response?.success} error=${response?.error} data=${response?.dataString}"
            )

            if (response != null && !response.success) {
                val errMsg = response.error.ifBlank { "Не удалось запустить ядро Xray-core" }
                onError(errMsg)
                throw IllegalStateException(errMsg)
            }

            isXrayRunning = true
            activeSocksPort = socksPort

            // Wait for local SOCKS5 inbound (127.0.0.1:$socksPort) to start listening (4s headroom for low-end devices)
            val socksReady = waitForLocalPort(socksPort, timeoutMs = 4000L)
            currentCoroutineContext().ensureActive()
            if (!socksReady && !LibXray.getXrayState()) {
                val errMsg = "Локальный SOCKS5-прокси Xray не запустился"
                stopTunnelLocked()
                onError(errMsg)
                throw IllegalStateException(errMsg)
            }

            // Guard native hev-socks5-tunnel startup with hevNativeLock so stats/stop never race it
            currentCoroutineContext().ensureActive()
            synchronized(hevNativeLock) {
                TProxyService.TProxyStartService(hevConfigFile.absolutePath, fd)
                isHevTunnelRunning = true
            }

            Result.success("Xray-core ${getVersion()}")
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                stopTunnelLocked()
            }
            throw ce
        } catch (err: Throwable) {
            Log.e(TAG, "startTunnel failed: ${err.message}", err)
            withContext(NonCancellable) {
                stopTunnelLocked()
            }
            onError(err.localizedMessage ?: "Ошибка запуска VPN-ядра")
            Result.failure(err)
        }
    }

    suspend fun stopTunnel() = withContext(Dispatchers.IO + NonCancellable) {
        tunnelMutex.withLock {
            stopTunnelLocked()
        }
    }

    private suspend fun stopTunnelLocked() {
        val prevPort = activeSocksPort
        synchronized(hevNativeLock) {
            if (isHevTunnelRunning) {
                isHevTunnelRunning = false
                runCatching { TProxyService.TProxyStopService() }
                    .onFailure { Timber.w(it, "TProxyStopService error") }
            }
        }
        if (nativeTouched && (isXrayRunning || runCatching { LibXray.getXrayState() }.getOrDefault(false))) {
            runCatching {
                val raw = LibXray.stopXray()
                val resp = decodeCallResponse(raw)
                Log.d(TAG, "stopXray: success=${resp?.success} error=${resp?.error}")
            }.onFailure { Timber.w(it, "LibXray.stopXray error") }
            isXrayRunning = false
        }
        activeSocksPort = 0

        // Give Go runtime a short window to close listening sockets cleanly before any immediate restart
        if (prevPort > 0) {
            val deadline = SystemClock.elapsedRealtime() + 650L
            while (SystemClock.elapsedRealtime() < deadline) {
                val xrayStillUp = if (nativeTouched) {
                    runCatching { LibXray.getXrayState() }.getOrDefault(false)
                } else false
                if (!xrayStillUp && isLocalPortAvailable(prevPort)) break
                delay(35L)
            }
        }
    }

    suspend fun stopCore() = stopTunnel()

    private fun allocateFreeLocalPort(preferredPort: Int): Int {
        if (preferredPort in 1024..65535 && isLocalPortAvailable(preferredPort)) {
            return preferredPort
        }
        if (preferredPort > 0) {
            for (candidate in 10810..10899) {
                if (isLocalPortAvailable(candidate)) return candidate
            }
        }
        return runCatching {
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                socket.localPort
            }
        }.getOrElse { XrayConfigGenerator.LOCAL_SOCKS_PORT }
    }

    private fun isLocalPortAvailable(port: Int): Boolean = runCatching {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
            true
        }
    }.getOrDefault(false)

    /**
     * Reads [txPackets, txBytes, rxPackets, rxBytes] from hev-socks5-tunnel if active.
     * Guarded by [hevNativeLock] so stats polling can never race [TProxyService.TProxyStopService].
     */
    fun getTunnelTrafficBytes(): Pair<Long, Long>? = synchronized(hevNativeLock) {
        if (!isHevTunnelRunning) return null
        val stats = runCatching { TProxyService.TProxyGetStats() }.getOrNull() ?: return null
        if (stats.size >= 4) {
            // stats: [txPackets, txBytes, rxPackets, rxBytes]
            val txBytes = stats[1].coerceAtLeast(0L)
            val rxBytes = stats[3].coerceAtLeast(0L)
            return rxBytes to txBytes
        }
        return null
    }

    /**
     * Native Xray real-delay measurement using `LibXray.ping()` with mobile-resilient optimizations:
     * 1. Pre-resolves the server IP via Android `netd` (`AndroidNetworkResolver`) so Go/Xray dials the IP
     *    directly without hitting blocked `1.1.1.1`/`8.8.8.8` UDP:53 or broken Android `"localhost"` DNS.
     * 2. Injects real active carrier/Wi-Fi DNS servers from Android `LinkProperties`.
     * 3. Uses fast plain-HTTP-inside-encrypted-tunnel `generate_204` endpoints (Cloudflare -> Gstatic fallback)
     *    to eliminate slow double-TLS handshakes that time out on 4G/5G cellular networks.
     */
    suspend fun pingViaNativeCore(
        server: ServerNode,
        settings: AppSettings = AppSettings(),
        useConfirmationEndpoints: Boolean = false
    ): Long? =
        withContext(Dispatchers.IO) {
            val isComposite = server.isRawXrayJson
            val isCellular = AndroidNetworkResolver.isCellularActive(contextRef)
            val primaryTimeoutSec = when {
                isComposite && isCellular -> 8
                isComposite -> 6
                isCellular -> 6
                else -> 4
            }
            val fallbackTimeoutSec = if (isCellular) 5 else 3
            val outerTimeoutMs = if (isCellular) 12_500L else 8_500L
            val maxValidMs = if (isComposite || isCellular) 7_500L else 5_500L

            withTimeoutOrNull(outerTimeoutMs) {
                var tempFile: File? = null
                try {
                    runCatching {
                        ensureNativeTouched()
                        LibXray.registerDialerController(dialerController)
                    }

                    val systemDns = AndroidNetworkResolver.getSystemDnsServers(contextRef, settings.ipv6Enabled)
                    val resolvedIp = if (!isComposite) {
                        AndroidNetworkResolver.resolvePreferredIp(
                            context = contextRef,
                            host = server.address,
                            preferIpv6 = settings.ipv6Enabled
                        )
                    } else null
                    val preResolvedHosts = if (isComposite) {
                        AndroidNetworkResolver.preResolveRawXrayHosts(
                            context = contextRef,
                            rawJson = server.extraConfig,
                            preferIpv6 = settings.ipv6Enabled
                        )
                    } else {
                        if (!resolvedIp.isNullOrBlank() && !AndroidNetworkResolver.isIpLiteral(server.address)) {
                            mapOf(server.address.trim() to resolvedIp)
                        } else {
                            emptyMap()
                        }
                    }

                    val workDir = File(contextRef.cacheDir, "xray_ping").apply { mkdirs() }
                    val safeId = server.id.replace(Regex("[^A-Za-z0-9_-]"), "_").take(32)
                    tempFile = File(workDir, "ping_${safeId}_${System.nanoTime()}.json").apply {
                        writeText(
                            XrayConfigGenerator.buildPingConfigJson(
                                server = server,
                                settings = settings,
                                resolvedServerIp = resolvedIp,
                                systemDnsServers = systemDns,
                                preResolvedHosts = preResolvedHosts
                            )
                        )
                    }

                    val primaryUrl = when {
                        useConfirmationEndpoints && !isCellular -> RealDelayPinger.GENERATE_204_URL
                        useConfirmationEndpoints -> RealDelayPinger.FAST_HTTP_204_FALLBACK
                        else -> RealDelayPinger.FAST_HTTP_204_PRIMARY
                    }
                    val fallbackUrl = when {
                        useConfirmationEndpoints -> RealDelayPinger.FAST_HTTP_204_FALLBACK
                        else -> RealDelayPinger.FAST_HTTP_204_FALLBACK
                    }

                    val firstDelay = executeLibXrayPing(
                        workDir = workDir,
                        configFile = tempFile,
                        url = primaryUrl,
                        timeoutSec = primaryTimeoutSec,
                        maxValidMs = maxValidMs
                    )
                    if (firstDelay != null) return@withTimeoutOrNull firstDelay

                    if (fallbackUrl != primaryUrl) {
                        executeLibXrayPing(
                            workDir = workDir,
                            configFile = tempFile,
                            url = fallbackUrl,
                            timeoutSec = fallbackTimeoutSec,
                            maxValidMs = maxValidMs
                        )
                    } else {
                        null
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    Log.d(TAG, "pingViaNativeCore(${server.name}) exception: ${err.message}")
                    null
                } finally {
                    runCatching { tempFile?.delete() }
                }
            }
        }

    private fun executeLibXrayPing(
        workDir: File,
        configFile: File,
        url: String,
        timeoutSec: Int,
        maxValidMs: Long
    ): Long? {
        val pingPayload = buildJsonObject {
            put("datDir", workDir.absolutePath)
            put("configPath", configFile.absolutePath)
            put("timeout", timeoutSec)
            put("url", url)
            put("proxy", "")
        }.toString()
        val base64Req = Base64.getEncoder().encodeToString(pingPayload.toByteArray(StandardCharsets.UTF_8))
        val rawResp = LibXray.ping(base64Req)
        val resp = decodeCallResponse(rawResp)
        if (resp?.success == true) {
            return resp.dataLong?.takeIf { it in 1L..maxValidMs }
        }
        Log.d(TAG, "LibXray.ping($url) failed: ${resp?.error}")
        return null
    }

    private suspend fun waitForLocalPort(port: Int, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            currentCoroutineContext().ensureActive()
            val open = runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), 150)
                    true
                }
            }.getOrDefault(false)
            if (open) return true
            delay(60L)
        }
        return false
    }

    private data class DecodedCallResponse(
        val success: Boolean,
        val error: String,
        val dataString: String,
        val dataLong: Long?
    )

    private fun decodeCallResponse(raw: String?): DecodedCallResponse? {
        if (raw.isNullOrBlank()) return null
        val jsonText = if (raw.trimStart().startsWith("{")) {
            raw
        } else {
            runCatching {
                val clean = raw.trim()
                val padded = when (clean.length % 4) {
                    2 -> "$clean=="
                    3 -> "$clean="
                    else -> clean
                }
                String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
            }.getOrNull() ?: return null
        }

        val obj = runCatching { json.parseToJsonElement(jsonText) as? JsonObject }.getOrNull()
            ?: return null
        val success = (obj["success"] as? JsonPrimitive)?.booleanOrNull ?: true
        val error = (obj["error"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val dataPrim = obj["data"] as? JsonPrimitive
        return DecodedCallResponse(
            success = success,
            error = error,
            dataString = dataPrim?.contentOrNull.orEmpty(),
            dataLong = dataPrim?.longOrNull ?: dataPrim?.contentOrNull?.toLongOrNull()
        )
    }
}

/**
 * Production ServerPinger with mobile/Wi-Fi resilient 2-stage probing:
 * 1. `measureLatencyMs`: binds to the active physical Android Network, resolves ALL IPv4/IPv6 records via
 *    Android `netd` (trying IPv4 first, with IPv6/NAT64 fallback), and measures TCP connect time.
 * 2. `verifyProxyDelayMs`: REAL end-to-end proxy test through native `LibXray.ping()` using pre-resolved IPs,
 *    carrier system DNS, and fast HTTP `generate_204` endpoints inside the encrypted tunnel.
 */
@Singleton
class RealDelayPinger @Inject constructor(
    @ApplicationContext private val context: Context,
    private val xrayCoreWrapper: XrayCoreWrapper,
    private val okHttpClient: OkHttpClient,
    private val settingsDataStore: SettingsDataStore
) : ServerPinger {

    companion object {
        const val GENERATE_204_URL = "https://www.gstatic.com/generate_204"
        const val FAST_HTTP_204_PRIMARY = "http://cp.cloudflare.com/generate_204"
        const val FAST_HTTP_204_FALLBACK = "http://connectivitycheck.gstatic.com/generate_204"
        private const val WIFI_TCP_TIMEOUT_MS = 2600
        private const val CELLULAR_TCP_TIMEOUT_MS = 3800
    }

    override val isMobileNetwork: Boolean
        get() = AndroidNetworkResolver.isCellularActive(context)

    private suspend fun currentSettings(): AppSettings =
        runCatching { settingsDataStore.getCurrentSettings() }.getOrDefault(AppSettings())

    override suspend fun measureLatencyMs(server: ServerNode): Long? = withContext(Dispatchers.IO) {
        if (!hasValidEndpointAndCredentials(server)) return@withContext null

        val settings = currentSettings()
        val cellular = AndroidNetworkResolver.isCellularActive(context)

        if (server.isRawXrayJson) {
            // Composite Xray JSON (burstObservatory / balancers / loopback):
            // Quickly probe first host if available, otherwise return a nominal latency so Stage 2
            // verifies it ONCE via native Xray core instead of running two 8-second pings back-to-back.
            val firstHost = AndroidNetworkResolver.extractOutboundHostsFromRawJson(server.extraConfig).firstOrNull()
            if (firstHost != null) {
                val quickTcp = connectTcpBestAddress(firstHost, 443, settings.ipv6Enabled, cellular)
                if (quickTcp != null) return@withContext quickTcp
            }
            return@withContext 180L
        }

        val outerTimeout = if (cellular) 5800L else 4200L
        withTimeoutOrNull(outerTimeout) {
            when (server.protocol) {
                VpnProtocol.HYSTERIA2 -> {
                    // Hysteria2 runs over UDP/QUIC; quick DNS reachability in Stage 1, full Xray check in Stage 2
                    measureDnsResolveMs(server.address, settings.ipv6Enabled)
                }
                VpnProtocol.WIREGUARD, VpnProtocol.AMNEZIA_WG -> {
                    // WireGuard/AWG runs over UDP; verify DNS resolution + endpoint validity
                    measureDnsResolveMs(server.address, settings.ipv6Enabled)
                }
                else -> {
                    connectTcpBestAddress(
                        host = server.address,
                        port = server.port,
                        preferIpv6 = settings.ipv6Enabled,
                        isCellular = cellular
                    )
                }
            }
        }
    }

    override suspend fun verifyProxyDelayMs(server: ServerNode): Long? = withContext(Dispatchers.IO) {
        if (!hasValidEndpointAndCredentials(server)) return@withContext null

        val settings = currentSettings()
        when {
            server.isRawXrayJson -> {
                xrayCoreWrapper.pingViaNativeCore(server, settings, useConfirmationEndpoints = false)
            }
            server.protocol.isWireGuardFamily -> {
                // Verify both keys are present (base64 WireGuard keys are ~44 chars) and endpoint resolves.
                // Because LibXray.ping() cannot tunnel WireGuard UDP, avoid returning a fake 1ms DNS-cache hit
                // that would falsely beat real proxy-verified Xray servers during auto-select.
                if (server.publicKey.trim().length < 32 || server.uuidOrPassword.trim().length < 32) {
                    return@withContext null
                }
                val dnsMs = measureDnsResolveMs(server.address, settings.ipv6Enabled) ?: return@withContext null
                maxOf(dnsMs, 280L)
            }
            else -> {
                // Real end-to-end TLS/Reality/VLESS/VMess/Trojan/SS/Hysteria2 request through the node
                xrayCoreWrapper.pingViaNativeCore(server, settings, useConfirmationEndpoints = false)
            }
        }
    }

    override suspend fun verifyProxyConfirmationMs(server: ServerNode): Long? = withContext(Dispatchers.IO) {
        if (!hasValidEndpointAndCredentials(server)) return@withContext null

        val settings = currentSettings()
        when {
            server.isRawXrayJson -> {
                xrayCoreWrapper.pingViaNativeCore(server, settings, useConfirmationEndpoints = true)
            }
            server.protocol.isWireGuardFamily -> {
                if (server.publicKey.trim().length < 32 || server.uuidOrPassword.trim().length < 32) {
                    return@withContext null
                }
                val dnsMs = measureDnsResolveMs(server.address, settings.ipv6Enabled) ?: return@withContext null
                maxOf(dnsMs, 280L)
            }
            else -> {
                // Independent Google/HTTPS confirmation check verifying real international routing & stability
                xrayCoreWrapper.pingViaNativeCore(server, settings, useConfirmationEndpoints = true)
            }
        }
    }

    /**
     * Resolves all IP addresses via Android's active physical network (`netd`) and attempts TCP connect
     * on up to 2 addresses (IPv4 first, then secondary IPv4 or IPv6 NAT64 fallback).
     */
    private fun connectTcpBestAddress(
        host: String,
        port: Int,
        preferIpv6: Boolean,
        isCellular: Boolean
    ): Long? {
        val addresses = AndroidNetworkResolver.resolveAllAddresses(context, host, preferIpv6)
            .take(2)
        if (addresses.isEmpty()) return null

        val primaryTimeout = if (isCellular) CELLULAR_TCP_TIMEOUT_MS else WIFI_TCP_TIMEOUT_MS
        val fallbackTimeout = if (isCellular) 2400 else 1800

        for ((index, addr) in addresses.withIndex()) {
            val timeoutMs = if (index == 0) primaryTimeout else fallbackTimeout
            val start = SystemClock.elapsedRealtime()
            val measured = runCatching {
                AndroidNetworkResolver.createPhysicalSocket(context).use { socket ->
                    socket.connect(InetSocketAddress(addr, port), timeoutMs)
                    (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
                }
            }.getOrNull()
            if (measured != null) return measured
        }
        return null
    }

    private fun hasValidEndpointAndCredentials(server: ServerNode): Boolean {
        if (server.isRawXrayJson) return true
        val host = server.address.trim().lowercase()
        if (host.isEmpty() || server.port !in 1..65535) return false
        if (host == "0.0.0.0" || host == "127.0.0.1" || host == "::1" || host == "localhost" || host == "example.com") {
            return false
        }
        if (server.uuidOrPassword.isBlank()) return false
        if (server.security.equals("reality", ignoreCase = true) && server.publicKey.isBlank()) {
            return false
        }
        if (server.protocol.isWireGuardFamily && server.publicKey.isBlank()) {
            return false
        }
        return true
    }

    private fun measureDnsResolveMs(host: String, preferIpv6: Boolean): Long? = runCatching {
        val start = SystemClock.elapsedRealtime()
        val addr = AndroidNetworkResolver.resolvePreferredIp(context, host, preferIpv6)
        if (addr.isNullOrBlank() || addr == "0.0.0.0" || addr.startsWith("127.")) return null
        (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
    }.getOrNull()

    suspend fun probeGenerate204Ms(): Long? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(4000L) {
            runCatching {
                val client = okHttpClient.newBuilder()
                    .connectTimeout(3000, TimeUnit.MILLISECONDS)
                    .readTimeout(3000, TimeUnit.MILLISECONDS)
                    .build()
                val start = SystemClock.elapsedRealtime()
                val request = Request.Builder()
                    .url(FAST_HTTP_204_PRIMARY)
                    .head()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.code in 200..299) {
                        (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
                    } else null
                }
            }.getOrNull()
        }
    }
}
