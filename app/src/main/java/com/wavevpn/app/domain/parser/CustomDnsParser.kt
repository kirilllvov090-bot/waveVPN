package com.wavevpn.app.domain.parser

import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.VpnProtocol
import java.net.URI
import java.util.Locale
import java.util.UUID

enum class CustomDnsTransport(val wireValue: String, val hintLabel: String) {
    AUTO("auto", "Домен (авто: DoT / DoH / UDP)"),
    UDP("udp", "DNS по IP (UDP/53)"),
    DOT("dot", "DNS-over-TLS (DoT :853)"),
    DOH("doh", "DNS-over-HTTPS (DoH)")
}

data class ParsedCustomDns(
    val host: String,
    val port: Int,
    val transport: CustomDnsTransport,
    val dohPath: String = "/dns-query",
    val canonicalUri: String,
    val isIpLiteral: Boolean
) {
    val displayAddress: String
        get() = when (transport) {
            CustomDnsTransport.DOH -> "https://$host${if (port != 443) ":$port" else ""}$dohPath"
            CustomDnsTransport.DOT -> if (port == 853) host else "$host:$port"
            CustomDnsTransport.UDP -> if (port == 53) host else "$host:$port"
            CustomDnsTransport.AUTO -> host
        }
}

/**
 * Parses and validates user-entered custom DNS server addresses:
 * - Domain names (e.g. `d.webshiftvpn.ru`, `dns.adguard-dns.com`)
 * - Numeric IPv4 & IPv6 addresses (e.g. `1.1.1.1`, `94.140.14.14`, `176.99.11.77:5353`, `2606:4700:4700::1111`)
 * - Explicit DoT (`tls://d.webshiftvpn.ru`) and DoH (`https://d.webshiftvpn.ru/dns-query`) endpoints
 */
object CustomDnsParser {

    const val CUSTOM_DNS_SUBSCRIPTION_ID = "local_custom_dns_servers"

    private val DOMAIN_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")

    fun parse(rawInput: String): Result<ParsedCustomDns> {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Введите адрес DNS-сервера (домен или IP)"))
        }
        if (trimmed.any { it.isWhitespace() }) {
            return Result.failure(IllegalArgumentException("Адрес DNS не должен содержать пробелы"))
        }

        val lower = trimmed.lowercase(Locale.ROOT)

        // 1. Explicit DoH URL: https://host[:port][/path]
        if (lower.startsWith("https://")) {
            val uri = runCatching { URI(trimmed) }.getOrNull()
                ?: return Result.failure(IllegalArgumentException("Некорректный адрес DoH (https://...)"))
            val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.ROOT).orEmpty()
            if (!isValidHost(host)) {
                return Result.failure(IllegalArgumentException("Укажите корректный домен или IP для DoH"))
            }
            val port = if (uri.port > 0) uri.port else 443
            if (port !in 1..65535) {
                return Result.failure(IllegalArgumentException("Некорректный порт: $port"))
            }
            val path = uri.rawPath?.takeIf { it.isNotBlank() && it != "/" } ?: "/dns-query"
            val querySuffix = uri.rawQuery?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
            val fullPath = "$path$querySuffix"
            val isIp = isIpv4(host) || isIpv6(host)
            val canonicalHost = if (isIpv6(host)) "[$host]" else host
            val portSuffix = if (port != 443) ":$port" else ""
            return Result.success(
                ParsedCustomDns(
                    host = host,
                    port = port,
                    transport = CustomDnsTransport.DOH,
                    dohPath = fullPath,
                    canonicalUri = "https://$canonicalHost$portSuffix$fullPath",
                    isIpLiteral = isIp
                )
            )
        }

        // 2. Explicit DoT URL: tls://host[:port]
        if (lower.startsWith("tls://") || lower.startsWith("dot://")) {
            val stripped = trimmed.substringAfter("://").substringBefore('/')
            val (host, explicitPort) = splitHostAndPort(stripped)
                ?: return Result.failure(IllegalArgumentException("Некорректный адрес DoT (tls://...)"))
            if (!isValidHost(host)) {
                return Result.failure(IllegalArgumentException("Укажите корректный домен или IP для DoT"))
            }
            val port = explicitPort ?: 853
            if (port !in 1..65535) {
                return Result.failure(IllegalArgumentException("Некорректный порт: $port"))
            }
            val isIp = isIpv4(host) || isIpv6(host)
            val canonicalHost = if (isIpv6(host)) "[$host]" else host
            return Result.success(
                ParsedCustomDns(
                    host = host,
                    port = port,
                    transport = CustomDnsTransport.DOT,
                    canonicalUri = "tls://$canonicalHost:$port",
                    isIpLiteral = isIp
                )
            )
        }

        // 3. Explicit UDP/plain DNS URL: udp://host[:port] or dns://host[:port]
        if (lower.startsWith("udp://") || lower.startsWith("dns://")) {
            val stripped = trimmed.substringAfter("://").substringBefore('/')
            val (host, explicitPort) = splitHostAndPort(stripped)
                ?: return Result.failure(IllegalArgumentException("Некорректный адрес DNS"))
            if (!isValidHost(host)) {
                return Result.failure(IllegalArgumentException("Укажите корректный домен или IP"))
            }
            val port = explicitPort ?: 53
            if (port !in 1..65535) {
                return Result.failure(IllegalArgumentException("Некорректный порт: $port"))
            }
            val isIp = isIpv4(host) || isIpv6(host)
            val canonicalHost = if (isIpv6(host)) "[$host]" else host
            return Result.success(
                ParsedCustomDns(
                    host = host,
                    port = port,
                    transport = CustomDnsTransport.UDP,
                    canonicalUri = "dns://$canonicalHost:$port",
                    isIpLiteral = isIp
                )
            )
        }

        if (lower.contains("://")) {
            return Result.failure(IllegalArgumentException("Поддерживаются домен, IP, tls:// или https://"))
        }

        // 4. Bare domain/path like `d.webshiftvpn.ru/dns-query` -> DoH
        if (trimmed.contains('/')) {
            return parse("https://$trimmed")
        }

        // 5. Bare IPv4, IPv6, or domain (with optional :port)
        val (host, explicitPort) = splitHostAndPort(trimmed)
            ?: return Result.failure(IllegalArgumentException("Некорректный формат адреса DNS"))

        if (!isValidHost(host)) {
            return Result.failure(IllegalArgumentException("Введите корректный домен (например, d.webshiftvpn.ru) или IP (например, 1.1.1.1)"))
        }

        val isIp = isIpv4(host) || isIpv6(host)
        val transport = when {
            isIp -> CustomDnsTransport.UDP
            explicitPort == 853 -> CustomDnsTransport.DOT
            explicitPort == 443 -> CustomDnsTransport.DOH
            explicitPort != null -> CustomDnsTransport.UDP
            else -> CustomDnsTransport.AUTO
        }
        val port = explicitPort ?: when (transport) {
            CustomDnsTransport.UDP -> 53
            CustomDnsTransport.DOT -> 853
            CustomDnsTransport.DOH -> 443
            CustomDnsTransport.AUTO -> 853
        }
        if (port !in 1..65535) {
            return Result.failure(IllegalArgumentException("Некорректный порт: $port"))
        }

        val canonicalHost = if (isIpv6(host)) "[$host]" else host
        val canonicalUri = when (transport) {
            CustomDnsTransport.UDP -> "dns://$canonicalHost:$port"
            CustomDnsTransport.DOT -> "tls://$canonicalHost:$port"
            CustomDnsTransport.DOH -> "https://$canonicalHost/dns-query"
            CustomDnsTransport.AUTO -> "dns://$canonicalHost"
        }

        return Result.success(
            ParsedCustomDns(
                host = host,
                port = port,
                transport = transport,
                dohPath = "/dns-query",
                canonicalUri = canonicalUri,
                isIpLiteral = isIp
            )
        )
    }

    fun toServerNode(
        parsed: ParsedCustomDns,
        customName: String = "",
        id: String = "dns_${UUID.randomUUID()}"
    ): ServerNode {
        val cleanName = customName.trim().ifBlank { "DNS • ${parsed.host}" }
        return ServerNode(
            id = id,
            subscriptionId = CUSTOM_DNS_SUBSCRIPTION_ID,
            name = cleanName,
            protocol = VpnProtocol.CUSTOM_DNS,
            address = parsed.host,
            port = parsed.port,
            countryCode = "DNS",
            flagEmoji = "\uD83C\uDF10",
            rawUri = parsed.canonicalUri,
            uuidOrPassword = "dns",
            security = if (parsed.transport == CustomDnsTransport.DOT || parsed.transport == CustomDnsTransport.DOH) "tls" else "none",
            network = parsed.transport.wireValue,
            sni = if (!parsed.isIpLiteral) parsed.host else "",
            path = if (parsed.transport == CustomDnsTransport.DOH) parsed.dohPath else "",
            host = parsed.host
        )
    }

    private fun splitHostAndPort(input: String): Pair<String, Int?>? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null

        // Bracketed IPv6: [2606:4700:4700::1111] or [2606:4700:4700::1111]:53
        if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx <= 1) return null
            val host = trimmed.substring(1, closeIdx).lowercase(Locale.ROOT)
            val rest = trimmed.substring(closeIdx + 1)
            if (rest.isEmpty()) return host to null
            if (!rest.startsWith(":")) return null
            val port = rest.substring(1).toIntOrNull() ?: return null
            return host to port
        }

        // Unbracketed IPv6 (2+ colons)
        val colonCount = trimmed.count { it == ':' }
        if (colonCount >= 2) {
            return trimmed.lowercase(Locale.ROOT) to null
        }

        // IPv4 or domain with single :port
        if (colonCount == 1) {
            val idx = trimmed.lastIndexOf(':')
            val host = trimmed.substring(0, idx).lowercase(Locale.ROOT)
            val portStr = trimmed.substring(idx + 1)
            val port = portStr.toIntOrNull() ?: return null
            return host to port
        }

        return trimmed.lowercase(Locale.ROOT) to null
    }

    fun isValidHost(host: String): Boolean {
        val h = host.trim().lowercase(Locale.ROOT)
        if (h.isEmpty() || h.length > 253) return false
        if (h == "0.0.0.0" || h == "127.0.0.1" || h == "::1" || h == "::" || h == "localhost" || h.startsWith("127.")) {
            return false
        }
        if (isIpv4(h) || isIpv6(h)) return true
        // Domain name must have at least one dot and valid LDH labels
        val labels = h.split('.')
        if (labels.size < 2) return false
        if (labels.last().all(Char::isDigit)) return false // reject broken numeric IP like 1.2.3
        return labels.all { label -> DOMAIN_LABEL_REGEX.matches(label) }
    }

    fun isIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) && (part.toIntOrNull() in 0..255)
        }
    }

    fun isIpv6(value: String): Boolean {
        val clean = value.removePrefix("[").removeSuffix("]")
        val colonCount = clean.count { it == ':' }
        if (colonCount < 2) return false
        return clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    }
}
