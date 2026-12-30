package com.wavevpn.app.vpn

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import com.wavevpn.app.domain.model.ServerNode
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
import org.amnezia.awg.GoBackend
import org.amnezia.awg.config.Config
import timber.log.Timber
import java.io.BufferedReader
import java.io.File
import java.io.StringReader
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sanitizes WireGuard / AmneziaWG `.conf` INI files so third-party configs (wg-quick, Telegram bots,
 * AmneziaVPN, Cloudflare WARP, etc.) never fail [Config.parse] and stay stable on mobile 4G/5G NAT.
 */
object WireGuardConfigSanitizer {

    private val STANDARD_INTERFACE_KEYS = mapOf(
        "privatekey" to "PrivateKey",
        "address" to "Address",
        "dns" to "DNS",
        "mtu" to "MTU",
        "listenport" to "ListenPort"
    )

    private val AWG_V1_INTERFACE_KEYS = mapOf(
        "jc" to "Jc",
        "jmin" to "Jmin",
        "jmax" to "Jmax",
        "s1" to "S1",
        "s2" to "S2",
        "h1" to "H1",
        "h2" to "H2",
        "h3" to "H3",
        "h4" to "H4"
    )

    private val AWG_V2_INTERFACE_KEYS = mapOf(
        "s3" to "S3",
        "s4" to "S4",
        "i1" to "I1",
        "i2" to "I2",
        "i3" to "I3",
        "i4" to "I4",
        "i5" to "I5",
        "j1" to "J1",
        "j2" to "J2",
        "j3" to "J3",
        "itime" to "Itime"
    )

    private val CPS_RAW_VALUE_KEYS = setOf("i1", "i2", "i3", "i4", "i5", "j1", "j2", "j3")

    private val ALLOWED_PEER_KEYS = mapOf(
        "publickey" to "PublicKey",
        "presharedkey" to "PresharedKey",
        "endpoint" to "Endpoint",
        "allowedips" to "AllowedIPs",
        "persistentkeepalive" to "PersistentKeepalive"
    )

    /**
     * Cleans an arbitrary WireGuard / AmneziaWG INI config:
     * - Strips UTF-8 BOM, desktop wg-quick directives (`Table`, `PreUp`, `PostUp`, `SaveConfig`, `FwMark`, etc.),
     *   blank values, and inline `#` comments.
     * - Clamps MTU into mobile-safe `[1200..1420]` (defaulting to `1280` when absent so LTE/5G never blackholes).
     * - Guarantees `Address`, `AllowedIPs`, and `PersistentKeepalive = 25` (prevents 4G/5G NAT silent drops).
     * - Optionally pre-resolves domain `Endpoint` hosts via [endpointHostResolver] so Go/Java never stalls on DNS.
     */
    fun sanitize(
        rawIni: String,
        includeAwgV2Keys: Boolean = true,
        includeAwgV1Keys: Boolean = true,
        endpointHostResolver: ((String) -> String?)? = null
    ): String {
        val allowedInterface = linkedMapOf<String, String>().apply {
            putAll(STANDARD_INTERFACE_KEYS)
            if (includeAwgV1Keys) putAll(AWG_V1_INTERFACE_KEYS)
            if (includeAwgV2Keys) putAll(AWG_V2_INTERFACE_KEYS)
        }

        val interfaceEntries = linkedMapOf<String, String>()
        val peers = mutableListOf<LinkedHashMap<String, String>>()
        var currentSection = ""
        var currentPeer: LinkedHashMap<String, String>? = null

        val normalized = rawIni
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')

        for (rawLine in normalized.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) continue

            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                val sec = trimmed.substring(1, trimmed.length - 1).trim().lowercase()
                currentSection = sec
                if (sec == "peer") {
                    currentPeer = linkedMapOf()
                    peers.add(currentPeer)
                } else {
                    currentPeer = null
                }
                continue
            }

            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0) continue
            val rawKey = trimmed.substring(0, eqIdx).trim().lowercase()
            val afterEq = trimmed.substring(eqIdx + 1)
            val rawVal = if (rawKey in CPS_RAW_VALUE_KEYS) {
                afterEq.trim()
            } else {
                stripInlineComment(afterEq).trim()
            }
            if (rawVal.isEmpty()) continue

            when (currentSection) {
                "interface" -> {
                    val canonical = allowedInterface[rawKey] ?: continue
                    val finalVal = when (rawKey) {
                        "mtu" -> {
                            val parsedMtu = rawVal.toIntOrNull()
                            if (parsedMtu != null) parsedMtu.coerceIn(1200, 1420).toString() else "1280"
                        }
                        "dns" -> sanitizeDnsList(rawVal)
                        else -> rawVal
                    }
                    if (finalVal.isNotEmpty()) {
                        interfaceEntries[canonical] = finalVal
                    }
                }
                "peer" -> {
                    val peerMap = currentPeer ?: continue
                    val canonical = ALLOWED_PEER_KEYS[rawKey] ?: continue
                    val finalVal = when (rawKey) {
                        "endpoint" -> resolveEndpointIfNeeded(rawVal, endpointHostResolver)
                        "persistentkeepalive" -> {
                            val sec = rawVal.toIntOrNull()?.coerceIn(10, 60) ?: 25
                            sec.toString()
                        }
                        else -> rawVal
                    }
                    if (finalVal.isNotEmpty()) {
                        peerMap[canonical] = finalVal
                    }
                }
            }
        }

        // Fill safe mobile-resilient defaults if absent
        if ("Address" !in interfaceEntries) {
            interfaceEntries["Address"] = "10.0.0.2/32"
        }
        if ("MTU" !in interfaceEntries) {
            interfaceEntries["MTU"] = "1280"
        }

        val out = StringBuilder()
        out.appendLine("[Interface]")
        for ((k, v) in interfaceEntries) {
            out.appendLine("$k = $v")
        }

        for (peerMap in peers) {
            if ("PublicKey" !in peerMap) continue
            if ("AllowedIPs" !in peerMap) {
                peerMap["AllowedIPs"] = "0.0.0.0/0, ::/0"
            }
            if ("PersistentKeepalive" !in peerMap) {
                peerMap["PersistentKeepalive"] = "25"
            }
            out.appendLine()
            out.appendLine("[Peer]")
            for ((k, v) in peerMap) {
                out.appendLine("$k = $v")
            }
        }

        return out.toString().trim()
    }

    private fun stripInlineComment(value: String): String {
        val hashIdx = value.indexOf('#')
        val semiIdx = value.indexOf(';')
        val cut = listOf(hashIdx, semiIdx).filter { it >= 0 }.minOrNull()
        return if (cut != null) value.substring(0, cut) else value
    }

    private fun sanitizeDnsList(rawDns: String): String {
        val tokens = rawDns.split(',', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filter { token ->
                // Accept IP literals and valid hostnames; skip garbage tokens
                token.all { ch -> ch.isLetterOrDigit() || ch == '.' || ch == ':' || ch == '-' }
            }
        return tokens.joinToString(", ")
    }

    private fun resolveEndpointIfNeeded(
        endpoint: String,
        resolver: ((String) -> String?)?
    ): String {
        val trimmed = endpoint.trim()
        if (resolver == null) return trimmed

        val (host, port) = splitEndpointHostPort(trimmed) ?: return trimmed
        if (AndroidNetworkResolver.isIpLiteral(host)) return trimmed

        val resolved = runCatching { resolver(host) }.getOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() && AndroidNetworkResolver.isIpLiteral(it) }
            ?: return trimmed

        return if (resolved.contains(':')) "[$resolved]:$port" else "$resolved:$port"
    }

    private fun splitEndpointHostPort(endpoint: String): Pair<String, Int>? {
        val trimmed = endpoint.trim()
        if (trimmed.startsWith("[")) {
            val endBracket = trimmed.indexOf(']')
            if (endBracket <= 1) return null
            val host = trimmed.substring(1, endBracket)
            val portStr = trimmed.substring(endBracket + 1).removePrefix(":")
            val port = portStr.toIntOrNull() ?: return null
            return host to port
        }
        val lastColon = trimmed.lastIndexOf(':')
        if (lastColon <= 0 || lastColon >= trimmed.lastIndex) return null
        val host = trimmed.substring(0, lastColon).trim()
        val port = trimmed.substring(lastColon + 1).trim().toIntOrNull() ?: return null
        if (host.isEmpty() || port !in 1..65535) return null
        return host to port
    }
}

/**
 * Native AmneziaWG + WireGuard userspace VPN engine backed by `libam-go.so`
 * (`com.zaneschepke:amneziawg-android`).
 *
 * IMPORTANT: Native `libam-go.so` (Go runtime #2) MUST ONLY be loaded inside the isolated `:awg`
 * process ([AmneziaWgVpnService]) so it NEVER shares a Linux process with `libXray` (`libgojni.so`).
 */
@Singleton
class AmneziaWgCoreWrapper @Inject constructor(
    @ApplicationContext private val appContext: Context
) {
    companion object {
        private const val TAG = "AmneziaWgCoreWrapper"
        private const val INTERFACE_NAME = "wave0"
        private val nativeLoaded = AtomicBoolean(false)

        fun buildIniForServer(server: ServerNode): String {
            val existing = server.extraConfig.trim()
            if (existing.contains("[Interface]", ignoreCase = true) &&
                existing.contains("[Peer]", ignoreCase = true)
            ) {
                return existing
            }
            return buildString {
                appendLine("[Interface]")
                appendLine("PrivateKey = ${server.uuidOrPassword}")
                appendLine("Address = 10.0.0.2/32")
                appendLine("DNS = 1.1.1.1, 8.8.8.8")
                appendLine("MTU = 1280")
                appendLine()
                appendLine("[Peer]")
                appendLine("PublicKey = ${server.publicKey}")
                val endpoint = if (server.address.contains(":") && !server.address.startsWith("[")) {
                    "[${server.address}]:${server.port}"
                } else {
                    "${server.address}:${server.port}"
                }
                appendLine("Endpoint = $endpoint")
                appendLine("AllowedIPs = 0.0.0.0/0, ::/0")
                appendLine("PersistentKeepalive = 25")
            }.trim()
        }
    }

    private val tunnelMutex = Mutex()
    private val handleLock = Any()
    private val sessionToken = AtomicLong(0L)

    @Volatile
    private var currentHandle: Int = -1

    val isRunning: Boolean
        get() = currentHandle >= 0

    /**
     * Safe UI version label that NEVER loads `libam-go.so` in the main process.
     */
    val coreVersion: String
        get() = if (nativeLoaded.get()) "AmneziaWG ${getVersion()}" else "AmneziaWG 2.3.7"

    fun ensureNativeLoaded(): Boolean {
        if (nativeLoaded.get()) return true
        return try {
            System.loadLibrary("am-go")
            nativeLoaded.set(true)
            true
        } catch (err: Throwable) {
            Log.e(TAG, "Failed to load native library libam-go.so: ${err.message}", err)
            false
        }
    }

    fun getVersion(): String {
        if (!nativeLoaded.get()) return "2.3.7"
        return runCatching { GoBackend.awgVersion() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "2.3.7"
    }

    /**
     * Parses raw WireGuard / AmneziaWG INI configuration with automatic sanitization,
     * pre-resolved endpoints (mobile DNS resilience), and graceful AWG2 -> AWG1 -> WG fallback
     * so valid user configs never crash on unknown or newer obfuscation directives.
     */
    fun parseSanitizedConfig(
        rawIni: String,
        preferIpv6: Boolean = false
    ): Config {
        val resolver: (String) -> String? = { host ->
            AndroidNetworkResolver.resolvePreferredIp(appContext, host, preferIpv6)
        }
        val candidates = listOf(
            WireGuardConfigSanitizer.sanitize(rawIni, includeAwgV2Keys = true, includeAwgV1Keys = true, endpointHostResolver = resolver),
            WireGuardConfigSanitizer.sanitize(rawIni, includeAwgV2Keys = false, includeAwgV1Keys = true, endpointHostResolver = resolver),
            WireGuardConfigSanitizer.sanitize(rawIni, includeAwgV2Keys = false, includeAwgV1Keys = false, endpointHostResolver = resolver)
        )
        var lastError: Throwable? = null
        for (candidate in candidates) {
            try {
                return BufferedReader(StringReader(candidate)).use { reader ->
                    Config.parse(reader)
                }
            } catch (err: Throwable) {
                lastError = err
                Log.w(TAG, "Config.parse pass failed (${err.javaClass.simpleName}): ${err.message}")
            }
        }
        throw IllegalArgumentException(
            "Некорректный конфиг-файл WireGuard/AmneziaWG: ${lastError?.localizedMessage ?: "ошибка разбора"}",
            lastError
        )
    }

    /**
     * Prepares the AWG-Quick INI string expected by `amneziawg-android:2.3.7`'s `GoBackend.awgTurnOn`
     * (supporting WireGuard, AmneziaWG 1.0, AmneziaWG 1.5, and AmneziaWG 2.0 including `S3`/`S4`,
     * `H1`-`H4` ranges, `I1`-`I5` CPS packets, `J1`-`J3`, `Itime`) and loads `libam-go.so` BEFORE
     * establishing or detaching any Android TUN file descriptor.
     */
    fun prepareAwgTurnOnConfig(config: Config, preferIpv6: Boolean = false): String {
        if (!ensureNativeLoaded()) {
            throw IllegalStateException("Не удалось загрузить нативную библиотеку AmneziaWG (libam-go.so)")
        }
        val preferIpv4 = !preferIpv6
        return config.toAwgQuickStringResolved(false, false, preferIpv4, appContext)
    }

    /**
     * Starts the native AmneziaWG/WireGuard Go userspace tunnel taking ownership of [detachedTunFd].
     * Protects both IPv4 and IPv6 UDP sockets immediately and closes [detachedTunFd] cleanly if startup fails.
     */
    suspend fun startTunnel(
        awgQuickConfig: String,
        detachedTunFd: Int,
        protectSocket: (Int) -> Boolean
    ): Result<String> = withContext(Dispatchers.IO) {
        tunnelMutex.withLock {
            var fdOwnedByGo = false
            try {
                currentCoroutineContext().ensureActive()
                val myToken = sessionToken.incrementAndGet()
                stopTunnelLocked(invalidateSession = false)
                currentCoroutineContext().ensureActive()
                if (sessionToken.get() != myToken) {
                    throw CancellationException("AmneziaWG start superseded before awgTurnOn")
                }

                if (!ensureNativeLoaded()) {
                    throw IllegalStateException("Не удалось загрузить нативную библиотеку AmneziaWG (libam-go.so)")
                }

                // Match org.amnezia.awg.backend.GoBackend: pass app dataDir as UAPI socket directory
                val uapiDir = appContext.dataDir.apply { mkdirs() }
                Log.d(TAG, "Starting AmneziaWG tunnel (fd=$detachedTunFd, uapi=${uapiDir.absolutePath})")

                // NEVER hold handleLock across blocking GoBackend.awgTurnOn() so forceTurnOffNow()
                // can never deadlock if awgTurnOn stalls. If cancelled/timed out, late handles auto-close!
                val turnOnResult = NativeBlockingGuard.runCancellable(
                    timeoutMs = 8_000L,
                    onAbandonedSuccess = { lateHandle ->
                        if (lateHandle >= 0) {
                            Log.w(TAG, "Closing late AmneziaWG handle=$lateHandle after cancel/timeout")
                            NativeBlockingGuard.runTeardownWithTimeout(1_000L) {
                                GoBackend.awgTurnOff(lateHandle)
                            }
                        } else if (detachedTunFd >= 0) {
                            runCatching { ParcelFileDescriptor.adoptFd(detachedTunFd).close() }
                        }
                    }
                ) {
                    GoBackend.awgTurnOn(
                        INTERFACE_NAME,
                        detachedTunFd,
                        awgQuickConfig,
                        uapiDir.absolutePath
                    )
                }

                val handle = when (turnOnResult) {
                    is BlockingCallResult.Success -> turnOnResult.value
                    is BlockingCallResult.Failure -> throw turnOnResult.error
                    BlockingCallResult.TimedOut -> {
                        // Go may still hold detachedTunFd; avoid double-closing an fd in use by native thread
                        fdOwnedByGo = true
                        throw IllegalStateException("Превышено время запуска AmneziaWG")
                    }
                }

                if (handle < 0) {
                    throw IllegalStateException("AmneziaWG awgTurnOn вернул ошибку (код $handle)")
                }
                fdOwnedByGo = true

                val accepted = synchronized(handleLock) {
                    if (sessionToken.get() == myToken) {
                        currentHandle = handle
                        true
                    } else {
                        false
                    }
                }
                if (!accepted) {
                    NativeBlockingGuard.runTeardownWithTimeout(1_000L) {
                        GoBackend.awgTurnOff(handle)
                    }
                    throw CancellationException("AmneziaWG start cancelled during awgTurnOn")
                }

                // Protect underlying UDP sockets immediately (and re-verify briefly in case Go binds lazily)
                protectActiveSocketsLocked(handle, protectSocket)
                delay(160L)
                currentCoroutineContext().ensureActive()
                if (sessionToken.get() != myToken) {
                    throw CancellationException("AmneziaWG start cancelled after awgTurnOn")
                }
                protectActiveSocketsLocked(handle, protectSocket)

                Result.success("AmneziaWG ${getVersion()}")
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    if (!fdOwnedByGo && detachedTunFd >= 0) {
                        runCatching { ParcelFileDescriptor.adoptFd(detachedTunFd).close() }
                    }
                    stopTunnelLocked(invalidateSession = false)
                }
                throw ce
            } catch (err: Throwable) {
                Log.e(TAG, "startTunnel failed: ${err.message}", err)
                withContext(NonCancellable) {
                    if (!fdOwnedByGo && detachedTunFd >= 0) {
                        runCatching { ParcelFileDescriptor.adoptFd(detachedTunFd).close() }
                    }
                    stopTunnelLocked(invalidateSession = false)
                }
                Result.failure(err)
            }
        }
    }

    fun protectCurrentSockets(protectSocket: (Int) -> Boolean) {
        synchronized(handleLock) {
            val handle = currentHandle
            if (handle >= 0) {
                protectActiveSocketsUnsafe(handle, protectSocket)
            }
        }
    }

    private fun protectActiveSocketsLocked(handle: Int, protectSocket: (Int) -> Boolean) {
        synchronized(handleLock) {
            if (currentHandle == handle && handle >= 0) {
                protectActiveSocketsUnsafe(handle, protectSocket)
            }
        }
    }

    private fun protectActiveSocketsUnsafe(handle: Int, protectSocket: (Int) -> Boolean) {
        val sockV4 = runCatching { GoBackend.awgGetSocketV4(handle) }.getOrDefault(-1)
        val sockV6 = runCatching { GoBackend.awgGetSocketV6(handle) }.getOrDefault(-1)
        if (sockV4 >= 0) {
            val ok = runCatching { protectSocket(sockV4) }.getOrDefault(false)
            Log.d(TAG, "protect(sockV4=$sockV4) -> $ok")
        }
        if (sockV6 >= 0) {
            val ok = runCatching { protectSocket(sockV6) }.getOrDefault(false)
            Log.d(TAG, "protect(sockV6=$sockV6) -> $ok")
        }
    }

    suspend fun stopTunnel(): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        sessionToken.incrementAndGet()
        tunnelMutex.withLock {
            stopTunnelLocked(invalidateSession = false)
        }
    }

    /**
     * Emergency non-mutex teardown used when disconnect times out waiting for a stuck startTunnel().
     * Returns `true` if teardown finished cleanly within timeout, `false` if native Go hung.
     */
    fun forceTurnOffNow(): Boolean = stopTunnelLocked(invalidateSession = true)

    private fun stopTunnelLocked(invalidateSession: Boolean = true): Boolean {
        if (invalidateSession) {
            sessionToken.incrementAndGet()
        }
        val handle = synchronized(handleLock) {
            val h = currentHandle
            currentHandle = -1
            h
        }
        if (handle >= 0) {
            val completed = NativeBlockingGuard.runTeardownWithTimeout(1_000L) {
                try {
                    GoBackend.awgTurnOff(handle)
                    Log.d(TAG, "Stopped AmneziaWG tunnel (handle=$handle)")
                } catch (err: Throwable) {
                    Timber.w(err, "GoBackend.awgTurnOff failed")
                }
            }
            return completed
        }
        return true
    }

    /**
     * Reads live `(rxBytes, txBytes)` directly from AmneziaWG UAPI config output.
     */
    fun getTrafficBytes(): Pair<Long, Long>? {
        val uapi = synchronized(handleLock) {
            val handle = currentHandle
            if (handle < 0) return null
            runCatching { GoBackend.awgGetConfig(handle) }.getOrNull()
        } ?: return null
        var rxTotal = 0L
        var txTotal = 0L
        var found = false
        for (line in uapi.lineSequence()) {
            when {
                line.startsWith("rx_bytes=") -> {
                    rxTotal += line.substringAfter('=').trim().toLongOrNull() ?: 0L
                    found = true
                }
                line.startsWith("tx_bytes=") -> {
                    txTotal += line.substringAfter('=').trim().toLongOrNull() ?: 0L
                    found = true
                }
            }
        }
        return if (found) rxTotal to txTotal else null
    }
}
