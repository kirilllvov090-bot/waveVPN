package com.wavevpn.app

import com.wavevpn.app.vpn.Socks5hPlaceholderDns
import com.wavevpn.app.vpn.Socks5hSocketFactory
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class Socks5hIpCheckTest {

    @Test
    fun `Socks5hSocketFactory sends unresolvable domain name remotely via ATYP DOMAINNAME without local DNS`() {
        val capturedAtyp = AtomicReference<Int>()
        val capturedHost = AtomicReference<String>()
        val capturedPort = AtomicReference<Int>()

        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { serverSocket ->
            val port = serverSocket.localPort
            val serverThread = Thread {
                serverSocket.accept().use { client ->
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()

                    // 1. Read SOCKS5 greeting
                    val ver = input.readUnsignedByte()
                    val nMethods = input.readUnsignedByte()
                    val methods = ByteArray(nMethods)
                    input.readFully(methods)
                    assertEquals(5, ver)
                    output.write(byteArrayOf(0x05, 0x00))
                    output.flush()

                    // 2. Read SOCKS5 CONNECT request
                    val reqVer = input.readUnsignedByte()
                    val reqCmd = input.readUnsignedByte()
                    input.readUnsignedByte() // RSV
                    val atyp = input.readUnsignedByte()
                    assertEquals(5, reqVer)
                    assertEquals(1, reqCmd)
                    capturedAtyp.set(atyp)

                    if (atyp == 0x03) {
                        val len = input.readUnsignedByte()
                        val hostBytes = ByteArray(len)
                        input.readFully(hostBytes)
                        capturedHost.set(String(hostBytes, StandardCharsets.UTF_8))
                    } else if (atyp == 0x01) {
                        val ipBytes = ByteArray(4)
                        input.readFully(ipBytes)
                        capturedHost.set(InetAddress.getByAddress(ipBytes).hostAddress)
                    }
                    capturedPort.set(input.readUnsignedShort())

                    // 3. Reply success (BND.ADDR = 0.0.0.0:0)
                    output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                    output.flush()

                    // 4. Consume HTTP request line & send HTTP JSON response through tunnel
                    val buf = ByteArray(1024)
                    input.read(buf)
                    val jsonBody = """{"ip":"185.42.10.99","country":"FR"}"""
                    val httpResp = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${jsonBody.length}\r\n" +
                        "Connection: close\r\n\r\n" +
                        jsonBody
                    output.write(httpResp.toByteArray(StandardCharsets.UTF_8))
                    output.flush()
                }
            }
            serverThread.start()

            val client = OkHttpClient.Builder()
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .dns(Socks5hPlaceholderDns)
                .socketFactory(Socks5hSocketFactory(socksPort = port))
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()

            // ".invalid" domain NEVER resolves in local DNS — succeeds ONLY because SOCKS5h resolves remotely!
            val req = Request.Builder()
                .url("http://vpn-ip-check-remote-only.invalid/json")
                .header("Connection", "close")
                .build()

            client.newCall(req).execute().use { resp ->
                assertTrue(resp.isSuccessful)
                assertEquals("""{"ip":"185.42.10.99","country":"FR"}""", resp.body?.string())
            }

            serverThread.join(3000)
            assertEquals(0x03, capturedAtyp.get())
            assertEquals("vpn-ip-check-remote-only.invalid", capturedHost.get())
            assertEquals(80, capturedPort.get())
        }
    }

    @Test
    fun `Socks5hSocketFactory sends literal IPv4 address using ATYP IPV4`() {
        val capturedAtyp = AtomicReference<Int>()
        val capturedHost = AtomicReference<String>()

        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { serverSocket ->
            val port = serverSocket.localPort
            val serverThread = Thread {
                serverSocket.accept().use { client ->
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()

                    input.readUnsignedByte()
                    val n = input.readUnsignedByte()
                    input.readFully(ByteArray(n))
                    output.write(byteArrayOf(0x05, 0x00))
                    output.flush()

                    input.readUnsignedByte()
                    input.readUnsignedByte()
                    input.readUnsignedByte()
                    val atyp = input.readUnsignedByte()
                    capturedAtyp.set(atyp)
                    val ipBytes = ByteArray(4)
                    input.readFully(ipBytes)
                    capturedHost.set(InetAddress.getByAddress(ipBytes).hostAddress)
                    input.readUnsignedShort()

                    output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                    output.flush()

                    val buf = ByteArray(1024)
                    input.read(buf)
                    val body = "ip=91.198.174.192\nloc=NL\n"
                    val httpResp = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    output.write(httpResp.toByteArray(StandardCharsets.UTF_8))
                    output.flush()
                }
            }
            serverThread.start()

            val client = OkHttpClient.Builder()
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .dns(Socks5hPlaceholderDns)
                .socketFactory(Socks5hSocketFactory(socksPort = port))
                .build()

            val req = Request.Builder().url("http://1.1.1.1/cdn-cgi/trace").build()
            client.newCall(req).execute().use { resp ->
                assertTrue(resp.isSuccessful)
                assertTrue(resp.body?.string().orEmpty().contains("ip=91.198.174.192"))
            }

            serverThread.join(3000)
            assertEquals(0x01, capturedAtyp.get())
            assertEquals("1.1.1.1", capturedHost.get())
        }
    }
}
