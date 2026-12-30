package com.wavevpn.app.vpn

import okhttp3.Dns
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.nio.charset.StandardCharsets
import javax.net.SocketFactory

/**
 * Placeholder OkHttp [Dns] paired with [Socks5hSocketFactory].
 *
 * Returns a synthetic RFC 2544 address carrying the original [hostname] without performing
 * ANY local DNS lookup. This prevents DNS leaks and ISP/carrier DNS blocks (e.g., Russian
 * mobile whitelist networks) when WaveVPN itself is excluded from the Android VPN TUN,
 * allowing Xray-core to resolve the domain remotely inside the VPN tunnel via SOCKS5h.
 */
object Socks5hPlaceholderDns : Dns {
    // 198.18.0.1 (RFC 2544 benchmark range — never dialed directly; replaced by SOCKS5h ATYP=DOMAIN)
    private val SYNTHETIC_IPV4 = byteArrayOf(198.toByte(), 18, 0, 1)

    override fun lookup(hostname: String): List<InetAddress> {
        val clean = hostname.trim()
        val ipv4Bytes = parseIpv4BytesOrNull(clean)
        val addr = if (ipv4Bytes != null) {
            InetAddress.getByAddress(clean, ipv4Bytes)
        } else {
            InetAddress.getByAddress(clean, SYNTHETIC_IPV4)
        }
        return listOf(addr)
    }

    internal fun parseIpv4BytesOrNull(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0..3) {
            val num = parts[i].toIntOrNull() ?: return null
            if (num !in 0..255) return null
            bytes[i] = num.toByte()
        }
        return bytes
    }
}

/**
 * Pure RFC 1928 SOCKS5h [SocketFactory] that connects directly to Xray-core's local SOCKS5 inbound
 * (`127.0.0.1:<socksPort>`) and sends the target domain name (`ATYP = 0x03`, or `ATYP = 0x01` for
 * literal IPv4) so Xray resolves DNS and routes the stream inside the VPN tunnel.
 *
 * Avoids both OkHttp's local DNS resolution on `Proxy.Type.SOCKS` and Android's buggy `SocksSocketImpl`.
 */
class Socks5hSocketFactory(
    private val socksHost: String = "127.0.0.1",
    private val socksPort: Int
) : SocketFactory() {

    override fun createSocket(): Socket = Socks5hSocket(socksHost, socksPort)

    override fun createSocket(host: String, port: Int): Socket =
        Socks5hSocket(socksHost, socksPort).apply {
            connect(InetSocketAddress.createUnresolved(host, port))
        }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket(host, port)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        Socks5hSocket(socksHost, socksPort).apply {
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createSocket(address, port)
}

private class Socks5hSocket(
    private val socksHost: String,
    private val socksPort: Int
) : Socket() {

    override fun connect(endpoint: SocketAddress) {
        connect(endpoint, 0)
    }

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val remote = endpoint as? InetSocketAddress
            ?: throw IOException("Unsupported SocketAddress for SOCKS5h: $endpoint")
        val targetPort = remote.port
        val targetHost = remote.hostString?.trim()?.takeIf { it.isNotEmpty() }
            ?: remote.address?.hostAddress
            ?: throw IOException("Missing target host for SOCKS5h")

        val effectiveTimeout = if (timeout > 0) timeout else 8_000
        val proxyAddress = InetSocketAddress(
            InetAddress.getByAddress(socksHost, byteArrayOf(127, 0, 0, 1)),
            socksPort
        )

        try {
            super.connect(proxyAddress, effectiveTimeout)
            runCatching { tcpNoDelay = true }
            val prevSoTimeout = soTimeout
            soTimeout = effectiveTimeout

            val out = getOutputStream()
            val input = getInputStream()

            // 1. Greeting: VER=5, NMETHODS=1, METHOD=0 (NO AUTH)
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()

            val greetingReply = ByteArray(2)
            readFully(input, greetingReply)
            if (greetingReply[0].toInt() != 0x05 || greetingReply[1].toInt() != 0x00) {
                throw IOException(
                    "SOCKS5 auth rejected (ver=${greetingReply[0].toInt() and 0xFF}, method=${greetingReply[1].toInt() and 0xFF})"
                )
            }

            // 2. CONNECT request: VER=5, CMD=1 (CONNECT), RSV=0, ATYP + DST.ADDR + DST.PORT
            val req = ByteArrayOutputStream(64)
            req.write(0x05)
            req.write(0x01)
            req.write(0x00)

            val ipv4 = Socks5hPlaceholderDns.parseIpv4BytesOrNull(targetHost)
            if (ipv4 != null) {
                req.write(0x01) // ATYP = IPv4
                req.write(ipv4)
            } else {
                val hostBytes = targetHost.toByteArray(StandardCharsets.UTF_8)
                if (hostBytes.isEmpty() || hostBytes.size > 255) {
                    throw IOException("Invalid SOCKS5h domain length: ${hostBytes.size}")
                }
                req.write(0x03) // ATYP = DOMAINNAME (remote DNS via Xray)
                req.write(hostBytes.size)
                req.write(hostBytes)
            }
            req.write((targetPort ushr 8) and 0xFF)
            req.write(targetPort and 0xFF)
            out.write(req.toByteArray())
            out.flush()

            // 3. Reply header: VER, REP, RSV, ATYP
            val replyHeader = ByteArray(4)
            readFully(input, replyHeader)
            if (replyHeader[0].toInt() != 0x05) {
                throw IOException("Invalid SOCKS5 reply version: ${replyHeader[0].toInt() and 0xFF}")
            }
            val rep = replyHeader[1].toInt() and 0xFF
            if (rep != 0x00) {
                throw IOException("SOCKS5 connect failed (code=$rep) for $targetHost:$targetPort")
            }

            // 4. Drain BND.ADDR + BND.PORT
            when (val atyp = replyHeader[3].toInt() and 0xFF) {
                0x01 -> readFully(input, ByteArray(4 + 2))
                0x03 -> {
                    val lenByte = input.read()
                    if (lenByte < 0) throw EOFException("Unexpected EOF reading SOCKS5 bound domain length")
                    readFully(input, ByteArray(lenByte + 2))
                }
                0x04 -> readFully(input, ByteArray(16 + 2))
                else -> throw IOException("Unsupported SOCKS5 reply ATYP=$atyp")
            }

            soTimeout = prevSoTimeout
        } catch (e: IOException) {
            runCatching { super.close() }
            throw e
        } catch (t: Throwable) {
            runCatching { super.close() }
            throw IOException("SOCKS5h handshake failed for $targetHost:$targetPort: ${t.message}", t)
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) {
                throw EOFException("Unexpected EOF during SOCKS5h handshake ($offset/${buffer.size})")
            }
            offset += read
        }
    }
}
