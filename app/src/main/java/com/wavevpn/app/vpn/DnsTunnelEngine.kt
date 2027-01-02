package com.wavevpn.app.vpn

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.parser.CustomDnsParser
import com.wavevpn.app.domain.parser.CustomDnsTransport
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.SocketFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Pure-Kotlin DNS-only VPN tunnel engine for custom user-defined DNS servers.
 *
 * Only routes the virtual DNS IP (`10.111.222.2/32`) through Android's VPN TUN interface so
 * all normal internet traffic stays direct at full Wi-Fi / 4G / 5G speed while every DNS query
 * on the device is forwarded through the user's chosen DNS server (DoT, DoH, or UDP/TCP DNS)
 * over protected sockets (`VpnService.protect`).
 */
@Singleton
class DnsTunnelEngine @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val baseOkHttpClient: OkHttpClient
) {
    companion object {
        const val DNS_TUN_IPV4 = "10.111.222.1"
        const val DNS_VIRTUAL_SERVER_IPV4 = "10.111.222.2"
        const val DNS_TUN_MTU = 1500
        private const val DNS_MEDIA_TYPE = "application/dns-message"
        private const val UPSTREAM_TIMEOUT_MS = 3_200
        private const val MAX_CONCURRENT_QUERIES = 64

        /**
         * Minimal RFC 1035 DNS A query for `example.com` used to verify/probe upstream DNS servers.
         */
        internal fun buildProbeQuery(txId: Int = 0x42A1): ByteArray {
            val out = ByteArray(29)
            out[0] = ((txId ushr 8) and 0xFF).toByte()
            out[1] = (txId and 0xFF).toByte()
            out[2] = 0x01 // Standard query, RD=1
            out[3] = 0x00
            out[4] = 0x00
            out[5] = 0x01 // QDCOUNT = 1
            // QNAME: 7 "example" 3 "com" 0
            val qname = byteArrayOf(
                7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(),
                'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
                3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
                0
            )
            System.arraycopy(qname, 0, out, 12, qname.size)
            out[25] = 0x00
            out[26] = 0x01 // QTYPE = A
            out[27] = 0x00
            out[28] = 0x01 // QCLASS = IN
            return out
        }

        internal fun isValidDnsResponse(response: ByteArray?, expectedTxId: Int? = null): Boolean {
            if (response == null || response.size < 12) return false
            val isResponseFlag = (response[2].toInt() and 0x80) != 0
            if (!isResponseFlag) return false
            if (expectedTxId != null) {
                val txId = ((response[0].toInt() and 0xFF) shl 8) or (response[1].toInt() and 0xFF)
                if (txId != (expectedTxId and 0xFFFF)) return false
            }
            return true
        }
    }

    private sealed interface UpstreamEndpoint {
        val label: String

        data class Udp(
            val host: String,
            val addresses: List<InetAddress>,
            val port: Int
        ) : UpstreamEndpoint {
            override val label: String = if (port == 53) "DNS • IP" else "DNS • IP:$port"
        }

        data class Dot(
            val host: String,
            val addresses: List<InetAddress>,
            val port: Int
        ) : UpstreamEndpoint {
            override val label: String = "DNS • DoT"
        }

        data class Doh(
            val host: String,
            val addresses: List<InetAddress>,
            val port: Int,
            val path: String
        ) : UpstreamEndpoint {
            val url: String
                get() {
                    val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
                    val portPart = if (port != 443) ":$port" else ""
                    val cleanPath = if (path.startsWith("/")) path else "/$path"
                    return "https://$hostPart$portPart$cleanPath"
                }
            override val label: String = "DNS • DoH"
        }
    }

    private val running = AtomicBoolean(false)
    private val rxBytes = AtomicLong(0L)
    private val txBytes = AtomicLong(0L)
    private val lifecycleLock = Any()
    private val tunWriteLock = Any()

    @Volatile
    private var engineScope: CoroutineScope? = null

    @Volatile
    private var pumpJob: Job? = null

    @Volatile
    private var activeDotForwarder: PersistentDotForwarder? = null

    @Volatile
    private var activeDohClient: OkHttpClient? = null

    val isRunning: Boolean
        get() = running.get()

    fun getTrafficBytes(): Pair<Long, Long> = rxBytes.get() to txBytes.get()

    /**
     * Resolves and probes the custom DNS upstream BEFORE opening the Android TUN interface,
     * then starts the asynchronous TUN UDP/53 packet pump.
     */
    suspend fun startWithDeferredTun(
        server: ServerNode,
        settings: AppSettings,
        protectSocket: (Socket) -> Boolean,
        protectDatagram: (DatagramSocket) -> Boolean,
        openTun: () -> ParcelFileDescriptor?
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            currentCoroutineContext().ensureActive()
            stop()

            val endpoint = resolveAndDetectUpstream(
                server = server,
                preferIpv6 = settings.ipv6Enabled,
                protectSocket = protectSocket,
                protectDatagram = protectDatagram
            ).getOrElse { err ->
                return@withContext Result.failure(err)
            }

            currentCoroutineContext().ensureActive()

            val pfd = openTun()
                ?: return@withContext Result.failure(
                    IllegalStateException("Не удалось создать DNS TUN-интерфейс. Проверьте разрешение VPN.")
                )

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dotForwarder = (endpoint as? UpstreamEndpoint.Dot)?.let {
                PersistentDotForwarder(it, protectSocket)
            }
            val dohClient = (endpoint as? UpstreamEndpoint.Doh)?.let {
                buildProtectedDohClient(it.addresses, protectSocket)
            }

            synchronized(lifecycleLock) {
                engineScope = scope
                activeDotForwarder = dotForwarder
                activeDohClient = dohClient
                rxBytes.set(0L)
                txBytes.set(0L)
                running.set(true)
            }

            val querySemaphore = Semaphore(MAX_CONCURRENT_QUERIES)
            val job = scope.launch {
                runTunLoop(
                    pfd = pfd,
                    endpoint = endpoint,
                    dotForwarder = dotForwarder,
                    dohClient = dohClient,
                    protectSocket = protectSocket,
                    protectDatagram = protectDatagram,
                    querySemaphore = querySemaphore
                )
            }
            synchronized(lifecycleLock) {
                pumpJob = job
            }

            Timber.i("DnsTunnelEngine started: server=%s endpoint=%s", server.name, endpoint.label)
            Result.success(endpoint.label)
        } catch (ce: CancellationException) {
            stop()
            throw ce
        } catch (err: Throwable) {
            stop()
            Timber.e(err, "DnsTunnelEngine failed to start for %s", server.name)
            Result.failure(err)
        }
    }

    fun stop() {
        val scopeToCancel: CoroutineScope?
        val jobToCancel: Job?
        val dotToClose: PersistentDotForwarder?
        val dohToClose: OkHttpClient?
        synchronized(lifecycleLock) {
            running.set(false)
            scopeToCancel = engineScope
            engineScope = null
            jobToCancel = pumpJob
            pumpJob = null
            dotToClose = activeDotForwarder
            activeDotForwarder = null
            dohToClose = activeDohClient
            activeDohClient = null
        }
        runCatching { jobToCancel?.cancel() }
        runCatching { scopeToCancel?.cancel() }
        runCatching { dotToClose?.close() }
        runCatching { dohToClose?.dispatcher?.cancelAll() }
        runCatching { dohToClose?.connectionPool?.evictAll() }
    }

    /**
     * Measures real DNS query round-trip latency (ms) for a custom DNS server.
     * Used by `RealDelayPinger` so custom DNS entries show genuine ping in the Servers list.
     */
    suspend fun probeLatencyMs(server: ServerNode, preferIpv6: Boolean = false): Long? =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(4_500L) {
                val start = SystemClock.elapsedRealtime()
                val res = resolveAndDetectUpstream(
                    server = server,
                    preferIpv6 = preferIpv6,
                    protectSocket = { true },
                    protectDatagram = { true },
                    requireLiveAnswer = true
                )
                if (res.isSuccess) {
                    (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
                } else {
                    null
                }
            }
        }

    private suspend fun resolveAndDetectUpstream(
        server: ServerNode,
        preferIpv6: Boolean,
        protectSocket: (Socket) -> Boolean,
        protectDatagram: (DatagramSocket) -> Boolean,
        requireLiveAnswer: Boolean = false
    ): Result<UpstreamEndpoint> {
        val host = server.address.trim().removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) {
            return Result.failure(IllegalArgumentException("Пустой адрес DNS-сервера"))
        }

        val addresses = when (
            val res = NativeBlockingGuard.runCancellable(timeoutMs = 3_500L) {
                if (CustomDnsParser.isIpv4(host) || CustomDnsParser.isIpv6(host)) {
                    listOf(InetAddress.getByName(host))
                } else {
                    AndroidNetworkResolver.resolveAllAddresses(appContext, host, preferIpv6)
                }
            }
        ) {
            is BlockingCallResult.Success -> res.value
            else -> emptyList()
        }

        if (addresses.isEmpty()) {
            return Result.failure(
                IOException("Не удалось найти IP для DNS-сервера «$host». Проверьте адрес и интернет.")
            )
        }

        val transport = when (server.network.lowercase()) {
            CustomDnsTransport.UDP.wireValue -> CustomDnsTransport.UDP
            CustomDnsTransport.DOT.wireValue -> CustomDnsTransport.DOT
            CustomDnsTransport.DOH.wireValue -> CustomDnsTransport.DOH
            else -> if (CustomDnsParser.isIpv4(host) || CustomDnsParser.isIpv6(host)) {
                CustomDnsTransport.UDP
            } else {
                CustomDnsTransport.AUTO
            }
        }

        val probeQuery = buildProbeQuery()

        return when (transport) {
            CustomDnsTransport.UDP -> {
                val port = server.port.takeIf { it in 1..65535 } ?: 53
                val ep = UpstreamEndpoint.Udp(host, addresses, port)
                if (requireLiveAnswer) {
                    val reply = forwardUdpDns(ep, probeQuery, protectDatagram, protectSocket, timeoutMs = 2_400)
                    if (isValidDnsResponse(reply, 0x42A1)) Result.success(ep)
                    else Result.failure(IOException("DNS $host:$port не ответил"))
                } else {
                    Result.success(ep)
                }
            }

            CustomDnsTransport.DOT -> {
                val port = server.port.takeIf { it in 1..65535 } ?: 853
                val ep = UpstreamEndpoint.Dot(host, addresses, port)
                val reply = probeDotOnce(ep, probeQuery, protectSocket, timeoutMs = 2_800)
                if (isValidDnsResponse(reply, 0x42A1) || !requireLiveAnswer) {
                    Result.success(ep)
                } else {
                    Result.failure(IOException("DoT-сервер $host:$port не ответил"))
                }
            }

            CustomDnsTransport.DOH -> {
                val port = server.port.takeIf { it in 1..65535 } ?: 443
                val path = server.path.ifBlank { "/dns-query" }
                val ep = UpstreamEndpoint.Doh(host, addresses, port, path)
                val reply = probeDohOnce(ep, probeQuery, protectSocket, timeoutMs = 2_800)
                if (isValidDnsResponse(reply, 0x42A1) || !requireLiveAnswer) {
                    Result.success(ep)
                } else {
                    Result.failure(IOException("DoH-сервер ${ep.url} не ответил"))
                }
            }

            CustomDnsTransport.AUTO -> {
                // Race DoT (:853), DoH (/dns-query), and plain UDP (:53) in parallel so domain names
                // like `d.webshiftvpn.ru` work automatically regardless of which DNS protocol they speak!
                val dotCandidate = UpstreamEndpoint.Dot(host, addresses, 853)
                val dohCandidate = UpstreamEndpoint.Doh(host, addresses, 443, "/dns-query")
                val udpCandidate = UpstreamEndpoint.Udp(host, addresses, 53)

                val (dotOk, dohOk, udpOk) = coroutineScope {
                    val dotDeferred = async {
                        val ans = withTimeoutOrNull(2_800L) {
                            probeDotOnce(dotCandidate, probeQuery, protectSocket, timeoutMs = 2_500)
                        }
                        isValidDnsResponse(ans, 0x42A1)
                    }
                    val dohDeferred = async {
                        val ans = withTimeoutOrNull(2_800L) {
                            probeDohOnce(dohCandidate, probeQuery, protectSocket, timeoutMs = 2_500)
                        }
                        isValidDnsResponse(ans, 0x42A1)
                    }
                    val udpDeferred = async {
                        val ans = withTimeoutOrNull(2_400L) {
                            forwardUdpDns(udpCandidate, probeQuery, protectDatagram, protectSocket, timeoutMs = 2_100)
                        }
                        isValidDnsResponse(ans, 0x42A1)
                    }
                    Triple(dotDeferred.await(), dohDeferred.await(), udpDeferred.await())
                }

                when {
                    dotOk -> Result.success(dotCandidate)
                    dohOk -> Result.success(dohCandidate)
                    udpOk -> Result.success(udpCandidate)
                    requireLiveAnswer -> Result.failure(
                        IOException("DNS-сервер «$host» не ответил по DoT, DoH и UDP:53")
                    )
                    else -> {
                        // Graceful fallback if probe packet was briefly dropped on weak cellular:
                        // prefer DoT (standard for Private DNS hostnames like d.webshiftvpn.ru)
                        Timber.w("DNS auto-probe for %s did not receive instant reply; falling back to DoT", host)
                        Result.success(dotCandidate)
                    }
                }
            }
        }
    }

    private suspend fun runTunLoop(
        pfd: ParcelFileDescriptor,
        endpoint: UpstreamEndpoint,
        dotForwarder: PersistentDotForwarder?,
        dohClient: OkHttpClient?,
        protectSocket: (Socket) -> Boolean,
        protectDatagram: (DatagramSocket) -> Boolean,
        querySemaphore: Semaphore
    ) {
        val input = FileInputStream(pfd.fileDescriptor)
        val output = FileOutputStream(pfd.fileDescriptor)
        val readBuffer = ByteArray(4096)

        try {
            while (currentCoroutineContext().isActive && running.get()) {
                val len = try {
                    input.read(readBuffer)
                } catch (e: IOException) {
                    if (running.get()) {
                        Timber.d("DNS TUN read ended: %s", e.message)
                    }
                    break
                }
                if (len <= 0) continue

                val packet = readBuffer.copyOf(len)
                val udpInfo = Ipv4DnsPacketCodec.parseUdpPacket(packet)
                if (udpInfo != null && udpInfo.payload.size >= 12) {
                    txBytes.addAndGet(len.toLong())
                    val scope = engineScope ?: break
                    scope.launch {
                        querySemaphore.withPermit {
                            val responseDns = forwardDnsQuery(
                                query = udpInfo.payload,
                                endpoint = endpoint,
                                dotForwarder = dotForwarder,
                                dohClient = dohClient,
                                protectSocket = protectSocket,
                                protectDatagram = protectDatagram
                            )
                            if (responseDns != null && responseDns.size >= 12 && running.get()) {
                                val replyPacket = Ipv4DnsPacketCodec.buildUdpReplyPacket(
                                    request = udpInfo,
                                    responsePayload = responseDns
                                )
                                synchronized(tunWriteLock) {
                                    if (running.get()) {
                                        runCatching {
                                            output.write(replyPacket)
                                            rxBytes.addAndGet(replyPacket.size.toLong())
                                        }.onFailure { err ->
                                            if (running.get()) {
                                                Timber.d("DNS TUN write skipped: %s", err.message)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // Immediately reject TCP/53 SYN with TCP RST so Android falls back to UDP/53 with 0ms stall
                    val rstPacket = Ipv4DnsPacketCodec.buildTcpRstIfSyn(packet)
                    if (rstPacket != null && running.get()) {
                        synchronized(tunWriteLock) {
                            if (running.get()) {
                                runCatching { output.write(rstPacket) }
                            }
                        }
                    }
                }
            }
        } finally {
            running.set(false)
        }
    }

    private suspend fun forwardDnsQuery(
        query: ByteArray,
        endpoint: UpstreamEndpoint,
        dotForwarder: PersistentDotForwarder?,
        dohClient: OkHttpClient?,
        protectSocket: (Socket) -> Boolean,
        protectDatagram: (DatagramSocket) -> Boolean
    ): ByteArray? = when (endpoint) {
        is UpstreamEndpoint.Udp -> forwardUdpDns(
            endpoint = endpoint,
            query = query,
            protectDatagram = protectDatagram,
            protectSocket = protectSocket,
            timeoutMs = UPSTREAM_TIMEOUT_MS
        )
        is UpstreamEndpoint.Dot -> dotForwarder?.query(query)
        is UpstreamEndpoint.Doh -> dohClient?.let { forwardDohDns(it, endpoint.url, query) }
    }

    private fun forwardUdpDns(
        endpoint: UpstreamEndpoint.Udp,
        query: ByteArray,
        protectDatagram: (DatagramSocket) -> Boolean,
        protectSocket: (Socket) -> Boolean,
        timeoutMs: Int
    ): ByteArray? {
        for (addr in endpoint.addresses.take(2)) {
            val reply = runCatching {
                DatagramSocket().use { socket ->
                    protectDatagram(socket)
                    socket.soTimeout = timeoutMs
                    val sendPacket = DatagramPacket(query, query.size, addr, endpoint.port)
                    socket.send(sendPacket)
                    val recvBuf = ByteArray(4096)
                    val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                    socket.receive(recvPacket)
                    recvBuf.copyOf(recvPacket.length)
                }
            }.getOrNull()
            if (reply != null && reply.size >= 12) {
                val truncated = (reply[2].toInt() and 0x02) != 0
                if (truncated) {
                    val tcpReply = forwardTcpDns(addr, endpoint.port, query, protectSocket, timeoutMs)
                    if (tcpReply != null && tcpReply.size >= 12) return tcpReply
                }
                return reply
            }
        }
        return null
    }

    private fun forwardTcpDns(
        addr: InetAddress,
        port: Int,
        query: ByteArray,
        protectSocket: (Socket) -> Boolean,
        timeoutMs: Int
    ): ByteArray? = runCatching {
        Socket().use { socket ->
            protectSocket(socket)
            socket.soTimeout = timeoutMs
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(addr, port), timeoutMs)
            val dos = DataOutputStream(socket.getOutputStream())
            dos.writeShort(query.size)
            dos.write(query)
            dos.flush()
            val dis = DataInputStream(socket.getInputStream())
            val respLen = dis.readUnsignedShort()
            if (respLen in 12..65535) {
                ByteArray(respLen).also { dis.readFully(it) }
            } else null
        }
    }.getOrNull()

    private fun probeDotOnce(
        endpoint: UpstreamEndpoint.Dot,
        query: ByteArray,
        protectSocket: (Socket) -> Boolean,
        timeoutMs: Int
    ): ByteArray? {
        for (addr in endpoint.addresses.take(2)) {
            val res = runCatching {
                openDotSocket(addr, endpoint.host, endpoint.port, protectSocket, timeoutMs).use { ssl ->
                    val dos = DataOutputStream(ssl.outputStream)
                    dos.writeShort(query.size)
                    dos.write(query)
                    dos.flush()
                    val dis = DataInputStream(ssl.inputStream)
                    val len = dis.readUnsignedShort()
                    if (len in 12..65535) {
                        ByteArray(len).also { dis.readFully(it) }
                    } else null
                }
            }.getOrNull()
            if (res != null) return res
        }
        return null
    }

    private fun probeDohOnce(
        endpoint: UpstreamEndpoint.Doh,
        query: ByteArray,
        protectSocket: (Socket) -> Boolean,
        timeoutMs: Int
    ): ByteArray? {
        val client = buildProtectedDohClient(endpoint.addresses, protectSocket, timeoutMs.toLong())
        return try {
            forwardDohDns(client, endpoint.url, query)
        } finally {
            runCatching { client.connectionPool.evictAll() }
        }
    }

    private fun forwardDohDns(client: OkHttpClient, url: String, query: ByteArray): ByteArray? =
        runCatching {
            val request = Request.Builder()
                .url(url)
                .header("Accept", DNS_MEDIA_TYPE)
                .post(query.toRequestBody(DNS_MEDIA_TYPE.toMediaType()))
                .build()
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()?.takeIf { it.size >= 12 }
            }
        }.getOrNull()

    private fun buildProtectedDohClient(
        pinnedAddresses: List<InetAddress>,
        protectSocket: (Socket) -> Boolean,
        timeoutMs: Long = UPSTREAM_TIMEOUT_MS.toLong()
    ): OkHttpClient {
        val protectedFactory = object : SocketFactory() {
            override fun createSocket(): Socket = Socket().also { protectSocket(it) }

            override fun createSocket(host: String?, port: Int): Socket =
                createSocket().also { it.connect(InetSocketAddress(host, port), timeoutMs.toInt()) }

            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                createSocket().also {
                    if (localHost != null) it.bind(InetSocketAddress(localHost, localPort))
                    it.connect(InetSocketAddress(host, port), timeoutMs.toInt())
                }

            override fun createSocket(host: InetAddress?, port: Int): Socket =
                createSocket().also { it.connect(InetSocketAddress(host, port), timeoutMs.toInt()) }

            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                createSocket().also {
                    if (localAddress != null) it.bind(InetSocketAddress(localAddress, localPort))
                    it.connect(InetSocketAddress(address, port), timeoutMs.toInt())
                }
        }

        val pinnedDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (pinnedAddresses.isNotEmpty()) pinnedAddresses
                else AndroidNetworkResolver.resolveAllAddresses(appContext, hostname, preferIpv6 = false)
        }

        return baseOkHttpClient.newBuilder()
            .connectionPool(ConnectionPool(4, 45, TimeUnit.SECONDS))
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 800L, TimeUnit.MILLISECONDS)
            .proxy(Proxy.NO_PROXY)
            .dns(pinnedDns)
            .socketFactory(protectedFactory)
            .build()
    }

    private fun openDotSocket(
        addr: InetAddress,
        sniHost: String,
        port: Int,
        protectSocket: (Socket) -> Boolean,
        timeoutMs: Int
    ): SSLSocket {
        val raw = Socket()
        protectSocket(raw)
        raw.soTimeout = timeoutMs
        raw.tcpNoDelay = true
        raw.connect(InetSocketAddress(addr, port), timeoutMs)
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = sslFactory.createSocket(raw, sniHost, port, true) as SSLSocket
        ssl.soTimeout = timeoutMs
        runCatching {
            val params = ssl.sslParameters
            if (!CustomDnsParser.isIpv4(sniHost) && !CustomDnsParser.isIpv6(sniHost)) {
                params.serverNames = listOf(SNIHostName(sniHost))
                params.endpointIdentificationAlgorithm = "HTTPS"
            }
            ssl.sslParameters = params
        }
        ssl.startHandshake()
        return ssl
    }

    /**
     * Reuses a single protected TLS connection for DNS-over-TLS queries with transparent reconnect on EOF/timeout.
     */
    private inner class PersistentDotForwarder(
        private val endpoint: UpstreamEndpoint.Dot,
        private val protectSocket: (Socket) -> Boolean
    ) {
        private val mutex = Mutex()
        private var socket: SSLSocket? = null
        private var dos: DataOutputStream? = null
        private var dis: DataInputStream? = null

        suspend fun query(payload: ByteArray): ByteArray? = mutex.withLock {
            for (attempt in 1..2) {
                try {
                    val activeSocket = ensureConnectedLocked()
                    val out = dos ?: DataOutputStream(activeSocket.outputStream).also { dos = it }
                    val inp = dis ?: DataInputStream(activeSocket.inputStream).also { dis = it }
                    out.writeShort(payload.size)
                    out.write(payload)
                    out.flush()
                    val respLen = inp.readUnsignedShort()
                    if (respLen in 12..65535) {
                        val resp = ByteArray(respLen)
                        inp.readFully(resp)
                        return@withLock resp
                    }
                    closeLocked()
                } catch (_: Throwable) {
                    closeLocked()
                }
            }
            null
        }

        private fun ensureConnectedLocked(): SSLSocket {
            val existing = socket
            if (existing != null && !existing.isClosed && existing.isConnected) {
                return existing
            }
            closeLocked()
            var lastErr: Throwable? = null
            for (addr in endpoint.addresses.take(2)) {
                try {
                    val created = openDotSocket(
                        addr = addr,
                        sniHost = endpoint.host,
                        port = endpoint.port,
                        protectSocket = protectSocket,
                        timeoutMs = UPSTREAM_TIMEOUT_MS
                    )
                    socket = created
                    dos = DataOutputStream(created.outputStream)
                    dis = DataInputStream(created.inputStream)
                    return created
                } catch (e: Throwable) {
                    lastErr = e
                }
            }
            throw lastErr ?: IOException("DoT connect failed for ${endpoint.host}:${endpoint.port}")
        }

        fun close() {
            closeLocked()
        }

        private fun closeLocked() {
            runCatching { socket?.close() }
            socket = null
            dos = null
            dis = null
        }
    }
}

/**
 * Pure-Kotlin IPv4 + UDP (and TCP RST) packet codec for the virtual DNS TUN interface.
 * Unit-tested independently of Android framework APIs.
 */
internal object Ipv4DnsPacketCodec {

    data class ParsedUdpPacket(
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val srcPort: Int,
        val dstPort: Int,
        val payload: ByteArray
    )

    fun parseUdpPacket(packet: ByteArray): ParsedUdpPacket? {
        if (packet.size < 28) return null
        val version = (packet[0].toInt() ushr 4) and 0x0F
        if (version != 4) return null
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || packet.size < ihl + 8) return null
        val totalLen = readU16(packet, 2).coerceAtMost(packet.size)
        if (totalLen < ihl + 8) return null
        val protocol = packet[9].toInt() and 0xFF
        if (protocol != 17) return null // UDP only

        val srcPort = readU16(packet, ihl)
        val dstPort = readU16(packet, ihl + 2)
        val udpLen = readU16(packet, ihl + 4)
        if (udpLen < 8 || ihl + udpLen > totalLen) return null

        val srcIp = packet.copyOfRange(12, 16)
        val dstIp = packet.copyOfRange(16, 20)
        val payload = packet.copyOfRange(ihl + 8, ihl + udpLen)
        return ParsedUdpPacket(
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = srcPort,
            dstPort = dstPort,
            payload = payload
        )
    }

    fun buildUdpReplyPacket(
        request: ParsedUdpPacket,
        responsePayload: ByteArray
    ): ByteArray {
        val ipHeaderLen = 20
        val udpLen = 8 + responsePayload.size
        val totalLen = ipHeaderLen + udpLen
        val pkt = ByteArray(totalLen)

        // IPv4 header
        pkt[0] = 0x45.toByte() // Version 4, IHL 5 (20 bytes)
        pkt[1] = 0x00
        writeU16(pkt, 2, totalLen)
        writeU16(pkt, 4, (System.nanoTime() and 0xFFFFL).toInt())
        writeU16(pkt, 6, 0x4000) // Don't Fragment
        pkt[8] = 64.toByte() // TTL
        pkt[9] = 17.toByte() // UDP
        // Header checksum filled below
        System.arraycopy(request.dstIp, 0, pkt, 12, 4) // src = original dst
        System.arraycopy(request.srcIp, 0, pkt, 16, 4) // dst = original src
        writeU16(pkt, 10, computeChecksum(pkt, 0, ipHeaderLen))

        // UDP header
        writeU16(pkt, ipHeaderLen, request.dstPort)     // srcPort = original dstPort (53)
        writeU16(pkt, ipHeaderLen + 2, request.srcPort) // dstPort = original srcPort
        writeU16(pkt, ipHeaderLen + 4, udpLen)
        writeU16(pkt, ipHeaderLen + 6, 0)
        System.arraycopy(responsePayload, 0, pkt, ipHeaderLen + 8, responsePayload.size)

        val udpChecksum = computeTransportChecksum(
            srcIp = request.dstIp,
            dstIp = request.srcIp,
            protocol = 17,
            segment = pkt,
            segmentOffset = ipHeaderLen,
            segmentLength = udpLen
        )
        writeU16(pkt, ipHeaderLen + 6, if (udpChecksum == 0) 0xFFFF else udpChecksum)
        return pkt
    }

    /**
     * If an app sends a TCP SYN to the virtual DNS IP:53, replies with a valid TCP RST+ACK
     * so the resolver falls back to UDP immediately instead of blocking for a TCP SYN timeout.
     */
    fun buildTcpRstIfSyn(packet: ByteArray): ByteArray? {
        if (packet.size < 40) return null
        val version = (packet[0].toInt() ushr 4) and 0x0F
        if (version != 4) return null
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || packet.size < ihl + 20) return null
        if ((packet[9].toInt() and 0xFF) != 6) return null // TCP only
        val flags = packet[ihl + 13].toInt() and 0xFF
        val isSyn = (flags and 0x02) != 0 && (flags and 0x10) == 0
        if (!isSyn) return null

        val srcIp = packet.copyOfRange(12, 16)
        val dstIp = packet.copyOfRange(16, 20)
        val srcPort = readU16(packet, ihl)
        val dstPort = readU16(packet, ihl + 2)
        val seq = readU32(packet, ihl + 4)

        val ipHeaderLen = 20
        val tcpHeaderLen = 20
        val totalLen = ipHeaderLen + tcpHeaderLen
        val pkt = ByteArray(totalLen)

        pkt[0] = 0x45.toByte()
        writeU16(pkt, 2, totalLen)
        writeU16(pkt, 4, (System.nanoTime() and 0xFFFFL).toInt())
        writeU16(pkt, 6, 0x4000)
        pkt[8] = 64.toByte()
        pkt[9] = 6.toByte() // TCP
        System.arraycopy(dstIp, 0, pkt, 12, 4)
        System.arraycopy(srcIp, 0, pkt, 16, 4)
        writeU16(pkt, 10, computeChecksum(pkt, 0, ipHeaderLen))

        writeU16(pkt, ipHeaderLen, dstPort)
        writeU16(pkt, ipHeaderLen + 2, srcPort)
        writeU32(pkt, ipHeaderLen + 4, 0L)
        writeU32(pkt, ipHeaderLen + 8, (seq + 1L) and 0xFFFFFFFFL)
        pkt[ipHeaderLen + 12] = 0x50.toByte() // Data offset = 5 (20 bytes)
        pkt[ipHeaderLen + 13] = 0x14.toByte() // RST + ACK
        writeU16(pkt, ipHeaderLen + 14, 0)
        writeU16(pkt, ipHeaderLen + 16, 0)
        writeU16(pkt, ipHeaderLen + 18, 0)

        val tcpChecksum = computeTransportChecksum(
            srcIp = dstIp,
            dstIp = srcIp,
            protocol = 6,
            segment = pkt,
            segmentOffset = ipHeaderLen,
            segmentLength = tcpHeaderLen
        )
        writeU16(pkt, ipHeaderLen + 16, tcpChecksum)
        return pkt
    }

    internal fun computeChecksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += (((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)).toLong()
            i += 2
        }
        if (i < end) {
            sum += ((data[i].toInt() and 0xFF) shl 8).toLong()
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun computeTransportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        protocol: Int,
        segment: ByteArray,
        segmentOffset: Int,
        segmentLength: Int
    ): Int {
        var sum = 0L
        sum += (((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)).toLong()
        sum += (((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)).toLong()
        sum += (((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)).toLong()
        sum += (((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)).toLong()
        sum += (protocol and 0xFF).toLong()
        sum += (segmentLength and 0xFFFF).toLong()

        var i = segmentOffset
        val end = segmentOffset + segmentLength
        while (i + 1 < end) {
            sum += (((segment[i].toInt() and 0xFF) shl 8) or (segment[i + 1].toInt() and 0xFF)).toLong()
            i += 2
        }
        if (i < end) {
            sum += ((segment[i].toInt() and 0xFF) shl 8).toLong()
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun readU16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun readU32(buf: ByteArray, offset: Int): Long =
        (((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL))

    private fun writeU16(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeU32(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = ((value ushr 24) and 0xFFL).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFFL).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFFL).toByte()
        buf[offset + 3] = (value and 0xFFL).toByte()
    }
}
