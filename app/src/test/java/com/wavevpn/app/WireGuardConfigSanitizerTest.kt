package com.wavevpn.app

import com.wavevpn.app.vpn.WireGuardConfigSanitizer
import com.wavevpn.app.vpn.XrayConfigGenerator
import org.amnezia.awg.config.Config
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class WireGuardConfigSanitizerTest {

    @Test
    fun sanitizeStripsDesktopDirectivesPreservesAwgAndInjectsMobileDefaults() {
        val raw = "\uFEFF# My Telegram Config\r\n" +
            "[Interface]\r\n" +
            "PrivateKey = cGVyc29uYWxwcml2YXRla2V5MTIzNDU2Nzg5MDEyMzQ1Ng==\r\n" +
            "Address = 10.8.1.2/32 # client ip\r\n" +
            "DNS = 1.1.1.1, 8.8.8.8\r\n" +
            "MTU = 1500\r\n" +
            "Table = off\r\n" +
            "PreUp = echo hello\r\n" +
            "PostDown = echo bye\r\n" +
            "SaveConfig = true\r\n" +
            "Jc = 4\r\n" +
            "Jmin = 40\r\n" +
            "Jmax = 70\r\n" +
            "S1 = 15\r\n" +
            "S2 = 25\r\n" +
            "H1 = 101\r\n" +
            "H2 = 202\r\n" +
            "H3 = 303\r\n" +
            "H4 = 404\r\n" +
            "\r\n" +
            "[Peer]\r\n" +
            "PublicKey = c2VydmVycHVibGlja2V5MTIzNDU2Nzg5MDEyMzQ1Njc=\r\n" +
            "Endpoint = vpn.example.net:51820\r\n"

        val cleaned = WireGuardConfigSanitizer.sanitize(
            rawIni = raw,
            includeAwgV2Keys = true,
            includeAwgV1Keys = true,
            endpointHostResolver = { host -> if (host == "vpn.example.net") "185.200.10.5" else null }
        )

        assertFalse("Table must be stripped", cleaned.contains("Table", ignoreCase = true))
        assertFalse("PreUp must be stripped", cleaned.contains("PreUp", ignoreCase = true))
        assertFalse("PostDown must be stripped", cleaned.contains("PostDown", ignoreCase = true))
        assertFalse("SaveConfig must be stripped", cleaned.contains("SaveConfig", ignoreCase = true))
        assertFalse("Inline comment must be stripped", cleaned.contains("# client ip"))

        assertTrue("MTU must be clamped to <=1420", cleaned.contains("MTU = 1420"))
        assertTrue("AWG Jc must be preserved", cleaned.contains("Jc = 4"))
        assertTrue("AWG H4 must be preserved", cleaned.contains("H4 = 404"))
        assertTrue("Endpoint domain must be pre-resolved", cleaned.contains("Endpoint = 185.200.10.5:51820"))
        assertTrue("Default AllowedIPs must be added", cleaned.contains("AllowedIPs = 0.0.0.0/0, ::/0"))
        assertTrue("Default PersistentKeepalive=25 must be added", cleaned.contains("PersistentKeepalive = 25"))
    }

    @Test
    fun amneziaWg20ConfigParsesWithRealAwgConfigAndProducesAwgQuickString() {
        val clientKey = org.amnezia.awg.crypto.KeyPair().privateKey.toBase64()
        val serverKey = org.amnezia.awg.crypto.KeyPair().publicKey.toBase64()
        val awg20Ini = """
            [Interface]
            PrivateKey = $clientKey
            Address = 10.8.1.2/32
            DNS = 1.1.1.1, 8.8.8.8
            MTU = 1280
            Jc = 5
            Jmin = 40
            Jmax = 70
            S1 = 30
            S2 = 40
            S3 = 20
            S4 = 16
            H1 = 100000-200000
            H2 = 300000-400000
            H3 = 500000-600000
            H4 = 700000-800000
            I1 = <b 0xc700000001><r 8><c><t>

            [Peer]
            PublicKey = $serverKey
            Endpoint = 185.200.10.5:51820
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25
        """.trimIndent()

        val sanitized = WireGuardConfigSanitizer.sanitize(awg20Ini)
        val parsed = BufferedReader(StringReader(sanitized)).use { Config.parse(it) }
        val awgQuick = parsed.toAwgQuickString(false, false)

        assertTrue("awgTurnOn expects [Interface] header", awgQuick.startsWith("[Interface]\n"))
        assertTrue("awgTurnOn expects [Peer] section", awgQuick.contains("\n[Peer]\n"))
        assertTrue("AWG 2.0 S3 must survive", awgQuick.contains("S3 = 20"))
        assertTrue("AWG 2.0 S4 must survive", awgQuick.contains("S4 = 16"))
        assertTrue("AWG 2.0 H1 range must survive", awgQuick.contains("H1 = 100000-200000"))
        assertTrue("AWG 1.5/2.0 CPS I1 must survive", awgQuick.contains("I1 = <b 0xc700000001><r 8><c><t>"))
    }

    @Test
    fun adaptRawXrayConfigPreservesTunInboundTagAndStripsDesktopApiAndPrivilegedPorts() {
        val rawJson = """
            {
              "remarks": "Imported Desktop Xray",
              "api": { "tag": "api", "services": ["StatsService"] },
              "stats": {},
              "inbounds": [
                { "tag": "tun-in", "protocol": "tun", "settings": {} },
                { "tag": "api", "listen": "127.0.0.1", "port": 10085, "protocol": "dokodemo-door" },
                { "tag": "dns-priv", "listen": "0.0.0.0", "port": 53, "protocol": "dokodemo-door" }
              ],
              "outbounds": [
                {
                  "tag": "proxy",
                  "protocol": "vless",
                  "settings": {
                    "vnext": [{ "address": "1.2.3.4", "port": 443, "users": [{ "id": "00000000-0000-0000-0000-000000000001", "encryption": "none" }] }]
                  }
                }
              ],
              "routing": {
                "rules": [
                  { "type": "field", "inboundTag": ["tun-in"], "outboundTag": "proxy" }
                ]
              }
            }
        """.trimIndent()

        val adapted = XrayConfigGenerator.adaptRawXrayConfig(rawJson, socksPort = 10822)

        assertTrue("Local SOCKS inbound must inherit tun-in tag", adapted.contains("\"tag\": \"tun-in\""))
        assertTrue("Local SOCKS inbound must bind requested socksPort", adapted.contains("\"port\": 10822"))
        assertFalse("Desktop api block must be stripped", adapted.contains("\"StatsService\""))
        assertFalse("Privileged port 53 inbound must be stripped", adapted.contains("\"dns-priv\""))
    }
}
