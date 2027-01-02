package com.wavevpn.app

import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.VpnProtocol
import com.wavevpn.app.domain.parser.CustomDnsParser
import com.wavevpn.app.domain.parser.CustomDnsTransport
import com.wavevpn.app.domain.usecase.AutoSelectResult
import com.wavevpn.app.domain.usecase.AutoSelectServerUseCase
import com.wavevpn.app.domain.usecase.ServerPinger
import com.wavevpn.app.vpn.Ipv4DnsPacketCodec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomDnsParserAndCodecTest {

    @Test
    fun parseDomainAddress_setsAutoTransportAndServerNode() {
        val parsed = CustomDnsParser.parse("d.webshiftvpn.ru").getOrThrow()
        assertEquals("d.webshiftvpn.ru", parsed.host)
        assertEquals(CustomDnsTransport.AUTO, parsed.transport)
        assertFalse(parsed.isIpLiteral)

        val node = CustomDnsParser.toServerNode(parsed, customName = "WebShift DNS")
        assertEquals(VpnProtocol.CUSTOM_DNS, node.protocol)
        assertTrue(node.isDnsOnly)
        assertEquals("WebShift DNS", node.name)
        assertEquals(CustomDnsParser.CUSTOM_DNS_SUBSCRIPTION_ID, node.subscriptionId)
        assertEquals("DNS • Авто", node.protocolBadge)
    }

    @Test
    fun parseNumericIpv4AndPortAndIpv6_setsUdpTransport() {
        val cf = CustomDnsParser.parse("1.1.1.1").getOrThrow()
        assertEquals("1.1.1.1", cf.host)
        assertEquals(53, cf.port)
        assertEquals(CustomDnsTransport.UDP, cf.transport)
        assertTrue(cf.isIpLiteral)
        assertEquals("DNS • IP", CustomDnsParser.toServerNode(cf).protocolBadge)

        val customPort = CustomDnsParser.parse("94.140.14.14:5353").getOrThrow()
        assertEquals("94.140.14.14", customPort.host)
        assertEquals(5353, customPort.port)
        assertEquals(CustomDnsTransport.UDP, customPort.transport)

        val ipv6 = CustomDnsParser.parse("2606:4700:4700::1111").getOrThrow()
        assertEquals("2606:4700:4700::1111", ipv6.host)
        assertEquals(53, ipv6.port)
        assertEquals(CustomDnsTransport.UDP, ipv6.transport)
        assertTrue(ipv6.isIpLiteral)
    }

    @Test
    fun parseExplicitDotAndDohEndpoints() {
        val dot = CustomDnsParser.parse("tls://d.webshiftvpn.ru").getOrThrow()
        assertEquals("d.webshiftvpn.ru", dot.host)
        assertEquals(853, dot.port)
        assertEquals(CustomDnsTransport.DOT, dot.transport)
        assertEquals("DNS • DoT", CustomDnsParser.toServerNode(dot).protocolBadge)

        val doh = CustomDnsParser.parse("https://d.webshiftvpn.ru/dns-query").getOrThrow()
        assertEquals("d.webshiftvpn.ru", doh.host)
        assertEquals(443, doh.port)
        assertEquals("/dns-query", doh.dohPath)
        assertEquals(CustomDnsTransport.DOH, doh.transport)
        assertEquals("DNS • DoH", CustomDnsParser.toServerNode(doh).protocolBadge)

        val bareDoh = CustomDnsParser.parse("d.webshiftvpn.ru/dns-query").getOrThrow()
        assertEquals(CustomDnsTransport.DOH, bareDoh.transport)
        assertEquals("https://d.webshiftvpn.ru/dns-query", bareDoh.canonicalUri)
    }

    @Test
    fun parseRejectsInvalidAndLoopbackAddresses() {
        val invalidInputs = listOf(
            "",
            "   ",
            "d.webshiftvpn.ru extra",
            "localhost",
            "127.0.0.1",
            "0.0.0.0",
            "1.2.3",
            "singlelabel",
            "ftp://dns.example.com"
        )
        for (bad in invalidInputs) {
            assertTrue("Expected failure for '$bad'", CustomDnsParser.parse(bad).isFailure)
        }
    }

    @Test
    fun ipv4UdpPacketCodec_roundTripsReplyWithValidChecksums() {
        val dnsQueryPayload = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        val dnsReplyPayload = byteArrayOf(0x12, 0x34, 0x81.toByte(), 0x80.toByte(), 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00)

        val srcIp = byteArrayOf(10, 111, 222.toByte(), 1)
        val dstIp = byteArrayOf(10, 111, 222.toByte(), 2)
        val reqPacket = buildRawIpv4UdpPacket(srcIp, dstIp, srcPort = 54321, dstPort = 53, payload = dnsQueryPayload)

        val parsed = Ipv4DnsPacketCodec.parseUdpPacket(reqPacket)
        assertNotNull(parsed)
        assertArrayEquals(srcIp, parsed!!.srcIp)
        assertArrayEquals(dstIp, parsed.dstIp)
        assertEquals(54321, parsed.srcPort)
        assertEquals(53, parsed.dstPort)
        assertArrayEquals(dnsQueryPayload, parsed.payload)

        val replyPacket = Ipv4DnsPacketCodec.buildUdpReplyPacket(parsed, dnsReplyPayload)
        // Recomputing checksum over the 20-byte IPv4 header including its checksum field must yield 0
        assertEquals(0, Ipv4DnsPacketCodec.computeChecksum(replyPacket, 0, 20))

        val parsedReply = Ipv4DnsPacketCodec.parseUdpPacket(replyPacket)
        assertNotNull(parsedReply)
        assertArrayEquals(dstIp, parsedReply!!.srcIp)
        assertArrayEquals(srcIp, parsedReply.dstIp)
        assertEquals(53, parsedReply.srcPort)
        assertEquals(54321, parsedReply.dstPort)
        assertArrayEquals(dnsReplyPayload, parsedReply.payload)
    }

    @Test
    fun ipv4PacketCodec_buildsTcpRstOnSynAndIgnoresNonSyn() {
        val synPacket = ByteArray(40)
        synPacket[0] = 0x45
        synPacket[3] = 40
        synPacket[9] = 6 // TCP
        synPacket[12] = 10; synPacket[13] = 111; synPacket[14] = 222.toByte(); synPacket[15] = 1
        synPacket[16] = 10; synPacket[17] = 111; synPacket[18] = 222.toByte(); synPacket[19] = 2
        synPacket[20] = 0xC0.toByte(); synPacket[21] = 0x01 // srcPort
        synPacket[22] = 0x00; synPacket[23] = 53 // dstPort 53
        synPacket[32] = 0x50
        synPacket[33] = 0x02 // SYN

        val rst = Ipv4DnsPacketCodec.buildTcpRstIfSyn(synPacket)
        assertNotNull(rst)
        assertEquals(0, Ipv4DnsPacketCodec.computeChecksum(rst!!, 0, 20))
        assertEquals(0x14, rst[33].toInt() and 0xFF) // RST + ACK

        synPacket[33] = 0x10 // ACK only (not SYN)
        assertNull(Ipv4DnsPacketCodec.buildTcpRstIfSyn(synPacket))
    }

    @Test
    fun autoSelectExcludesCustomDnsWhileManualSelectsIt() = runBlocking {
        val dnsNode = CustomDnsParser.toServerNode(
            CustomDnsParser.parse("d.webshiftvpn.ru").getOrThrow(),
            customName = "WebShift DNS",
            id = "dns_1"
        )
        val vpnNode = ServerNode(
            id = "vpn_1",
            subscriptionId = "sub_1",
            name = "France Fast",
            protocol = VpnProtocol.VLESS,
            address = "198.51.100.10",
            port = 443,
            countryCode = "FR",
            flagEmoji = "\uD83C\uDDEB\uD83C\uDDF7",
            rawUri = "vless://uuid@198.51.100.10:443#France",
            uuidOrPassword = "uuid"
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long = 25L
            }
        )

        assertFalse(useCase.isValidServerCandidate(dnsNode))
        assertTrue(useCase.isValidServerCandidate(vpnNode))

        val autoResult = useCase.selectForMode(
            mode = SelectionMode.AUTO_GLOBAL,
            allServers = listOf(dnsNode, vpnNode),
            manualServerId = null
        )
        assertTrue(autoResult is AutoSelectResult.Selected)
        assertEquals("vpn_1", (autoResult as AutoSelectResult.Selected).server.id)

        val manualResult = useCase.selectForMode(
            mode = SelectionMode.MANUAL,
            allServers = listOf(dnsNode, vpnNode),
            manualServerId = "dns_1"
        )
        assertTrue(manualResult is AutoSelectResult.Selected)
        assertEquals("dns_1", (manualResult as AutoSelectResult.Selected).server.id)
    }

    private fun buildRawIpv4UdpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLen = 8 + payload.size
        val totalLen = 20 + udpLen
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45
        pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[8] = 64
        pkt[9] = 17
        System.arraycopy(srcIp, 0, pkt, 12, 4)
        System.arraycopy(dstIp, 0, pkt, 16, 4)
        pkt[20] = ((srcPort ushr 8) and 0xFF).toByte()
        pkt[21] = (srcPort and 0xFF).toByte()
        pkt[22] = ((dstPort ushr 8) and 0xFF).toByte()
        pkt[23] = (dstPort and 0xFF).toByte()
        pkt[24] = ((udpLen ushr 8) and 0xFF).toByte()
        pkt[25] = (udpLen and 0xFF).toByte()
        System.arraycopy(payload, 0, pkt, 28, payload.size)
        return pkt
    }
}
