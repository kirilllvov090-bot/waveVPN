package com.wavevpn.app.domain.parser

import android.util.Log
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.VpnProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.Inflater

data class SubscriptionUserInfo(
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val expireTimestamp: Long = 0L
)

data class SubscriptionParseResult(
    val servers: List<ServerNode>,
    val formatDetected: String,
    val lineCount: Int
)

class SubscriptionHtmlException(
    message: String,
    val finalUrl: String = "",
    val preview: String = ""
) : IllegalArgumentException(message)

/**
 * Multi-format VPN subscription parser supporting:
 * 1. Base64-encoded URI lists (standard, URL-safe, unpadded, or double-encoded)
 * 2. Plaintext URI lists (vless://, vmess://, trojan://, ss://, hysteria2://, hy2://, awg://, wg://, wireguard://, vpn://)
 * 3. Xray-core & Sing-box JSON configs ("outbounds": [...])
 * 4. Clash / Clash Meta / Mihomo YAML configs ("proxies:", including WireGuard / AmneziaWG)
 * 5. Raw WireGuard / AmneziaWG INI configs ([Interface] / [Peer])
 */
class SubscriptionParser {

    companion object {
        private const val TAG = "SUBPARSE"
        private val BASE64_REGEX = Regex("""^[A-Za-z0-9+/=_\-\s]+$""")
        private const val HTML_LINK_HINT =
            "Ссылка вернула HTML-страницу. Это не подписка, а лендинг/редирект. Проверь URL в браузере."
        private val AWG_PARAM_KEYS = setOf(
            "jc", "jmin", "jmax", "s1", "s2", "s3", "s4",
            "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5",
            "j1", "j2", "j3", "itime"
        )
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parse(
        rawContent: String,
        subscriptionId: String,
        contentType: String = ""
    ): List<ServerNode> = parseWithDiagnostics(rawContent, subscriptionId, contentType).servers

    fun parseWithDiagnostics(
        rawContent: String,
        subscriptionId: String,
        contentType: String = ""
    ): SubscriptionParseResult {
        val trimmed = rawContent.trim().removePrefix("\uFEFF")
        if (trimmed.isBlank()) {
            logDebug("Empty subscription payload")
            throw IllegalArgumentException("Сервер вернул пустой ответ (0 байт)")
        }

        if (containsHtml(trimmed)) {
            logDebug("HTML detected in raw payload: ${trimmed.take(200)}")
            throw SubscriptionHtmlException(
                message = HTML_LINK_HINT,
                preview = trimmed.take(300)
            )
        }

        // 1. Direct Raw WireGuard / AmneziaWG INI config
        if (isWireGuardConf(trimmed)) {
            val wgNode = parseWireGuardIni(trimmed, subscriptionId)
            if (wgNode != null) {
                logDebug("format=wg-ini parsed=1 (${wgNode.protocol})")
                return SubscriptionParseResult(listOf(wgNode), "wg-ini", 1)
            }
        }

        // 2. Direct Xray / Sing-box JSON
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val jsonNodes = deduplicate(parseJsonConfig(trimmed, subscriptionId))
            logDebug("format=json parsed=${jsonNodes.size}")
            if (jsonNodes.isNotEmpty()) {
                return SubscriptionParseResult(jsonNodes, "json-config", jsonNodes.size)
            }
        }

        // 3. Direct Clash YAML
        if (isClashYaml(trimmed)) {
            val clashNodes = deduplicate(parseClashYaml(trimmed, subscriptionId))
            logDebug("format=clash-yaml parsed=${clashNodes.size}")
            if (clashNodes.isNotEmpty()) {
                return SubscriptionParseResult(clashNodes, "clash-yaml", clashNodes.size)
            }
        }

        // 4. Base64 decode if Content-Type is text/plain or body looks like base64 (or lacks "://")
        var workingText = trimmed
        var formatLabel = if (trimmed.contains("://")) "uri-plain" else "unknown"

        val shouldTryBase64 = !containsSupportedUriScheme(trimmed) &&
            (contentType.contains("text/plain", ignoreCase = true) || looksLikeBase64(trimmed))

        if (shouldTryBase64 || (!trimmed.contains("://") && looksLikeBase64(trimmed))) {
            val decodedOnce = decodeBase64Lenient(trimmed)
            if (!decodedOnce.isNullOrBlank()) {
                logDebug("decoded=${decodedOnce.take(200)}")
                if (containsHtml(decodedOnce)) {
                    throw SubscriptionHtmlException(
                        message = HTML_LINK_HINT,
                        preview = decodedOnce.take(300)
                    )
                }
                val decodedTrimmed = decodedOnce.trim().removePrefix("\uFEFF")
                workingText = if (!containsSupportedUriScheme(decodedTrimmed) &&
                    !decodedTrimmed.startsWith("{") &&
                    !decodedTrimmed.startsWith("[") &&
                    !isClashYaml(decodedTrimmed) &&
                    !isWireGuardConf(decodedTrimmed) &&
                    looksLikeBase64(decodedTrimmed)
                ) {
                    val decodedTwice = decodeBase64Lenient(decodedTrimmed)
                    if (!decodedTwice.isNullOrBlank()) {
                        logDebug("decoded-x2=${decodedTwice.take(200)}")
                        decodedTwice.trim().removePrefix("\uFEFF")
                    } else decodedTrimmed
                } else {
                    decodedTrimmed
                }
                formatLabel = "base64"
            }
        }

        // Re-check HTML, WG INI, JSON, and Clash YAML after Base64 decoding
        if (containsHtml(workingText)) {
            throw SubscriptionHtmlException(
                message = HTML_LINK_HINT,
                preview = workingText.take(300)
            )
        }
        if (isWireGuardConf(workingText)) {
            val wgNode = parseWireGuardIni(workingText, subscriptionId)
            if (wgNode != null) {
                return SubscriptionParseResult(listOf(wgNode), "$formatLabel+wg-ini", 1)
            }
        }
        if (workingText.startsWith("{") || workingText.startsWith("[")) {
            val jsonNodes = deduplicate(parseJsonConfig(workingText, subscriptionId))
            logDebug("decoded format=json parsed=${jsonNodes.size}")
            if (jsonNodes.isNotEmpty()) {
                return SubscriptionParseResult(jsonNodes, "$formatLabel+json-config", jsonNodes.size)
            }
        }
        if (isClashYaml(workingText)) {
            val clashNodes = deduplicate(parseClashYaml(workingText, subscriptionId))
            logDebug("decoded format=clash-yaml parsed=${clashNodes.size}")
            if (clashNodes.isNotEmpty()) {
                return SubscriptionParseResult(clashNodes, "$formatLabel+clash-yaml", clashNodes.size)
            }
        }

        // 5. Parse URI lines
        val lines = workingText
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .toList()

        val parsedNodes = mutableListOf<ServerNode>()
        for (line in lines) {
            parsedNodes.addAll(parseSingleUriList(line, subscriptionId))
        }

        val uniqueNodes = deduplicate(parsedNodes)
        logDebug("format=$formatLabel lines=${lines.size} parsed=${uniqueNodes.size}")

        if (uniqueNodes.isEmpty()) {
            val preview = workingText.take(160).replace("\n", " ")
            throw IllegalArgumentException(
                "Не удалось распознать серверы в ответе (формат: $formatLabel, строк: ${lines.size}). Начало ответа: $preview"
            )
        }

        return SubscriptionParseResult(
            servers = uniqueNodes,
            formatDetected = formatLabel,
            lineCount = lines.size
        )
    }

    fun parseUserInfoHeader(header: String?): SubscriptionUserInfo {
        if (header.isNullOrBlank()) return SubscriptionUserInfo()
        val map = header.split(";").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx > 0) {
                part.substring(0, idx).trim().lowercase() to part.substring(idx + 1).trim().toLongOrNull()
            } else null
        }.toMap()
        return SubscriptionUserInfo(
            uploadBytes = map["upload"] ?: 0L,
            downloadBytes = map["download"] ?: 0L,
            totalBytes = map["total"] ?: 0L,
            expireTimestamp = map["expire"] ?: 0L
        )
    }

    fun parseProfileTitleHeader(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val trimmed = header.trim()
        return if (trimmed.startsWith("base64:", ignoreCase = true)) {
            decodeBase64Lenient(trimmed.substringAfter(":"))?.trim()?.takeIf { it.isNotBlank() }
        } else {
            decodeUrlComponent(trimmed)
        }
    }

    fun parseSingleUri(uriString: String, subscriptionId: String): ServerNode? =
        parseSingleUriList(uriString, subscriptionId).firstOrNull()

    private fun parseSingleUriList(uriString: String, subscriptionId: String): List<ServerNode> {
        val trimmed = uriString.trim().trim('"', '\'', ',')
        if (trimmed.isBlank()) return emptyList()
        return runCatching {
            when {
                trimmed.startsWith("vless://", ignoreCase = true) -> listOfNotNull(parseVless(trimmed, subscriptionId))
                trimmed.startsWith("vmess://", ignoreCase = true) -> listOfNotNull(parseVmess(trimmed, subscriptionId))
                trimmed.startsWith("trojan://", ignoreCase = true) -> listOfNotNull(parseTrojan(trimmed, subscriptionId))
                trimmed.startsWith("ss://", ignoreCase = true) -> listOfNotNull(parseShadowsocks(trimmed, subscriptionId))
                trimmed.startsWith("hysteria2://", ignoreCase = true) ||
                    trimmed.startsWith("hy2://", ignoreCase = true) -> listOfNotNull(parseHysteria2(trimmed, subscriptionId))
                trimmed.startsWith("awg://", ignoreCase = true) ||
                    trimmed.startsWith("amneziawg://", ignoreCase = true) ->
                    listOfNotNull(parseWireGuardUri(trimmed, subscriptionId, forceAmnezia = true))
                trimmed.startsWith("wg://", ignoreCase = true) ||
                    trimmed.startsWith("wireguard://", ignoreCase = true) ->
                    listOfNotNull(parseWireGuardUri(trimmed, subscriptionId, forceAmnezia = false))
                trimmed.startsWith("vpn://", ignoreCase = true) ->
                    parseAmneziaVpnUri(trimmed, subscriptionId)
                trimmed.startsWith("{") && trimmed.contains("\"outbounds\"") ->
                    parseJsonConfig(trimmed, subscriptionId)
                else -> emptyList()
            }
        }.onFailure { err ->
            logDebug("Failed URI line (${trimmed.take(36)}…): ${err.message}")
        }.getOrDefault(emptyList())
    }

    private fun parseVless(rawUri: String, subscriptionId: String): ServerNode? {
        val parts = parseManualUriComponents(rawUri) ?: return null
        val uuid = decodeUrlComponent(parts.userInfo).takeIf { it.isNotBlank() } ?: return null
        val host = parts.host.takeIf { it.isNotBlank() } ?: return null
        val port = parts.port ?: 443
        val query = parts.queryParams
        val name = decodeUrlComponent(parts.fragment).ifBlank { "$host:$port" }
        val sni = query["sni"] ?: query["peer"] ?: ""
        val country = CountryDetector.detect(name, host, sni)
        val spiderX = query["spx"] ?: ""
        val pinnedCertSha256 = query["pcs"] ?: query["pinnedPeerCertSha256"] ?: ""

        return ServerNode(
            id = stableId(subscriptionId, "vless", host, port, uuid, name, sni, rawUri),
            subscriptionId = subscriptionId,
            name = name,
            protocol = VpnProtocol.VLESS,
            address = host,
            port = port,
            countryCode = country.code,
            flagEmoji = country.flag,
            rawUri = rawUri,
            uuidOrPassword = uuid,
            security = (query["security"] ?: "none").lowercase(),
            network = (query["type"] ?: "tcp").lowercase(),
            sni = sni,
            publicKey = query["pbk"] ?: "",
            shortId = query["sid"] ?: "",
            flow = query["flow"] ?: "",
            fingerprint = query["fp"] ?: "chrome",
            path = query["path"] ?: query["serviceName"] ?: "",
            host = query["host"] ?: "",
            alpn = query["alpn"] ?: "",
            allowInsecure = query["allowInsecure"] == "1" || query["insecure"] == "1",
            extraConfig = encodeExtraMeta(spiderX, pinnedCertSha256)
        )
    }

    private fun parseVmess(rawUri: String, subscriptionId: String): ServerNode? {
        val afterScheme = rawUri.substringAfter("://").trim()

        if (afterScheme.contains("@") && !looksLikeBase64(afterScheme.substringBefore("#"))) {
            val parts = parseManualUriComponents(rawUri) ?: return null
            val uuid = decodeUrlComponent(parts.userInfo).takeIf { it.isNotBlank() } ?: return null
            val host = parts.host.takeIf { it.isNotBlank() } ?: return null
            val port = parts.port ?: 443
            val query = parts.queryParams
            val name = decodeUrlComponent(parts.fragment).ifBlank { "$host:$port" }
            val sni = query["sni"] ?: query["host"] ?: ""
            val country = CountryDetector.detect(name, host, sni)
            return ServerNode(
                id = stableId(subscriptionId, "vmess", host, port, uuid, name, sni, rawUri),
                subscriptionId = subscriptionId,
                name = name,
                protocol = VpnProtocol.VMESS,
                address = host,
                port = port,
                countryCode = country.code,
                flagEmoji = country.flag,
                rawUri = rawUri,
                uuidOrPassword = uuid,
                security = (query["security"] ?: query["tls"] ?: "none").lowercase(),
                network = (query["type"] ?: query["net"] ?: "tcp").lowercase(),
                sni = sni,
                fingerprint = query["fp"] ?: "chrome",
                path = query["path"] ?: "",
                host = query["host"] ?: "",
                alpn = query["alpn"] ?: "",
                cipher = query["encryption"] ?: query["scy"] ?: "auto"
            )
        }

        val payload = afterScheme.substringBefore("#").trim()
        val fragmentName = afterScheme.substringAfter("#", "").takeIf { afterScheme.contains("#") }
        val decoded = decodeBase64Lenient(payload) ?: return null
        val obj = json.parseToJsonElement(decoded).jsonObject

        val host = obj.str("add")?.takeIf { it.isNotBlank() } ?: return null
        val port = obj.int("port")?.takeIf { it in 1..65535 } ?: return null
        val uuid = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val name = (obj.str("ps")?.ifBlank { null } ?: decodeUrlComponent(fragmentName).ifBlank { null })
            ?: "$host:$port"
        val sni = obj.str("sni") ?: obj.str("host") ?: ""
        val tlsRaw = obj.str("tls").orEmpty().lowercase()
        val security = when {
            tlsRaw == "tls" || tlsRaw == "1" || tlsRaw == "true" -> "tls"
            tlsRaw == "reality" -> "reality"
            else -> "none"
        }
        val country = CountryDetector.detect(name, host, sni)

        return ServerNode(
            id = stableId(subscriptionId, "vmess", host, port, uuid, name, sni, rawUri),
            subscriptionId = subscriptionId,
            name = name,
            protocol = VpnProtocol.VMESS,
            address = host,
            port = port,
            countryCode = country.code,
            flagEmoji = country.flag,
            rawUri = rawUri,
            uuidOrPassword = uuid,
            security = security,
            network = (obj.str("net") ?: "tcp").lowercase(),
            sni = sni,
            fingerprint = obj.str("fp") ?: "chrome",
            path = obj.str("path") ?: "",
            host = obj.str("host") ?: "",
            alpn = obj.str("alpn") ?: "",
            cipher = obj.str("scy") ?: "auto"
        )
    }

    private fun parseTrojan(rawUri: String, subscriptionId: String): ServerNode? {
        val parts = parseManualUriComponents(rawUri) ?: return null
        val password = decodeUrlComponent(parts.userInfo).takeIf { it.isNotBlank() } ?: return null
        val host = parts.host.takeIf { it.isNotBlank() } ?: return null
        val port = parts.port ?: 443
        val query = parts.queryParams
        val name = decodeUrlComponent(parts.fragment).ifBlank { "$host:$port" }
        val sni = query["sni"] ?: query["peer"] ?: host
        val country = CountryDetector.detect(name, host, sni)

        return ServerNode(
            id = stableId(subscriptionId, "trojan", host, port, password, name, sni, rawUri),
            subscriptionId = subscriptionId,
            name = name,
            protocol = VpnProtocol.TROJAN,
            address = host,
            port = port,
            countryCode = country.code,
            flagEmoji = country.flag,
            rawUri = rawUri,
            uuidOrPassword = password,
            security = (query["security"] ?: "tls").lowercase(),
            network = (query["type"] ?: "tcp").lowercase(),
            sni = sni,
            publicKey = query["pbk"] ?: "",
            shortId = query["sid"] ?: "",
            fingerprint = query["fp"] ?: "chrome",
            path = query["path"] ?: query["serviceName"] ?: "",
            host = query["host"] ?: "",
            alpn = query["alpn"] ?: "",
            allowInsecure = query["allowInsecure"] == "1" || query["insecure"] == "1",
            extraConfig = encodeExtraMeta(
                spiderX = query["spx"] ?: "",
                pinnedCertSha256 = query["pcs"] ?: query["pinnedPeerCertSha256"] ?: ""
            )
        )
    }

    private fun parseShadowsocks(rawUri: String, subscriptionId: String): ServerNode? {
        val withoutScheme = rawUri.substringAfter("://")
        val fragmentIdx = withoutScheme.indexOf('#')
        val name = if (fragmentIdx >= 0) {
            decodeUrlComponent(withoutScheme.substring(fragmentIdx + 1))
        } else ""
        val mainPart = if (fragmentIdx >= 0) withoutScheme.substring(0, fragmentIdx) else withoutScheme
        val beforeQuery = mainPart.substringBefore('?').trimEnd('/')

        val method: String
        val password: String
        val host: String
        val port: Int

        if (beforeQuery.contains("@")) {
            val userPart = beforeQuery.substringBefore('@')
            val hostPort = beforeQuery.substringAfter('@').trimEnd('/')
            val decodedUser = if (userPart.contains(":")) {
                decodeUrlComponent(userPart)
            } else {
                decodeBase64Lenient(decodeUrlComponent(userPart)) ?: userPart
            }
            method = decodedUser.substringBefore(':')
            password = decodedUser.substringAfter(':', "")
            val hp = splitHostPort(hostPort) ?: return null
            host = hp.first
            port = hp.second
        } else {
            val decoded = decodeBase64Lenient(beforeQuery) ?: return null
            if (!decoded.contains("@")) return null
            val userPart = decoded.substringBefore('@')
            val hostPort = decoded.substringAfter('@').trimEnd('/')
            method = userPart.substringBefore(':')
            password = userPart.substringAfter(':', "")
            val hp = splitHostPort(hostPort) ?: return null
            host = hp.first
            port = hp.second
        }

        if (host.isBlank() || port !in 1..65535) return null
        val displayName = name.ifBlank { "$host:$port" }
        val country = CountryDetector.detect(displayName, host)

        return ServerNode(
            id = stableId(subscriptionId, "ss", host, port, "$method:$password", displayName, rawUri),
            subscriptionId = subscriptionId,
            name = displayName,
            protocol = VpnProtocol.SHADOWSOCKS,
            address = host,
            port = port,
            countryCode = country.code,
            flagEmoji = country.flag,
            rawUri = rawUri,
            uuidOrPassword = password,
            cipher = method,
            security = "none",
            network = "tcp"
        )
    }

    private fun parseHysteria2(rawUri: String, subscriptionId: String): ServerNode? {
        val parts = parseManualUriComponents(rawUri) ?: return null
        val auth = decodeUrlComponent(parts.userInfo).takeIf { it.isNotBlank() } ?: return null
        val host = parts.host.takeIf { it.isNotBlank() } ?: return null
        val port = parts.port ?: 443
        val query = parts.queryParams
        val name = decodeUrlComponent(parts.fragment).ifBlank { "$host:$port" }
        val sni = query["sni"] ?: host
        val country = CountryDetector.detect(name, host, sni)

        return ServerNode(
            id = stableId(subscriptionId, "hysteria2", host, port, auth, name, sni, rawUri),
            subscriptionId = subscriptionId,
            name = name,
            protocol = VpnProtocol.HYSTERIA2,
            address = host,
            port = port,
            countryCode = country.code,
            flagEmoji = country.flag,
            rawUri = rawUri,
            uuidOrPassword = auth,
            security = "tls",
            network = "udp",
            sni = sni,
            obfs = query["obfs"] ?: "",
            obfsPassword = query["obfs-password"] ?: "",
            allowInsecure = query["insecure"] == "1" || query["allowInsecure"] == "1"
        )
    }

    /**
     * Parses `awg://`, `amneziawg://`, `wg://`, and `wireguard://` URIs.
     * Supports both `scheme://privateKey@host:port?publickey=...&jc=...#Name` and `scheme://base64(ini)#Name`.
     */
    private fun parseWireGuardUri(
        rawUri: String,
        subscriptionId: String,
        forceAmnezia: Boolean
    ): ServerNode? {
        val afterScheme = rawUri.substringAfter("://")
        val fragmentName = if (afterScheme.contains('#')) {
            decodeUrlComponent(afterScheme.substringAfter('#'))
        } else ""
        val beforeHash = afterScheme.substringBefore('#').trim()

        // Base64-encoded INI payload variant (e.g., awg://W0ludGVyZmFjZV0...#Name)
        if (!beforeHash.contains("@") && looksLikeBase64(beforeHash)) {
            val decoded = decodeBase64Lenient(beforeHash)
            if (!decoded.isNullOrBlank() && isWireGuardConf(decoded)) {
                return parseWireGuardIni(
                    iniText = decoded,
                    subscriptionId = subscriptionId,
                    nameOverride = fragmentName.ifBlank { null },
                    rawUriOverride = rawUri,
                    forceAmnezia = forceAmnezia
                )
            }
        }

        val parts = parseManualUriComponents(rawUri) ?: return null
        val privateKey = decodeUrlComponent(parts.userInfo).takeIf { it.isNotBlank() } ?: return null
        val host = parts.host.takeIf { it.isNotBlank() } ?: return null
        val port = parts.port ?: 51820
        val q = parts.queryParams.entries.associate { (k, v) -> k.lowercase() to v }

        val publicKey = q["publickey"] ?: q["public_key"] ?: q["peer_public_key"] ?: q["pbk"] ?: ""
        if (publicKey.isBlank()) return null

        val address = q["address"] ?: q["local_address"] ?: q["ip"] ?: "10.0.0.2/32"
        val dns = q["dns"] ?: "1.1.1.1, 8.8.8.8"
        val mtu = q["mtu"] ?: "1280"
        val psk = q["presharedkey"] ?: q["preshared_key"] ?: q["psk"] ?: ""
        val allowedIps = q["allowedips"] ?: q["allowed_ips"] ?: "0.0.0.0/0, ::/0"
        val keepalive = q["persistentkeepalive"] ?: q["keepalive"] ?: "25"

        val awgParams = linkedMapOf<String, String>()
        listOf(
            "jc" to "Jc", "jmin" to "Jmin", "jmax" to "Jmax",
            "s1" to "S1", "s2" to "S2", "s3" to "S3", "s4" to "S4",
            "h1" to "H1", "h2" to "H2", "h3" to "H3", "h4" to "H4",
            "i1" to "I1", "i2" to "I2", "i3" to "I3", "i4" to "I4", "i5" to "I5",
            "j1" to "J1", "j2" to "J2", "j3" to "J3", "itime" to "Itime"
        ).forEach { (lk, canonical) ->
            q[lk]?.takeIf { it.isNotBlank() }?.let { awgParams[canonical] = it }
        }

        val isAmnezia = forceAmnezia || awgParams.isNotEmpty()
        val protocol = if (isAmnezia) VpnProtocol.AMNEZIA_WG else VpnProtocol.WIREGUARD
        val name = fragmentName.ifBlank { "${protocol.displayName} $host:$port" }
        val country = CountryDetector.detect(name, host)

        val ini = buildWireGuardIniConfig(
            privateKey = privateKey,
            address = address,
            dns = dns,
            mtu = mtu,
            publicKey = publicKey,
            presharedKey = psk,
            endpointHost = host,
            endpointPort = port,
            allowedIps = allowedIps,
            persistentKeepalive = keepalive,
            awgParams = awgParams
        )

        return ServerNode(
            id = stableId(subscriptionId, protocol.scheme, host, port, publicKey, name, rawUri),
            subscriptionId = subscriptionId,
            name = name,
            protocol = protocol,
            address = host,
            port = port,
            countryCode = country.code,
            flagEmoji = country.flag,
            rawUri = rawUri,
            uuidOrPassword = privateKey,
            security = if (isAmnezia) "awg" else "noise",
            network = "udp",
            publicKey = publicKey,
            extraConfig = ini
        )
    }

    /**
     * Parses AmneziaVPN `vpn://...` share links (Base64URL + 4-byte length header + zlib JSON).
     * Extracts AmneziaWG, WireGuard, or Xray configs embedded inside `containers`.
     */
    private fun parseAmneziaVpnUri(rawUri: String, subscriptionId: String): List<ServerNode> {
        val afterScheme = rawUri.substringAfter("://").substringBefore('#').trim()
        val fragmentName = if (rawUri.contains('#')) {
            decodeUrlComponent(rawUri.substringAfter('#'))
        } else ""

        val rawBytes = decodeBase64BytesLenient(afterScheme) ?: return emptyList()
        val jsonText = inflateAmneziaPayload(rawBytes)
            ?: String(rawBytes, StandardCharsets.UTF_8).takeIf { it.trimStart().startsWith("{") }
            ?: return emptyList()

        val root = runCatching { json.parseToJsonElement(jsonText) as? JsonObject }.getOrNull()
            ?: return emptyList()
        val description = root.str("description")?.takeIf { it.isNotBlank() }
            ?: fragmentName.takeIf { it.isNotBlank() }
            ?: root.str("hostName")?.takeIf { it.isNotBlank() }
            ?: "AmneziaVPN"

        val results = mutableListOf<ServerNode>()
        val containers = root["containers"] as? JsonArray
        containers?.forEach { elem ->
            val cObj = elem as? JsonObject ?: return@forEach
            val containerName = cObj.str("container").orEmpty().lowercase()

            // AmneziaWG (1.0 / 1.5 / 2.0) / WireGuard container
            val awgObj = (cObj["awg"] as? JsonObject)
                ?: (cObj["awg2"] as? JsonObject)
                ?: (cObj["wireguard"] as? JsonObject)
            val wgLastConfig = awgObj?.str("last_config")
            if (!wgLastConfig.isNullOrBlank()) {
                val iniText = extractIniFromAmneziaLastConfig(wgLastConfig)
                if (!iniText.isNullOrBlank() && isWireGuardConf(iniText)) {
                    parseWireGuardIni(
                        iniText = iniText,
                        subscriptionId = subscriptionId,
                        nameOverride = description,
                        rawUriOverride = rawUri,
                        forceAmnezia = containerName.contains("awg") || cObj["awg"] != null || cObj["awg2"] != null
                    )?.let { results.add(it) }
                }
            }

            // Xray / VLESS container inside vpn://
            val xrayObj = cObj["xray"] as? JsonObject
            val xrayLastConfig = xrayObj?.str("last_config")
            if (!xrayLastConfig.isNullOrBlank()) {
                val xrayNodes = parseJsonConfig(xrayLastConfig, subscriptionId).map { node ->
                    if (node.name.isBlank() || node.name.equals("proxy", ignoreCase = true)) {
                        val c = CountryDetector.detect(description, node.address, node.sni)
                        node.copy(name = description, countryCode = c.code, flagEmoji = c.flag)
                    } else node
                }
                results.addAll(xrayNodes)
            }
        }

        // Fallback if root itself is an Xray/Sing-box JSON
        if (results.isEmpty() && root["outbounds"] != null) {
            results.addAll(parseJsonConfig(jsonText, subscriptionId))
        }

        return results
    }

    private fun extractIniFromAmneziaLastConfig(lastConfig: String): String? {
        val trimmed = lastConfig.trim()
        if (isWireGuardConf(trimmed)) return trimmed
        if (trimmed.startsWith("{")) {
            val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            return obj?.str("config")
        }
        return null
    }

    private fun inflateAmneziaPayload(rawBytes: ByteArray): String? {
        if (rawBytes.size <= 4) return null
        // AmneziaVPN prefixes zlib stream with 4-byte Qt qCompress big-endian length header
        val candidates = listOf(4, 0)
        for (offset in candidates) {
            val inflated = runCatching {
                val inflater = Inflater()
                try {
                    inflater.setInput(rawBytes, offset, rawBytes.size - offset)
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    while (!inflater.finished()) {
                        val count = inflater.inflate(buf)
                        if (count == 0) {
                            if (inflater.needsInput() || inflater.needsDictionary()) break
                        } else {
                            out.write(buf, 0, count)
                        }
                    }
                    val text = out.toString(StandardCharsets.UTF_8.name())
                    text.takeIf { it.trimStart().startsWith("{") }
                } finally {
                    inflater.end()
                }
            }.getOrNull()
            if (inflated != null) return inflated
        }
        return null
    }

    /**
     * Parses a raw WireGuard or AmneziaWG INI configuration (`[Interface]` + `[Peer]`).
     */
    private fun parseWireGuardIni(
        iniText: String,
        subscriptionId: String,
        nameOverride: String? = null,
        rawUriOverride: String? = null,
        forceAmnezia: Boolean = false
    ): ServerNode? {
        var section = ""
        val iface = linkedMapOf<String, String>()
        val peer = linkedMapOf<String, String>()
        var commentName = ""

        for (rawLine in iniText.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (commentName.isEmpty()) {
                    commentName = line.removePrefix("#").trim()
                }
                continue
            }
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length - 1).trim().lowercase()
                continue
            }
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            when (section) {
                "interface" -> iface[key.lowercase()] = value
                "peer" -> peer[key.lowercase()] = value
            }
        }

        val privateKey = iface["privatekey"]?.takeIf { it.isNotBlank() } ?: return null
        val publicKey = peer["publickey"]?.takeIf { it.isNotBlank() } ?: return null
        val endpoint = peer["endpoint"]?.takeIf { it.isNotBlank() } ?: return null
        val (host, port) = splitHostPort(endpoint) ?: return null

        val hasAwgParams = iface.keys.any { it in AWG_PARAM_KEYS }
        val isAmnezia = forceAmnezia || hasAwgParams
        val protocol = if (isAmnezia) VpnProtocol.AMNEZIA_WG else VpnProtocol.WIREGUARD
        val name = nameOverride?.takeIf { it.isNotBlank() }
            ?: commentName.takeIf { it.isNotBlank() }
            ?: "${protocol.displayName} $host:$port"
        val country = CountryDetector.detect(name, host)

        return ServerNode(
            id = stableId(subscriptionId, protocol.scheme, host, port, publicKey, name),
            subscriptionId = subscriptionId,
            name = name,
            protocol = protocol,
            address = host,
            port = port,
            countryCode = country.code,
            flagEmoji = country.flag,
            rawUri = rawUriOverride ?: "${protocol.scheme}://$host:$port#$name",
            uuidOrPassword = privateKey,
            security = if (isAmnezia) "awg" else "noise",
            network = "udp",
            publicKey = publicKey,
            extraConfig = iniText.trim()
        )
    }

    /**
     * Parses BOTH Xray-core JSON (`"protocol"`, `"settings"`, `"streamSettings"`)
     * AND Sing-box JSON (`"type"`, `"server"`, `"server_port"`, `"tls"`, `"transport"`),
     * including full composite Xray profiles with `burstObservatory`, `observatory`,
     * `balancers`, `loopback` outbounds, `pinnedPeerCertSha256`, and `remarks`
     * (either as a single JSON object or inside a JSON array of profiles).
     */
    private fun parseJsonConfig(rawJson: String, subscriptionId: String): List<ServerNode> {
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        return when (root) {
            is JsonObject -> parseJsonConfigObject(root, rawJson, subscriptionId)
            is JsonArray -> {
                val results = mutableListOf<ServerNode>()
                for (element in root) {
                    val obj = element as? JsonObject ?: continue
                    when {
                        obj["outbounds"] is JsonArray -> {
                            results.addAll(parseJsonConfigObject(obj, obj.toString(), subscriptionId))
                        }
                        obj["protocol"] != null -> {
                            parseXrayOutboundObject(obj, subscriptionId)?.let(results::add)
                        }
                        obj["type"] != null -> {
                            parseSingBoxOutboundObject(obj, subscriptionId)?.let(results::add)
                        }
                    }
                }
                results
            }
            else -> emptyList()
        }
    }

    private fun parseJsonConfigObject(
        root: JsonObject,
        rawJson: String,
        subscriptionId: String
    ): List<ServerNode> {
        val outbounds = root["outbounds"] as? JsonArray ?: return emptyList()
        if (isCompositeXrayProfile(root, outbounds)) {
            return listOfNotNull(parseCompositeXrayProfile(root, outbounds, rawJson, subscriptionId))
        }

        val remarks = root.str("remarks")?.takeIf { it.isNotBlank() }
            ?: root.str("name")?.takeIf { it.isNotBlank() }

        val parsed = outbounds.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            if (obj["protocol"] != null) {
                parseXrayOutboundObject(obj, subscriptionId)
            } else if (obj["type"] != null) {
                parseSingBoxOutboundObject(obj, subscriptionId)
            } else {
                null
            }
        }

        // If the JSON object had a top-level "remarks" for a single proxy outbound whose tag is generic ("proxy"),
        // promote "remarks" as the display name and detect country from it.
        if (remarks != null && parsed.size == 1) {
            val single = parsed.first()
            if (single.name.equals("proxy", ignoreCase = true) ||
                single.name.equals("out", ignoreCase = true) ||
                single.name.equals(single.protocol.scheme, ignoreCase = true)
            ) {
                val country = CountryDetector.detect(remarks, single.address, single.sni)
                return listOf(
                    single.copy(
                        name = remarks,
                        countryCode = country.code,
                        flagEmoji = country.flag
                    )
                )
            }
        }
        return parsed
    }

    /**
     * Detects full composite Xray-core profiles that must be preserved verbatim (with Android
     * inbound/routing adaptation) instead of being broken into individual outbound entries.
     */
    private fun isCompositeXrayProfile(root: JsonObject, outbounds: JsonArray): Boolean {
        val outboundObjects = outbounds.mapNotNull { it as? JsonObject }
        val isXrayStyle = outboundObjects.any { it["protocol"] != null }
        if (!isXrayStyle) return false

        if (root["burstObservatory"] != null || root["observatory"] != null) return true
        val routingObj = root["routing"] as? JsonObject
        val balancers = routingObj?.get("balancers") as? JsonArray
        if (balancers != null && balancers.isNotEmpty()) return true

        val proxyProtocols = setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria2", "hysteria")
        var proxyCount = 0
        var hasLoopback = false
        var hasAdvancedStream = false
        var hasPinnedCert = false

        for (obj in outboundObjects) {
            val proto = obj.str("protocol")?.lowercase().orEmpty()
            if (proto == "loopback") hasLoopback = true
            if (proto in proxyProtocols) proxyCount++

            val stream = obj["streamSettings"] as? JsonObject
            val sockopt = stream?.get("sockopt") as? JsonObject
            if (!sockopt?.str("dialerProxy").isNullOrBlank()) hasAdvancedStream = true

            val settings = obj["settings"] as? JsonObject
            if (settings?.get("fragment") != null || settings?.get("noises") != null) {
                hasAdvancedStream = true
            }

            val tls = stream?.get("tlsSettings") as? JsonObject
            if (!tls?.str("pinnedPeerCertSha256").isNullOrBlank()) {
                hasPinnedCert = true
            }
        }

        if (hasLoopback || hasAdvancedStream) return true
        val hasRemarks = !root.str("remarks").isNullOrBlank() || !root.str("name").isNullOrBlank()
        if (hasRemarks && (proxyCount >= 2 || hasPinnedCert)) return true
        return false
    }

    private fun parseCompositeXrayProfile(
        root: JsonObject,
        outbounds: JsonArray,
        rawJson: String,
        subscriptionId: String
    ): ServerNode? {
        val outboundObjects = outbounds.mapNotNull { it as? JsonObject }
        val parsedProxies = outboundObjects.mapNotNull { obj ->
            parseXrayOutboundObject(obj, subscriptionId)
        }
        if (parsedProxies.isEmpty() && outboundObjects.isEmpty()) return null

        val primary = parsedProxies.firstOrNull()
        val displayName = root.str("remarks")?.takeIf { it.isNotBlank() }
            ?: root.str("name")?.takeIf { it.isNotBlank() }
            ?: primary?.name?.takeIf { it.isNotBlank() }
            ?: "Xray Авто-профиль"

        val primaryAddress = primary?.address?.ifBlank { null } ?: "xray-profile.local"
        val primaryPort = primary?.port ?: 443
        val primarySni = primary?.sni.orEmpty()
        val country = CountryDetector.detect(displayName, primaryAddress, primarySni)
        val cleanJson = rawJson.trim()
        val nodeId = stableId(subscriptionId, "xray-composite", displayName, primaryAddress, primaryPort, cleanJson.length, cleanJson.hashCode())

        return ServerNode(
            id = nodeId,
            subscriptionId = subscriptionId,
            name = displayName,
            protocol = primary?.protocol ?: VpnProtocol.VLESS,
            address = primaryAddress,
            port = primaryPort,
            countryCode = country.code,
            flagEmoji = country.flag,
            rawUri = "xray-json://$nodeId#$displayName",
            uuidOrPassword = primary?.uuidOrPassword?.ifBlank { null } ?: "composite-xray",
            security = primary?.security?.ifBlank { null } ?: "tls",
            network = primary?.network?.ifBlank { null } ?: "tcp",
            sni = primarySni,
            publicKey = primary?.publicKey.orEmpty(),
            shortId = primary?.shortId.orEmpty(),
            flow = primary?.flow.orEmpty(),
            fingerprint = primary?.fingerprint?.ifBlank { null } ?: "chrome",
            path = primary?.path.orEmpty(),
            host = primary?.host.orEmpty(),
            alpn = primary?.alpn.orEmpty(),
            cipher = primary?.cipher.orEmpty(),
            allowInsecure = primary?.allowInsecure ?: false,
            extraConfig = cleanJson
        )
    }

    private fun encodeExtraMeta(spiderX: String, pinnedCertSha256: String): String {
        val parts = mutableListOf<String>()
        if (spiderX.isNotBlank()) parts.add("spx=$spiderX")
        if (pinnedCertSha256.isNotBlank()) parts.add("pcs=$pinnedCertSha256")
        return parts.joinToString("\n")
    }

    private fun parseXrayOutboundObject(obj: JsonObject, subscriptionId: String): ServerNode? {
        val protoStr = obj.str("protocol")?.lowercase() ?: return null
        if (protoStr !in setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria2", "hysteria", "wireguard")) {
            return null
        }
        val tag = obj.str("tag")?.takeIf { it.isNotBlank() } ?: protoStr.uppercase()
        val settings = obj["settings"] as? JsonObject
        val stream = obj["streamSettings"] as? JsonObject

        if (protoStr == "wireguard") {
            val peer = settings?.get("peers")?.jsonArray?.firstOrNull() as? JsonObject ?: return null
            val endpoint = peer.str("endpoint") ?: return null
            val (host, port) = splitHostPort(endpoint) ?: return null
            val privateKey = settings.str("secretKey") ?: return null
            val publicKey = peer.str("publicKey") ?: return null
            val address = (settings["address"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.joinToString(", ")?.ifBlank { null } ?: "10.0.0.2/32"
            val mtu = settings.int("mtu")?.toString() ?: "1280"
            val ini = buildWireGuardIniConfig(
                privateKey = privateKey,
                address = address,
                dns = "1.1.1.1, 8.8.8.8",
                mtu = mtu,
                publicKey = publicKey,
                presharedKey = peer.str("preSharedKey") ?: "",
                endpointHost = host,
                endpointPort = port,
                allowedIps = "0.0.0.0/0, ::/0",
                persistentKeepalive = peer.int("keepAlive")?.toString() ?: "25",
                awgParams = emptyMap()
            )
            val country = CountryDetector.detect(tag, host)
            return ServerNode(
                id = stableId(subscriptionId, "wg", host, port, publicKey, tag),
                subscriptionId = subscriptionId,
                name = tag,
                protocol = VpnProtocol.WIREGUARD,
                address = host,
                port = port,
                countryCode = country.code,
                flagEmoji = country.flag,
                rawUri = "wg://$host:$port#$tag",
                uuidOrPassword = privateKey,
                security = "noise",
                network = "udp",
                publicKey = publicKey,
                extraConfig = ini
            )
        }

        val protocol = VpnProtocol.fromString(protoStr)
        var address = ""
        var port = 443
        var credential = ""
        var flow = ""
        var cipher = ""

        when (protocol) {
            VpnProtocol.VLESS, VpnProtocol.VMESS -> {
                val vnext = settings?.get("vnext")?.jsonArray?.firstOrNull() as? JsonObject
                address = vnext?.str("address") ?: ""
                port = vnext?.int("port") ?: 443
                val user = vnext?.get("users")?.jsonArray?.firstOrNull() as? JsonObject
                credential = user?.str("id") ?: ""
                flow = user?.str("flow") ?: ""
                cipher = user?.str("security") ?: ""
            }
            VpnProtocol.TROJAN, VpnProtocol.SHADOWSOCKS, VpnProtocol.HYSTERIA2 -> {
                val server = settings?.get("servers")?.jsonArray?.firstOrNull() as? JsonObject
                address = server?.str("address") ?: settings?.str("address") ?: ""
                port = server?.int("port") ?: settings?.int("port") ?: 443
                val hyStream = stream?.get("hysteriaSettings") as? JsonObject
                credential = server?.str("password") ?: settings?.str("password") ?: hyStream?.str("auth") ?: ""
                cipher = server?.str("method") ?: ""
            }
            VpnProtocol.WIREGUARD, VpnProtocol.AMNEZIA_WG, VpnProtocol.CUSTOM_DNS -> return null
        }

        if (address.isBlank() || port !in 1..65535) return null

        val security = stream?.str("security") ?: if (protocol == VpnProtocol.HYSTERIA2) "tls" else "none"
        val network = stream?.str("network") ?: if (protocol == VpnProtocol.HYSTERIA2) "udp" else "tcp"
        val tls = stream?.get("tlsSettings") as? JsonObject
        val reality = stream?.get("realitySettings") as? JsonObject
        val ws = stream?.get("wsSettings") as? JsonObject
        val grpc = stream?.get("grpcSettings") as? JsonObject
        val xhttp = (stream?.get("xhttpSettings") as? JsonObject) ?: (stream?.get("splithttpSettings") as? JsonObject)

        val sni = reality?.str("serverName") ?: tls?.str("serverName") ?: ""
        val pbk = reality?.str("publicKey") ?: ""
        val sid = reality?.str("shortId") ?: ""
        val spx = reality?.str("spiderX") ?: ""
        val pcs = tls?.str("pinnedPeerCertSha256") ?: ""
        val fp = reality?.str("fingerprint") ?: tls?.str("fingerprint") ?: "chrome"
        val path = ws?.str("path") ?: xhttp?.str("path") ?: grpc?.str("serviceName") ?: ""
        val wsHeaders = ws?.get("headers") as? JsonObject
        val wsHost = wsHeaders?.str("Host") ?: xhttp?.str("host") ?: ""

        val country = CountryDetector.detect(tag, address, sni)
        return ServerNode(
            id = stableId(subscriptionId, protoStr, address, port, credential, tag, sni),
            subscriptionId = subscriptionId,
            name = tag,
            protocol = protocol,
            address = address,
            port = port,
            countryCode = country.code,
            flagEmoji = country.flag,
            rawUri = "$protoStr://$credential@$address:$port#$tag",
            uuidOrPassword = credential,
            security = security,
            network = network,
            sni = sni,
            publicKey = pbk,
            shortId = sid,
            flow = flow,
            fingerprint = fp,
            path = path,
            host = wsHost,
            cipher = cipher,
            extraConfig = encodeExtraMeta(spx, pcs)
        )
    }

    private fun parseSingBoxOutboundObject(obj: JsonObject, subscriptionId: String): ServerNode? {
        val typeStr = obj.str("type")?.lowercase() ?: return null
        if (typeStr !in setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria2", "wireguard", "awg", "amneziawg")) {
            return null
        }
        val tag = obj.str("tag")?.takeIf { it.isNotBlank() } ?: typeStr.uppercase()
        val server = obj.str("server")?.takeIf { it.isNotBlank() } ?: return null
        val port = obj.int("server_port")?.takeIf { it in 1..65535 } ?: return null

        if (typeStr == "wireguard" || typeStr == "awg" || typeStr == "amneziawg") {
            val privateKey = obj.str("private_key") ?: return null
            val publicKey = obj.str("peer_public_key") ?: return null
            val localAddr = (obj["local_address"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.joinToString(", ")?.ifBlank { null } ?: "10.0.0.2/32"
            val mtu = obj.int("mtu")?.toString() ?: "1280"
            val awgObj = obj["amnezia"] as? JsonObject ?: obj
            val awgParams = extractAwgParamsFromJson(awgObj)
            val isAmnezia = typeStr != "wireguard" || awgParams.isNotEmpty()
            val protocol = if (isAmnezia) VpnProtocol.AMNEZIA_WG else VpnProtocol.WIREGUARD
            val ini = buildWireGuardIniConfig(
                privateKey = privateKey,
                address = localAddr,
                dns = "1.1.1.1, 8.8.8.8",
                mtu = mtu,
                publicKey = publicKey,
                presharedKey = obj.str("pre_shared_key") ?: "",
                endpointHost = server,
                endpointPort = port,
                allowedIps = "0.0.0.0/0, ::/0",
                persistentKeepalive = "25",
                awgParams = awgParams
            )
            val country = CountryDetector.detect(tag, server)
            return ServerNode(
                id = stableId(subscriptionId, protocol.scheme, server, port, publicKey, tag),
                subscriptionId = subscriptionId,
                name = tag,
                protocol = protocol,
                address = server,
                port = port,
                countryCode = country.code,
                flagEmoji = country.flag,
                rawUri = "${protocol.scheme}://$server:$port#$tag",
                uuidOrPassword = privateKey,
                security = if (isAmnezia) "awg" else "noise",
                network = "udp",
                publicKey = publicKey,
                extraConfig = ini
            )
        }

        val protocol = VpnProtocol.fromString(typeStr)
        val credential = obj.str("uuid") ?: obj.str("password") ?: ""
        val tls = obj["tls"] as? JsonObject
        val reality = tls?.get("reality") as? JsonObject
        val utls = tls?.get("utls") as? JsonObject
        val transport = obj["transport"] as? JsonObject
        val obfsObj = obj["obfs"] as? JsonObject

        val realityEnabled = (reality?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true ||
            !reality?.str("public_key").isNullOrBlank()
        val tlsEnabled = (tls?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true ||
            protocol == VpnProtocol.TROJAN || protocol == VpnProtocol.HYSTERIA2

        val security = when {
            realityEnabled -> "reality"
            tlsEnabled -> "tls"
            else -> "none"
        }
        val sni = tls?.str("server_name") ?: ""
        val transportHeaders = transport?.get("headers") as? JsonObject
        val country = CountryDetector.detect(tag, server, sni)

        return ServerNode(
            id = stableId(subscriptionId, typeStr, server, port, credential, tag, sni),
            subscriptionId = subscriptionId,
            name = tag,
            protocol = protocol,
            address = server,
            port = port,
            countryCode = country.code,
            flagEmoji = country.flag,
            rawUri = "${protocol.scheme}://$credential@$server:$port#$tag",
            uuidOrPassword = credential,
            security = security,
            network = transport?.str("type") ?: if (protocol == VpnProtocol.HYSTERIA2) "udp" else "tcp",
            sni = sni,
            publicKey = reality?.str("public_key") ?: "",
            shortId = reality?.str("short_id") ?: "",
            flow = obj.str("flow") ?: "",
            fingerprint = utls?.str("fingerprint") ?: "chrome",
            path = transport?.str("path") ?: transport?.str("service_name") ?: "",
            host = transportHeaders?.str("Host") ?: transport?.str("host") ?: "",
            cipher = obj.str("method") ?: obj.str("security") ?: "",
            obfs = obfsObj?.str("type") ?: "",
            obfsPassword = obfsObj?.str("password") ?: "",
            allowInsecure = (tls?.get("insecure") as? JsonPrimitive)?.booleanOrNull == true
        )
    }

    private fun extractAwgParamsFromJson(obj: JsonObject): Map<String, String> {
        val result = linkedMapOf<String, String>()
        listOf(
            "jc" to "Jc", "jmin" to "Jmin", "jmax" to "Jmax",
            "s1" to "S1", "s2" to "S2", "s3" to "S3", "s4" to "S4",
            "h1" to "H1", "h2" to "H2", "h3" to "H3", "h4" to "H4",
            "i1" to "I1", "i2" to "I2", "i3" to "I3", "i4" to "I4", "i5" to "I5"
        ).forEach { (lk, canonical) ->
            val v = obj.str(lk) ?: obj.str(canonical)
            if (!v.isNullOrBlank()) result[canonical] = v
        }
        return result
    }

    private fun parseClashYaml(rawYaml: String, subscriptionId: String): List<ServerNode> {
        val lines = rawYaml.lines()
        val proxiesStart = lines.indexOfFirst { it.trimStart().startsWith("proxies:") }
        if (proxiesStart < 0) return emptyList()

        val proxyEntries = mutableListOf<Map<String, String>>()
        var currentMap: MutableMap<String, String>? = null
        var inNestedBlock = ""

        for (i in (proxiesStart + 1) until lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            if (!line.startsWith(" ") && !line.startsWith("\t") && !trimmed.startsWith("-")) {
                break
            }

            if (trimmed.startsWith("- {") && trimmed.endsWith("}")) {
                currentMap?.let { if (it.isNotEmpty()) proxyEntries.add(it) }
                currentMap = null
                val inlineBody = trimmed.removePrefix("- {").removeSuffix("}")
                val parsed = parseInlineYamlMap(inlineBody)
                if (parsed.isNotEmpty()) proxyEntries.add(parsed)
                continue
            }

            if (trimmed.startsWith("- ")) {
                currentMap?.let { if (it.isNotEmpty()) proxyEntries.add(it) }
                currentMap = mutableMapOf()
                inNestedBlock = ""
                val firstPair = trimmed.removePrefix("- ").trim()
                parseYamlKeyValue(firstPair)?.let { (k, v) -> currentMap[k] = v }
                continue
            }

            val target = currentMap ?: continue
            val indent = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            val kv = parseYamlKeyValue(trimmed) ?: continue
            if (kv.second.isEmpty()) {
                inNestedBlock = kv.first
            } else {
                val key = if (indent >= 6 && inNestedBlock.isNotEmpty()) "${inNestedBlock}.${kv.first}" else kv.first
                target[key] = kv.second
                if (indent <= 4) inNestedBlock = ""
            }
        }
        currentMap?.let { if (it.isNotEmpty()) proxyEntries.add(it) }

        return proxyEntries.mapNotNull { map ->
            val typeStr = map["type"]?.lowercase() ?: return@mapNotNull null
            if (typeStr !in setOf(
                    "vless", "vmess", "trojan", "ss", "shadowsocks",
                    "hysteria2", "hy2", "wireguard", "wg", "awg", "amneziawg"
                )
            ) {
                return@mapNotNull null
            }
            val name = map["name"]?.ifBlank { null } ?: return@mapNotNull null
            val server = map["server"]?.ifBlank { null } ?: return@mapNotNull null
            val port = map["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return@mapNotNull null

            if (typeStr in setOf("wireguard", "wg", "awg", "amneziawg")) {
                val privateKey = map["private-key"]?.ifBlank { null } ?: return@mapNotNull null
                val publicKey = map["public-key"]?.ifBlank { null } ?: return@mapNotNull null
                val ip = map["ip"] ?: "10.0.0.2/32"
                val ipv6 = map["ipv6"]
                val addr = listOfNotNull(ip.takeIf { it.isNotBlank() }, ipv6?.takeIf { it.isNotBlank() }).joinToString(", ")
                val mtu = map["mtu"] ?: "1280"
                val psk = map["pre-shared-key"] ?: map["preshared-key"] ?: ""

                val awgParams = linkedMapOf<String, String>()
                listOf(
                    "jc" to "Jc", "jmin" to "Jmin", "jmax" to "Jmax",
                    "s1" to "S1", "s2" to "S2", "s3" to "S3", "s4" to "S4",
                    "h1" to "H1", "h2" to "H2", "h3" to "H3", "h4" to "H4",
                    "i1" to "I1", "i2" to "I2", "i3" to "I3", "i4" to "I4", "i5" to "I5"
                ).forEach { (lk, canonical) ->
                    val v = map["amnezia-wg-option.$lk"] ?: map["amnezia-wg-option.$canonical"] ?: map[lk]
                    if (!v.isNullOrBlank()) awgParams[canonical] = v
                }

                val isAmnezia = typeStr in setOf("awg", "amneziawg") || awgParams.isNotEmpty()
                val protocol = if (isAmnezia) VpnProtocol.AMNEZIA_WG else VpnProtocol.WIREGUARD
                val ini = buildWireGuardIniConfig(
                    privateKey = privateKey,
                    address = addr,
                    dns = "1.1.1.1, 8.8.8.8",
                    mtu = mtu,
                    publicKey = publicKey,
                    presharedKey = psk,
                    endpointHost = server,
                    endpointPort = port,
                    allowedIps = "0.0.0.0/0, ::/0",
                    persistentKeepalive = "25",
                    awgParams = awgParams
                )
                val country = CountryDetector.detect(name, server)
                return@mapNotNull ServerNode(
                    id = stableId(subscriptionId, protocol.scheme, server, port, publicKey, name),
                    subscriptionId = subscriptionId,
                    name = name,
                    protocol = protocol,
                    address = server,
                    port = port,
                    countryCode = country.code,
                    flagEmoji = country.flag,
                    rawUri = "${protocol.scheme}://$server:$port#$name",
                    uuidOrPassword = privateKey,
                    security = if (isAmnezia) "awg" else "noise",
                    network = "udp",
                    publicKey = publicKey,
                    extraConfig = ini
                )
            }

            val protocol = VpnProtocol.fromString(typeStr)
            val credential = map["uuid"] ?: map["password"] ?: map["auth-str"] ?: ""
            val sni = map["servername"] ?: map["sni"] ?: ""
            val pbk = map["reality-opts.public-key"] ?: map["public-key"] ?: ""
            val sid = map["reality-opts.short-id"] ?: map["short-id"] ?: ""
            val security = when {
                pbk.isNotBlank() -> "reality"
                map["tls"]?.equals("true", ignoreCase = true) == true ||
                    protocol == VpnProtocol.TROJAN ||
                    protocol == VpnProtocol.HYSTERIA2 -> "tls"
                else -> "none"
            }
            val country = CountryDetector.detect(name, server, sni)

            ServerNode(
                id = stableId(subscriptionId, typeStr, server, port, credential, name, sni),
                subscriptionId = subscriptionId,
                name = name,
                protocol = protocol,
                address = server,
                port = port,
                countryCode = country.code,
                flagEmoji = country.flag,
                rawUri = "${protocol.scheme}://$credential@$server:$port#$name",
                uuidOrPassword = credential,
                security = security,
                network = map["network"] ?: if (protocol == VpnProtocol.HYSTERIA2) "udp" else "tcp",
                sni = sni,
                publicKey = pbk,
                shortId = sid,
                flow = map["flow"] ?: "",
                fingerprint = map["client-fingerprint"] ?: "chrome",
                path = map["ws-opts.path"] ?: map["grpc-opts.grpc-service-name"] ?: "",
                host = map["ws-opts.headers.Host"] ?: "",
                cipher = map["cipher"] ?: "",
                obfs = map["obfs"] ?: "",
                obfsPassword = map["obfs-password"] ?: "",
                allowInsecure = map["skip-cert-verify"]?.equals("true", ignoreCase = true) == true
            )
        }
    }

    private fun buildWireGuardIniConfig(
        privateKey: String,
        address: String,
        dns: String,
        mtu: String,
        publicKey: String,
        presharedKey: String,
        endpointHost: String,
        endpointPort: Int,
        allowedIps: String,
        persistentKeepalive: String,
        awgParams: Map<String, String>
    ): String = buildString {
        appendLine("[Interface]")
        appendLine("PrivateKey = $privateKey")
        appendLine("Address = $address")
        if (dns.isNotBlank()) appendLine("DNS = $dns")
        if (mtu.isNotBlank()) appendLine("MTU = $mtu")
        awgParams.forEach { (k, v) ->
            appendLine("$k = $v")
        }
        appendLine()
        appendLine("[Peer]")
        appendLine("PublicKey = $publicKey")
        if (presharedKey.isNotBlank()) appendLine("PresharedKey = $presharedKey")
        val endpoint = if (endpointHost.contains(":") && !endpointHost.startsWith("[")) {
            "[$endpointHost]:$endpointPort"
        } else {
            "$endpointHost:$endpointPort"
        }
        appendLine("Endpoint = $endpoint")
        appendLine("AllowedIPs = $allowedIps")
        if (persistentKeepalive.isNotBlank()) {
            appendLine("PersistentKeepalive = $persistentKeepalive")
        }
    }.trim()

    private fun parseInlineYamlMap(body: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        var inQuotes = false
        var quoteChar = '"'
        for (ch in body) {
            when {
                inQuotes -> {
                    current.append(ch)
                    if (ch == quoteChar) inQuotes = false
                }
                ch == '"' || ch == '\'' -> {
                    inQuotes = true
                    quoteChar = ch
                    current.append(ch)
                }
                ch == '{' || ch == '[' -> {
                    depth++
                    current.append(ch)
                }
                ch == '}' || ch == ']' -> {
                    depth = (depth - 1).coerceAtLeast(0)
                    current.append(ch)
                }
                ch == ',' && depth == 0 -> {
                    parts.add(current.toString())
                    current.clear()
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) parts.add(current.toString())
        for (part in parts) {
            parseYamlKeyValue(part.trim())?.let { (k, v) ->
                if (v.startsWith("{") && v.endsWith("}")) {
                    val nested = parseInlineYamlMap(v.removePrefix("{").removeSuffix("}"))
                    nested.forEach { (nk, nv) -> result["$k.$nk"] = nv }
                } else {
                    result[k] = v
                }
            }
        }
        return result
    }

    private fun parseYamlKeyValue(line: String): Pair<String, String>? {
        val colon = line.indexOf(':')
        if (colon <= 0) return null
        val key = line.substring(0, colon).trim().trim('"', '\'')
        val value = line.substring(colon + 1).trim().trim('"', '\'')
        return key to value
    }

    private fun isClashYaml(text: String): Boolean =
        text.contains("proxies:", ignoreCase = false) &&
            (text.contains("type:") || text.contains("server:"))

    private fun isWireGuardConf(text: String): Boolean =
        text.contains("[Interface]", ignoreCase = true) &&
            text.contains("[Peer]", ignoreCase = true)

    private fun containsHtml(text: String): Boolean =
        text.contains("<html", ignoreCase = true) || text.contains("<!DOCTYPE", ignoreCase = true)

    private fun looksLikeBase64(text: String): Boolean {
        val compact = text.trim()
        return compact.length >= 16 && BASE64_REGEX.matches(compact)
    }

    private fun containsSupportedUriScheme(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("vless://") ||
            lower.contains("vmess://") ||
            lower.contains("trojan://") ||
            lower.contains("ss://") ||
            lower.contains("hysteria2://") ||
            lower.contains("hy2://") ||
            lower.contains("awg://") ||
            lower.contains("amneziawg://") ||
            lower.contains("wg://") ||
            lower.contains("wireguard://") ||
            lower.contains("vpn://")
    }

    private fun decodeBase64BytesLenient(input: String): ByteArray? {
        val cleaned = input.replace(Regex("""\s+"""), "")
            .replace('-', '+')
            .replace('_', '/')
        if (cleaned.length < 8) return null
        val padded = when (cleaned.length % 4) {
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> cleaned
        }
        return runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
    }

    private fun decodeBase64Lenient(input: String): String? =
        decodeBase64BytesLenient(input)?.let { String(it, StandardCharsets.UTF_8) }

    /**
     * Tolerant manual URI parser that handles emojis, unencoded characters, stray `%`, and IPv6
     * in `#fragment` or query parameters without throwing `URISyntaxException`.
     */
    private data class ManualUriParts(
        val userInfo: String,
        val host: String,
        val port: Int?,
        val queryParams: Map<String, String>,
        val fragment: String
    )

    private fun parseManualUriComponents(rawUri: String): ManualUriParts? {
        val schemeIdx = rawUri.indexOf("://")
        if (schemeIdx <= 0) return null
        val rest = rawUri.substring(schemeIdx + 3)

        val hashIdx = rest.indexOf('#')
        val fragment = if (hashIdx >= 0) rest.substring(hashIdx + 1) else ""
        val beforeHash = if (hashIdx >= 0) rest.substring(0, hashIdx) else rest

        val queryIdx = beforeHash.indexOf('?')
        val rawQuery = if (queryIdx >= 0) beforeHash.substring(queryIdx + 1) else ""
        val authorityAndPath = if (queryIdx >= 0) beforeHash.substring(0, queryIdx) else beforeHash

        val slashIdx = authorityAndPath.indexOf('/')
        val authority = if (slashIdx >= 0) authorityAndPath.substring(0, slashIdx) else authorityAndPath

        val atIdx = authority.lastIndexOf('@')
        if (atIdx <= 0) return null
        val userInfo = authority.substring(0, atIdx)
        val hostPort = authority.substring(atIdx + 1).trim()
        val (host, port) = splitHostPortFlexible(hostPort) ?: return null

        return ManualUriParts(
            userInfo = userInfo,
            host = host,
            port = port,
            queryParams = parseQueryParams(rawQuery),
            fragment = fragment
        )
    }

    private fun splitHostPortFlexible(hostPort: String): Pair<String, Int?>? {
        val cleaned = hostPort.trim()
        if (cleaned.isEmpty()) return null
        return if (cleaned.startsWith("[")) {
            val endBracket = cleaned.indexOf(']')
            if (endBracket <= 1) return null
            val host = cleaned.substring(1, endBracket)
            val portPart = cleaned.substring(endBracket + 1).removePrefix(":")
            val port = extractPrimaryPort(portPart)
            host to port
        } else {
            val lastColon = cleaned.lastIndexOf(':')
            if (lastColon <= 0) {
                cleaned to null
            } else {
                val host = cleaned.substring(0, lastColon)
                val portPart = cleaned.substring(lastColon + 1)
                val port = extractPrimaryPort(portPart)
                host to port
            }
        }
    }

    /**
     * Handles standard ports ("443") as well as Hysteria2 port-hopping ("443,1000-2000" -> 443).
     */
    private fun extractPrimaryPort(portSpec: String): Int? {
        if (portSpec.isBlank()) return null
        val first = portSpec.split(',', '-').firstOrNull()?.trim().orEmpty()
        return first.toIntOrNull()?.takeIf { it in 1..65535 }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split('&').mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) {
                decodeUrlComponent(pair.substring(0, eq)) to decodeUrlComponent(pair.substring(eq + 1))
            } else null
        }.toMap()
    }

    private fun decodeUrlComponent(value: String?): String {
        if (value.isNullOrEmpty()) return ""
        return runCatching {
            URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrDefault(value)
    }

    private fun splitHostPort(hostPort: String): Pair<String, Int>? {
        val cleaned = hostPort.trim().trimEnd('/')
        return if (cleaned.startsWith("[")) {
            val endBracket = cleaned.indexOf(']')
            if (endBracket < 0) return null
            val host = cleaned.substring(1, endBracket)
            val port = extractPrimaryPort(cleaned.substringAfter("]:", "")) ?: return null
            host to port
        } else {
            val lastColon = cleaned.lastIndexOf(':')
            if (lastColon <= 0) return null
            val host = cleaned.substring(0, lastColon)
            val port = extractPrimaryPort(cleaned.substring(lastColon + 1)) ?: return null
            host to port
        }
    }

    private fun stableId(vararg parts: Any): String {
        val raw = parts.joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun deduplicate(nodes: List<ServerNode>): List<ServerNode> =
        nodes.distinctBy { it.id }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull ?: (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    private fun logDebug(msg: String) {
        runCatching { Log.d(TAG, msg) }
    }
}
