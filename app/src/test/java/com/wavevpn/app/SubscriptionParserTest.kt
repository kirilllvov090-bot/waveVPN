package com.wavevpn.app

import com.wavevpn.app.domain.model.VpnProtocol
import com.wavevpn.app.domain.parser.CountryDetector
import com.wavevpn.app.domain.parser.SubscriptionParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class SubscriptionParserTest {

    private val parser = SubscriptionParser()

    @Test
    fun `parses base64 encoded multi-protocol URI subscription`() {
        val vmessJson = """{"v":"2","ps":"🇩🇪 Frankfurt VMess","add":"de1.example.net","port":"443","id":"11111111-2222-3333-4444-555555555555","aid":"0","net":"ws","type":"none","host":"cdn.example.net","path":"/ws","tls":"tls"}"""
        val vmessB64 = Base64.getEncoder().encodeToString(vmessJson.toByteArray(StandardCharsets.UTF_8))
        val ssUser = Base64.getEncoder().encodeToString("chacha20-ietf-poly1305:secretpass".toByteArray(StandardCharsets.UTF_8))

        val rawLines = listOf(
            "vless://aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee@fr-par-01.example.fr:443?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.cloudflare.com&fp=chrome&pbk=PUBKEY123&sid=a1b2&type=tcp#%F0%9F%87%AB%F0%9F%87%B7%20Paris%20Reality",
            "vmess://$vmessB64",
            "trojan://myTrojanPass@nl.example.org:443?security=tls&sni=nl.example.org#Amsterdam%20Trojan",
            "ss://$ssUser@us1.example.com:8388#USA%20Shadowsocks",
            "hysteria2://hy2secret@marseille.example.com:443?sni=marseille.example.com&obfs=salamander&obfs-password=obfspw#France%20Marseille%20HY2",
            "corrupted://not-a-valid-line"
        ).joinToString("\n")

        val encodedSub = Base64.getEncoder().encodeToString(rawLines.toByteArray(StandardCharsets.UTF_8))
        val nodes = parser.parse(encodedSub, subscriptionId = "sub-1")

        assertEquals(5, nodes.size)

        val vless = nodes[0]
        assertEquals(VpnProtocol.VLESS, vless.protocol)
        assertEquals("FR", vless.countryCode)
        assertTrue(vless.isFrance)
        assertEquals("reality", vless.security)
        assertEquals("PUBKEY123", vless.publicKey)
        assertEquals("xtls-rprx-vision", vless.flow)

        val vmess = nodes[1]
        assertEquals(VpnProtocol.VMESS, vmess.protocol)
        assertEquals("DE", vmess.countryCode)

        val trojan = nodes[2]
        assertEquals(VpnProtocol.TROJAN, trojan.protocol)
        assertEquals("NL", trojan.countryCode)

        val ss = nodes[3]
        assertEquals(VpnProtocol.SHADOWSOCKS, ss.protocol)
        assertEquals("chacha20-ietf-poly1305", ss.cipher)
        assertEquals("US", ss.countryCode)

        val hy2 = nodes[4]
        assertEquals(VpnProtocol.HYSTERIA2, hy2.protocol)
        assertTrue(hy2.isFrance)
        assertEquals("salamander", hy2.obfs)
    }

    @Test
    fun `parses Xray JSON outbounds format`() {
        val xrayJson = """
            {
              "outbounds": [
                {
                  "tag": "🇫🇷 Paris Xray Node",
                  "protocol": "vless",
                  "settings": {
                    "vnext": [
                      {
                        "address": "198.51.100.10",
                        "port": 443,
                        "users": [
                          { "id": "uuid-1234", "flow": "xtls-rprx-vision" }
                        ]
                      }
                    ]
                  },
                  "streamSettings": {
                    "network": "tcp",
                    "security": "reality",
                    "realitySettings": {
                      "serverName": "yahoo.com",
                      "publicKey": "REALITY_PBK",
                      "shortId": "01ab"
                    }
                  }
                },
                {
                  "tag": "direct",
                  "protocol": "freedom"
                }
              ]
            }
        """.trimIndent()

        val nodes = parser.parse(xrayJson, "sub-json")
        assertEquals(1, nodes.size)
        assertEquals("FR", nodes[0].countryCode)
        assertEquals("REALITY_PBK", nodes[0].publicKey)
        assertEquals("198.51.100.10", nodes[0].address)
    }

    @Test
    fun `parses Clash YAML proxies block and inline entries`() {
        val clashYaml = """
            port: 7890
            proxies:
              - name: "FR-01 Roubaix"
                type: vless
                server: fr01.example.com
                port: 443
                uuid: 123e4567-e89b-12d3-a456-426614174000
                tls: true
                servername: www.google.com
                flow: xtls-rprx-vision
                reality-opts:
                  public-key: CLASH_PBK
                  short-id: 99ff
              - {name: "Finland Helsinki", type: hysteria2, server: fi.example.com, port: 8443, password: "hy2pw", sni: "fi.example.com"}
            proxy-groups:
              - name: Auto
                type: url-test
        """.trimIndent()

        val nodes = parser.parse(clashYaml, "sub-clash")
        assertEquals(2, nodes.size)
        assertTrue(nodes[0].isFrance)
        assertEquals("reality", nodes[0].security)
        assertEquals("CLASH_PBK", nodes[0].publicKey)
        assertEquals(VpnProtocol.HYSTERIA2, nodes[1].protocol)
        assertEquals("FI", nodes[1].countryCode)
    }

    @Test
    fun `parses Subscription-Userinfo and Profile-Title headers`() {
        val userInfo = parser.parseUserInfoHeader("upload=1073741824; download=2147483648; total=10737418240; expire=1900000000")
        assertEquals(1073741824L, userInfo.uploadBytes)
        assertEquals(2147483648L, userInfo.downloadBytes)
        assertEquals(10737418240L, userInfo.totalBytes)
        assertEquals(1900000000L, userInfo.expireTimestamp)

        val encodedTitle = Base64.getEncoder().encodeToString("Wave Premium".toByteArray(StandardCharsets.UTF_8))
        assertEquals("Wave Premium", parser.parseProfileTitleHeader("base64:$encodedTitle"))
    }

    @Test
    fun `france detector accurately distinguishes FR from non-FR nodes`() {
        assertTrue(CountryDetector.isFranceServer("🇫🇷 Paris 01"))
        assertTrue(CountryDetector.isFranceServer("Франция Быстрый"))
        assertTrue(CountryDetector.isFranceServer("FR-02 Scaleway"))
        assertTrue(CountryDetector.isFranceServer("OVH Node", host = "edge.ovh.fr"))
        assertFalse(CountryDetector.isFranceServer("🇩🇪 Frankfurt 01", host = "de.example.com"))
    }

    @Test(expected = com.wavevpn.app.domain.parser.SubscriptionHtmlException::class)
    fun `throws SubscriptionHtmlException when server returns HTML landing page`() {
        val html = "<!DOCTYPE html><html><head><title>Login</title></head><body>Redirect</body></html>"
        parser.parseWithDiagnostics(html, "sub-html", contentType = "text/html")
    }

    @Test
    fun `parses messy real-world 150 servers with URL-safe unpadded base64, emojis, IPv6, and HY2 port ranges`() {
        val ssUser = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("2022-blake3-aes-128-gcm:myPass123".toByteArray(StandardCharsets.UTF_8))

        val lines = (1..150).map { idx ->
            when (idx % 4) {
                0 -> "vless://11111111-2222-3333-4444-${"%012d".format(idx)}@[2001:db8::1]:443?security=reality&pbk=PK$idx&fp=randomized&sni=google.com#🇫🇷 Франция #$idx [100% Fast | VLESS]"
                1 -> "trojan://pass$idx@de$idx.example.com:443?security=tls&sni=de$idx.example.com#🇩🇪 Germany ($idx) 🚀"
                2 -> "ss://$ssUser@nl$idx.example.net:8388/?plugin=obfs-local%3Bobfs%3Dtls#🇳🇱 NL-$idx [SS]"
                else -> "hy2://hyauth$idx@fi$idx.example.org:443,10000-20000?insecure=1&sni=fi$idx.example.org#🇫🇮 Finland HY2 #$idx"
            }
        }.joinToString("\r\n")

        val urlSafeUnpadded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(lines.toByteArray(StandardCharsets.UTF_8))

        val result = parser.parseWithDiagnostics(urlSafeUnpadded, "sub-150", contentType = "text/plain; charset=utf-8")
        assertEquals(150, result.servers.size)
        assertTrue(result.servers.any { it.isFrance })
        assertTrue(result.servers.any { it.address == "2001:db8::1" && it.publicKey.startsWith("PK") })
        assertTrue(result.servers.any { it.protocol == VpnProtocol.HYSTERIA2 && it.port == 443 && it.allowInsecure })
        assertTrue(result.servers.any { it.protocol == VpnProtocol.SHADOWSOCKS && it.port == 8388 })
    }

    @Test
    fun `parses AmneziaWG awg URI and raw INI configuration`() {
        val awgUri = "awg://PRIVATEKEYBASE64=@fr-awg.example.fr:51820?publickey=PUBKEYBASE64=&address=10.8.1.2/32&jc=4&jmin=40&jmax=70&s1=15&s2=25&h1=1001&h2=1002&h3=1003&h4=1004#🇫🇷 Paris AmneziaWG"
        val wgUri = "wg://WGPRIVKEY=@de-wg.example.de:51820?publickey=WGPUBKEY=#🇩🇪 Berlin WG"

        val nodes = parser.parse("$awgUri\n$wgUri", "sub-awg")
        assertEquals(2, nodes.size)
        assertEquals(VpnProtocol.AMNEZIA_WG, nodes[0].protocol)
        assertTrue(nodes[0].isFrance)
        assertTrue(nodes[0].extraConfig.contains("Jc = 4"))
        assertTrue(nodes[0].extraConfig.contains("H1 = 1001"))

        assertEquals(VpnProtocol.WIREGUARD, nodes[1].protocol)
        assertEquals("DE", nodes[1].countryCode)
        assertTrue(nodes[1].extraConfig.contains("[Peer]"))

        val rawIni = """
            # 🇫🇷 Marseille Amnezia
            [Interface]
            PrivateKey = TESTPRIV=
            Address = 10.8.1.5/32
            DNS = 1.1.1.1
            Jc = 5
            Jmin = 50
            Jmax = 100
            S1 = 12
            S2 = 24
            H1 = 111
            H2 = 222
            H3 = 333
            H4 = 444

            [Peer]
            PublicKey = TESTPUB=
            Endpoint = 198.51.100.77:51820
            AllowedIPs = 0.0.0.0/0, ::/0
        """.trimIndent()
        val iniNodes = parser.parse(rawIni, "sub-ini")
        assertEquals(1, iniNodes.size)
        assertEquals(VpnProtocol.AMNEZIA_WG, iniNodes[0].protocol)
        assertTrue(iniNodes[0].isFrance)
        assertEquals("198.51.100.77", iniNodes[0].address)
    }

    @Test
    fun `parses Sing-box JSON outbounds including VLESS Reality, Hysteria2, and AmneziaWG`() {
        val singBoxJson = """
            {
              "outbounds": [
                {
                  "type": "vless",
                  "tag": "🇫🇷 Paris SingBox",
                  "server": "fr.sb.example.com",
                  "server_port": 443,
                  "uuid": "11111111-2222-3333-4444-555555555555",
                  "flow": "xtls-rprx-vision",
                  "tls": {
                    "enabled": true,
                    "server_name": "www.microsoft.com",
                    "reality": { "enabled": true, "public_key": "SB_PBK", "short_id": "abcd" },
                    "utls": { "enabled": true, "fingerprint": "chrome" }
                  }
                },
                {
                  "type": "hysteria2",
                  "tag": "🇩🇪 Frankfurt HY2",
                  "server": "de.sb.example.com",
                  "server_port": 8443,
                  "password": "secret",
                  "tls": { "enabled": true, "server_name": "de.sb.example.com" }
                },
                {
                  "type": "wireguard",
                  "tag": "🇳🇱 Amsterdam AWG",
                  "server": "nl.sb.example.com",
                  "server_port": 51820,
                  "private_key": "PRIV=",
                  "peer_public_key": "PUB=",
                  "local_address": ["10.7.0.2/32"],
                  "amnezia": { "jc": 4, "jmin": 40, "jmax": 70 }
                }
              ]
            }
        """.trimIndent()

        val nodes = parser.parse(singBoxJson, "sub-sb")
        assertEquals(3, nodes.size)
        assertEquals(VpnProtocol.VLESS, nodes[0].protocol)
        assertEquals("reality", nodes[0].security)
        assertEquals("SB_PBK", nodes[0].publicKey)
        assertEquals(VpnProtocol.HYSTERIA2, nodes[1].protocol)
        assertEquals(VpnProtocol.AMNEZIA_WG, nodes[2].protocol)
        assertTrue(nodes[2].extraConfig.contains("Jc = 4"))
    }

    @Test
    fun `parses composite Xray JSON profile with burstObservatory, loopback, pinnedPeerCertSha256, and remarks`() {
        val compositeJson = """
            {
              "log": { "loglevel": "warning", "access": "/var/log/xray/access.log" },
              "inbounds": [
                { "tag": "socks-custom", "port": 2080, "listen": "127.0.0.1", "protocol": "socks" },
                { "tag": "tun-in", "protocol": "tun" }
              ],
              "routing": {
                "domainStrategy": "IPIfNonMatch",
                "balancers": [
                  {
                    "tag": "WHITE_AUTO",
                    "selector": ["🇳🇱 [D0] Белые", "🇩🇪 [D7] Белые"],
                    "strategy": { "type": "leastPing" }
                  }
                ],
                "rules": [
                  { "type": "field", "ip": ["geoip:private"], "outboundTag": "direct" },
                  { "type": "field", "domain": ["geosite:category-ads-all"], "outboundTag": "block" },
                  { "type": "field", "inboundTag": ["AUDIT_RESCUE_B_WHITE_AUTO_IN"], "balancerTag": "WHITE_AUTO" },
                  { "type": "field", "inboundTag": ["socks-custom"], "balancerTag": "WHITE_AUTO" }
                ]
              },
              "outbounds": [
                {
                  "tag": "🇳🇱 [D0] Белые списки · Нидерланды 1 🔥",
                  "protocol": "vless",
                  "settings": {
                    "vnext": [
                      {
                        "address": "198.51.100.21",
                        "port": 443,
                        "users": [ { "id": "11111111-2222-3333-4444-555555555555", "encryption": "none" } ]
                      }
                    ]
                  },
                  "streamSettings": {
                    "network": "tcp",
                    "security": "tls",
                    "tlsSettings": {
                      "serverName": "cdn.example.net",
                      "pinnedPeerCertSha256": "c0e5e374c107df953a89ffe23189e52be7ebaf1df0fc1f9713e68d7b4eef86e4"
                    }
                  }
                },
                { "tag": "direct", "protocol": "freedom", "settings": { "domainStrategy": "UseIP" } },
                { "tag": "block", "protocol": "blackhole", "settings": { "response": { "type": "http" } } },
                { "tag": "AUDIT_RESCUE_B_WHITE_AUTO", "protocol": "loopback", "settings": { "inboundTag": "AUDIT_RESCUE_B_WHITE_AUTO_IN" } },
                { "tag": "TO_WHITE_REST", "protocol": "loopback", "settings": { "inboundTag": "TO_WHITE_REST_IN" } }
              ],
              "burstObservatory": {
                "pingConfig": {
                  "timeout": "6s",
                  "interval": "90s",
                  "sampling": 3,
                  "destination": "http://cp.cloudflare.com/generate_204",
                  "connectivity": ""
                },
                "subjectSelector": [
                  "🇳🇱 [D0] Белые списки · Нидерланды 1 🔥",
                  "🇩🇪 [D7] Белые"
                ]
              },
              "remarks": "🇪🇺 Белые списки [АВТОВЫБОР ⭐]"
            }
        """.trimIndent()

        val nodes = parser.parse(compositeJson, "sub-whitelist")
        assertEquals(1, nodes.size)

        val node = nodes.first()
        assertEquals("🇪🇺 Белые списки [АВТОВЫБОР ⭐]", node.name)
        assertEquals("EU", node.countryCode)
        assertEquals("\uD83C\uDDEA\uD83C\uDDFA", node.flagEmoji)
        assertTrue(node.isRawXrayJson)
        assertEquals("Xray • Авто-профиль", node.protocolBadge)

        val generated = com.wavevpn.app.vpn.XrayConfigGenerator.generateConfigJson(
            node,
            com.wavevpn.app.domain.model.AppSettings()
        )
        assertTrue(generated.contains("\"burstObservatory\""))
        assertTrue(generated.contains("\"pinnedPeerCertSha256\""))
        assertTrue(generated.contains("\"loopback\""))
        assertTrue(generated.contains("\"AUDIT_RESCUE_B_WHITE_AUTO_IN\""))
        assertTrue(generated.contains("\"WHITE_AUTO\""))
        // Local SOCKS5 on 10808 injected with original socks inbound tag preserved
        assertTrue(generated.contains("\"port\": 10808"))
        assertTrue(generated.contains("\"tag\": \"socks-custom\""))
        // Desktop-only tun inbound, remarks, and unbundled geoip:/geosite: references removed
        assertFalse(generated.contains("\"remarks\""))
        assertFalse(generated.contains("\"protocol\": \"tun\""))
        assertFalse(generated.contains("geoip:private"))
        assertFalse(generated.contains("geosite:category-ads-all"))
        assertTrue(generated.contains("192.168.0.0/16"))
    }

    @Test
    fun `parses JSON array of full Xray profile objects`() {
        val arrayJson = """
            [
              {
                "remarks": "🇪🇺 Белые списки [АВТОВЫБОР ⭐]",
                "burstObservatory": { "subjectSelector": ["node-1"] },
                "outbounds": [
                  {
                    "tag": "node-1",
                    "protocol": "vless",
                    "settings": { "vnext": [ { "address": "198.51.100.31", "port": 443, "users": [ { "id": "uuid-a" } ] } ] }
                  }
                ]
              },
              {
                "remarks": "🇩🇪 Germany Single",
                "outbounds": [
                  {
                    "tag": "proxy",
                    "protocol": "vless",
                    "settings": { "vnext": [ { "address": "198.51.100.32", "port": 443, "users": [ { "id": "uuid-b" } ] } ] }
                  }
                ]
              }
            ]
        """.trimIndent()

        val nodes = parser.parse(arrayJson, "sub-arr")
        assertEquals(2, nodes.size)
        assertEquals("🇪🇺 Белые списки [АВТОВЫБОР ⭐]", nodes[0].name)
        assertTrue(nodes[0].isRawXrayJson)
        assertEquals("🇩🇪 Germany Single", nodes[1].name)
        assertEquals("DE", nodes[1].countryCode)
    }

    @Test
    fun `generates mobile-optimized 4G 5G Xray and hev-tunnel configs with IPv4 default, MTU 1280, KeepAlive, and TLS fragment`() {
        val node = parser.parse(
            "vless://11111111-2222-3333-4444-555555555555@fr1.example.fr:443?security=reality&sni=www.microsoft.com&pbk=PUBKEY&sid=01ab&type=tcp#🇫🇷 Paris",
            "sub-mobile"
        ).first()

        assertEquals(1280, com.wavevpn.app.vpn.XrayConfigGenerator.TUN_MTU)

        val defaultSettings = com.wavevpn.app.domain.model.AppSettings()
        assertFalse(defaultSettings.ipv6Enabled)

        val hevIpv4Yaml = com.wavevpn.app.vpn.XrayConfigGenerator.buildHevTunnelConfig(enableIpv6 = defaultSettings.ipv6Enabled)
        assertTrue(hevIpv4Yaml.contains("mtu: 1280"))
        assertTrue(hevIpv4Yaml.contains("ipv4: 10.8.0.2"))
        assertFalse(hevIpv4Yaml.contains("ipv6:"))
        assertTrue(hevIpv4Yaml.contains("read-write-timeout: 60000"))

        val defaultXrayJson = com.wavevpn.app.vpn.XrayConfigGenerator.generateConfigJson(node, defaultSettings)
        assertTrue(defaultXrayJson.contains("\"localhost\""))
        assertTrue(defaultXrayJson.contains("\"tcpKeepAliveIdle\": 30"))
        assertTrue(defaultXrayJson.contains("\"queryStrategy\": \"UseIPv4\""))
        assertTrue(defaultXrayJson.contains("\"domainStrategy\": \"UseIPv4\""))

        val fragmentXrayJson = com.wavevpn.app.vpn.XrayConfigGenerator.generateConfigJson(
            node,
            defaultSettings.copy(tlsFragmentEnabled = true)
        )
        assertTrue(fragmentXrayJson.contains("\"dialerProxy\": \"fragment\""))
        assertTrue(fragmentXrayJson.contains("\"packets\": \"tlshello\""))
    }

    @Test
    fun `generates dynamic SOCKS5 port without unused 10809 http inbound and matches favorites by normalized name`() {
        val node = parser.parse(
            "vless://11111111-2222-3333-4444-555555555555@fr1.example.fr:443?security=reality&sni=www.microsoft.com&pbk=PUBKEY&sid=01ab&type=tcp#🇫🇷 Paris Fast",
            "sub-dyn"
        ).first()

        val customPortJson = com.wavevpn.app.vpn.XrayConfigGenerator.generateConfigJson(
            server = node,
            settings = com.wavevpn.app.domain.model.AppSettings(),
            socksPort = 10842
        )
        assertTrue(customPortJson.contains("\"port\": 10842"))
        assertFalse(customPortJson.contains("\"port\": 10808"))
        assertFalse(customPortJson.contains("\"port\": 10809"))

        val hevCustom = com.wavevpn.app.vpn.XrayConfigGenerator.buildHevTunnelConfig(socksPort = 10842)
        assertTrue(hevCustom.contains("port: 10842"))

        // Normalized server name matching ignores whitespace differences and letter case
        val normA = com.wavevpn.app.data.repository.SubscriptionRepository.normalizeServerName("  🇫🇷  Франция   #1  ")
        val normB = com.wavevpn.app.data.repository.SubscriptionRepository.normalizeServerName("🇫🇷 франция #1")
        assertEquals(normA, normB)
    }

    @Test
    fun `buildPingConfigJson dials pre-resolved IP directly while preserving SNI, WS Host, and carrier DNS`() {
        val wsNode = parser.parse(
            "vless://11111111-2222-3333-4444-555555555555@fr-edge.example.com:443?security=tls&type=ws&path=/ws#🇫🇷 WS Edge",
            "sub-ping"
        ).first()

        val pingJson = com.wavevpn.app.vpn.XrayConfigGenerator.buildPingConfigJson(
            server = wsNode,
            settings = com.wavevpn.app.domain.model.AppSettings(),
            resolvedServerIp = "203.0.113.45",
            systemDnsServers = listOf("10.0.0.1", "10.0.0.2")
        )

        // Outbound dials pre-resolved IP directly with domainStrategy AsIs (no broken Go DNS needed)
        assertTrue(pingJson.contains("\"address\":\"203.0.113.45\""))
        assertTrue(pingJson.contains("\"domainStrategy\":\"AsIs\""))
        // Original domain preserved for TLS SNI and WebSocket Host header
        assertTrue(pingJson.contains("\"serverName\":\"fr-edge.example.com\""))
        assertTrue(pingJson.contains("\"Host\":\"fr-edge.example.com\""))
        // Carrier system DNS placed BEFORE 1.1.1.1 and localhost
        val sysIdx = pingJson.indexOf("10.0.0.1")
        val cfIdx = pingJson.indexOf("1.1.1.1")
        val localIdx = pingJson.indexOf("localhost")
        assertTrue(sysIdx in 0 until cfIdx)
        assertTrue(cfIdx < localIdx)
    }
}

