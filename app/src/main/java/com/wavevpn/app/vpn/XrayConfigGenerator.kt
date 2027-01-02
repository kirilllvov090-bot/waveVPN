package com.wavevpn.app.vpn

import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.VpnProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Generates valid Xray-core JSON configuration files for:
 * - Standard single-outbound nodes (VLESS/Reality, VMess, Trojan, Shadowsocks, Hysteria2, with pinnedPeerCertSha256)
 * - Full composite Xray JSON profiles (with `burstObservatory`, `observatory`, `loopback` outbounds,
 *   `balancers`, `routing`, `pinnedPeerCertSha256`, `dialerProxy`, `fragment`, etc.)
 * plus YAML configuration for `hev-socks5-tunnel`.
 */
object XrayConfigGenerator {

    const val LOCAL_SOCKS_PORT = 10808
    const val LOCAL_HTTP_PORT = 10809
    // 1280 is IPv6 minimum MTU and avoids silent packet fragmentation/blackholing on 4G/LTE/5G/NAT64 carriers
    const val TUN_MTU = 1280
    const val TUN_IPV4 = "10.8.0.2"
    const val TUN_IPV6 = "fd00:10:8::2"

    private val prettyJson = Json { prettyPrint = true }
    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val privateCidrs = listOf(
        "127.0.0.0/8",
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "169.254.0.0/16",
        "::1/128",
        "fc00::/7",
        "fe80::/10"
    )

    fun buildXrayConfig(
        server: ServerNode,
        settings: AppSettings = AppSettings(),
        socksPort: Int = LOCAL_SOCKS_PORT,
        systemDnsServers: List<String> = emptyList(),
        preResolvedHosts: Map<String, String> = emptyMap()
    ): String = generateConfigJson(
        server = server,
        settings = settings,
        socksPort = socksPort,
        systemDnsServers = systemDnsServers,
        preResolvedHosts = preResolvedHosts
    )

    fun generateConfigJson(
        server: ServerNode,
        settings: AppSettings,
        socksPort: Int = LOCAL_SOCKS_PORT,
        systemDnsServers: List<String> = emptyList(),
        preResolvedHosts: Map<String, String> = emptyMap()
    ): String {
        if (server.isRawXrayJson) {
            return adaptRawXrayConfig(
                rawJson = server.extraConfig,
                settings = settings,
                forPing = false,
                socksPort = socksPort,
                systemDnsServers = systemDnsServers,
                preResolvedHosts = preResolvedHosts
            )
        }
        val useFragment = shouldUseTlsFragment(server, settings)
        val hasIpv6OnlyHost = preResolvedHosts.values.any { it.contains(':') }
        val effectiveDomainStrategy = when {
            settings.ipv6Enabled || hasIpv6OnlyHost -> "UseIP"
            else -> "UseIPv4"
        }
        val root = buildJsonObject {
            put("log", buildJsonObject {
                put("loglevel", "warning")
            })
            put("dns", buildMobileResilientDns(settings, systemDnsServers, preResolvedHosts))
            put("inbounds", buildJsonArray {
                add(buildLocalSocksInbound("socks-in", socksPort))
            })
            put("outbounds", buildJsonArray {
                add(
                    buildProxyOutbound(
                        server = server,
                        settings = settings,
                        useFragment = useFragment,
                        dialAddressOverride = null,
                        domainStrategyOverride = effectiveDomainStrategy
                    )
                )
                if (useFragment) {
                    add(buildFragmentOutbound(settings, effectiveDomainStrategy))
                }
                add(buildJsonObject {
                    put("tag", "direct")
                    put("protocol", "freedom")
                    put("settings", buildJsonObject {
                        put("domainStrategy", effectiveDomainStrategy)
                    })
                })
                add(buildJsonObject {
                    put("tag", "block")
                    put("protocol", "blackhole")
                })
            })
            // Use explicit private/reserved CIDRs so Xray never fails when geoip.dat is absent
            put("routing", buildJsonObject {
                put("domainStrategy", "AsIs")
                put("rules", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "field")
                        put("ip", buildJsonArray {
                            privateCidrs.forEach { add(JsonPrimitive(it)) }
                        })
                        put("outboundTag", "direct")
                    })
                })
            })
        }
        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    /**
     * Generates a lightweight Xray-core JSON config with NO local inbounds (`inbounds: []`)
     * specifically for `LibXray.ping()`.
     * When [resolvedServerIp] is provided (resolved via Android's native `netd`), the outbound dials
     * the IP directly while preserving the original hostname in SNI / Host headers — completely
     * eliminating Go/Xray DNS timeouts on mobile carriers that block `1.1.1.1`/`8.8.8.8` UDP:53.
     */
    fun buildPingConfigJson(
        server: ServerNode,
        settings: AppSettings = AppSettings(),
        resolvedServerIp: String? = null,
        systemDnsServers: List<String> = emptyList(),
        preResolvedHosts: Map<String, String> = emptyMap()
    ): String {
        if (server.isRawXrayJson) {
            return adaptRawXrayConfig(
                rawJson = server.extraConfig,
                settings = settings,
                forPing = true,
                systemDnsServers = systemDnsServers,
                preResolvedHosts = preResolvedHosts
            )
        }
        val cleanResolvedIp = resolvedServerIp?.trim()?.takeIf { it.isNotEmpty() }
        val mergedHosts = LinkedHashMap<String, String>(preResolvedHosts)
        if (cleanResolvedIp != null && !AndroidNetworkResolver.isIpLiteral(server.address)) {
            mergedHosts[server.address.trim()] = cleanResolvedIp
        }
        val dialTargetIsIp = cleanResolvedIp != null || AndroidNetworkResolver.isIpLiteral(server.address)
        val hasIpv6OnlyHost = (cleanResolvedIp?.contains(':') == true) ||
            mergedHosts.values.any { it.contains(':') }
        val effectiveDomainStrategy = when {
            dialTargetIsIp -> "AsIs"
            settings.ipv6Enabled || hasIpv6OnlyHost -> "UseIP"
            else -> "UseIPv4"
        }

        val useFragment = shouldUseTlsFragment(server, settings)
        val root = buildJsonObject {
            put("log", buildJsonObject {
                put("loglevel", "none")
            })
            put("dns", buildMobileResilientDns(settings, systemDnsServers, mergedHosts))
            put("inbounds", buildJsonArray { })
            put("outbounds", buildJsonArray {
                add(
                    buildProxyOutbound(
                        server = server,
                        settings = settings,
                        useFragment = useFragment,
                        dialAddressOverride = cleanResolvedIp,
                        domainStrategyOverride = effectiveDomainStrategy
                    )
                )
                if (useFragment) {
                    add(buildFragmentOutbound(settings, effectiveDomainStrategy))
                }
                add(buildJsonObject {
                    put("tag", "direct")
                    put("protocol", "freedom")
                    put("settings", buildJsonObject {
                        put("domainStrategy", if (settings.ipv6Enabled || hasIpv6OnlyHost) "UseIP" else "UseIPv4")
                    })
                })
            })
        }
        return Json.encodeToString(JsonObject.serializer(), root)
    }

    /**
     * Mobile-resilient DNS:
     * 1. Pins [preResolvedHosts] in `dns.hosts` (resolved via Android `netd`) for 0ms local lookup.
     * 2. Lists real active Android [systemDnsServers] (carrier LTE/5G or Wi-Fi router DNS) FIRST so
     *    Xray never stalls on Go's broken `"localhost"` `[::1]:53` or carrier-blocked `1.1.1.1`.
     * 3. Keeps user DNS, DoH, and `"localhost"` as ordered fallbacks.
     */
    private fun buildMobileResilientDns(
        settings: AppSettings,
        systemDnsServers: List<String> = emptyList(),
        preResolvedHosts: Map<String, String> = emptyMap()
    ): JsonObject = buildJsonObject {
        if (preResolvedHosts.isNotEmpty()) {
            put("hosts", buildJsonObject {
                for ((host, ip) in preResolvedHosts) {
                    if (host.isNotBlank() && ip.isNotBlank()) {
                        put(host, ip)
                    }
                }
            })
        }
        val orderedServers = LinkedHashSet<String>()
        systemDnsServers
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { orderedServers.add(it) }
        orderedServers.add(sanitizeDnsServer(settings.dnsPrimary, "1.1.1.1"))
        orderedServers.add(sanitizeDnsServer(settings.dnsSecondary, "8.8.8.8"))
        orderedServers.add("https+local://1.1.1.1/dns-query")
        orderedServers.add("localhost")

        put("servers", buildJsonArray {
            orderedServers.forEach { add(JsonPrimitive(it)) }
        })
        val hasIpv6Only = preResolvedHosts.values.any { it.contains(':') } ||
            (systemDnsServers.isNotEmpty() && systemDnsServers.all { it.contains(':') })
        put("queryStrategy", if (settings.ipv6Enabled || hasIpv6Only) "UseIP" else "UseIPv4")
    }

    /**
     * Adapts a full custom/composite Xray JSON profile (e.g. Happ / Remnawave "Белые списки [АВТОВЫБОР ⭐]"
     * with `burstObservatory`, `loopback`, `balancers`, `routing`, `pinnedPeerCertSha256`, `dialerProxy`)
     * so it runs cleanly inside Android's `libXray` + `hev-socks5-tunnel` environment:
     * 1. Strips non-Xray metadata (`remarks`, `name`, `description`) and desktop log file paths.
     * 2. Injects our local SOCKS5 inbound on `127.0.0.1:10808` (preserving the original socks inbound tag
     *    so `inboundTag` routing rules keep matching!), drops conflicting `tun` / duplicate-port inbounds,
     *    and keeps all internal `loopback` target inbounds intact.
     * 3. Sanitizes `geoip:` / `geosite:` references in `routing.rules` (replacing `geoip:private` with
     *    explicit CIDRs and removing references requiring unbundled `.dat` files) so Xray never fails to start.
     * 4. Injects Android's real carrier/Wi-Fi DNS servers & pre-resolved outbound hosts into `dns` so
     *    domain-based composite profiles work smoothly on mobile carriers that block `1.1.1.1`/`8.8.8.8`.
     * 5. Preserves ALL `outbounds`, `burstObservatory`, `observatory`, `balancers`, and `pinnedPeerCertSha256`.
     */
    fun adaptRawXrayConfig(
        rawJson: String,
        settings: AppSettings = AppSettings(),
        forPing: Boolean = false,
        socksPort: Int = LOCAL_SOCKS_PORT,
        systemDnsServers: List<String> = emptyList(),
        preResolvedHosts: Map<String, String> = emptyMap()
    ): String {
        val parsed = runCatching { lenientJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return rawJson

        val entries = linkedMapOf<String, JsonElement>()
        for ((key, value) in parsed) {
            when (key) {
                // Non-standard subscription metadata & desktop-only API/stats keys that fail on Android non-root
                "remarks", "name", "description", "id", "meta", "api", "stats" -> continue
                // Sanitize log to prevent writing to non-existent desktop paths
                "log" -> {
                    entries["log"] = buildJsonObject {
                        put("loglevel", if (forPing) "none" else "warning")
                    }
                }
                "inbounds" -> Unit // Handled below
                "routing" -> {
                    val routingObj = value as? JsonObject
                    if (routingObj != null) {
                        entries["routing"] = sanitizeRoutingForAndroid(routingObj)
                    }
                }
                else -> entries[key] = value
            }
        }

        if ("log" !in entries) {
            entries["log"] = buildJsonObject {
                put("loglevel", if (forPing) "none" else "warning")
            }
        }

        if ("dns" !in entries) {
            entries["dns"] = buildMobileResilientDns(settings, systemDnsServers, preResolvedHosts)
        } else {
            val existingDns = entries["dns"] as? JsonObject
            if (existingDns != null) {
                val updatedDnsMap = linkedMapOf<String, JsonElement>()
                for ((k, v) in existingDns) {
                    updatedDnsMap[k] = v
                }

                // Merge pre-resolved outbound host IPs into dns.hosts
                if (preResolvedHosts.isNotEmpty()) {
                    val existingHosts = (existingDns["hosts"] as? JsonObject).orEmpty()
                    val mergedHosts = linkedMapOf<String, JsonElement>()
                    for ((h, ip) in preResolvedHosts) {
                        if (h.isNotBlank() && ip.isNotBlank()) {
                            mergedHosts[h] = JsonPrimitive(ip)
                        }
                    }
                    for ((k, v) in existingHosts) {
                        mergedHosts[k] = v
                    }
                    updatedDnsMap["hosts"] = JsonObject(mergedHosts)
                }

                // Prepend Android's real carrier/Wi-Fi DNS servers so mobile DNS never stalls
                val existingServers = existingDns["servers"] as? JsonArray
                if (existingServers != null) {
                    val mergedServers = mutableListOf<JsonElement>()
                    val seen = HashSet<String>()
                    for (sysDns in systemDnsServers) {
                        val trimmed = sysDns.trim()
                        if (trimmed.isNotEmpty() && seen.add(trimmed.lowercase())) {
                            mergedServers.add(JsonPrimitive(trimmed))
                        }
                    }
                    for (srv in existingServers) {
                        val prim = (srv as? JsonPrimitive)?.contentOrNull?.trim()
                        if (prim != null) {
                            if (seen.add(prim.lowercase())) {
                                mergedServers.add(srv)
                            }
                        } else {
                            mergedServers.add(srv)
                        }
                    }
                    if (seen.add("localhost")) {
                        mergedServers.add(JsonPrimitive("localhost"))
                    }
                    updatedDnsMap["servers"] = JsonArray(mergedServers)
                }
                entries["dns"] = JsonObject(updatedDnsMap)
            }
        }

        // Normalize inbounds
        val originalInbounds = (parsed["inbounds"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (forPing) {
            entries["inbounds"] = buildJsonArray { }
        } else {
            // Preserve the tag of the first existing socks/mixed (or tun) inbound so routing rules matching inboundTag still fire!
            val existingSocksTag = originalInbounds
                .firstOrNull { inb ->
                    val proto = (inb["protocol"] as? JsonPrimitive)?.contentOrNull?.lowercase().orEmpty()
                    proto == "socks" || proto == "mixed"
                }
                ?.let { (it["tag"] as? JsonPrimitive)?.contentOrNull?.takeIf { t -> t.isNotBlank() } }
                ?: originalInbounds
                    .firstOrNull { inb ->
                        val proto = (inb["protocol"] as? JsonPrimitive)?.contentOrNull?.lowercase().orEmpty()
                        proto == "tun"
                    }
                    ?.let { (it["tag"] as? JsonPrimitive)?.contentOrNull?.takeIf { t -> t.isNotBlank() } }
                ?: "socks-in"

            val normalizedInbounds = mutableListOf<JsonObject>()
            normalizedInbounds.add(buildLocalSocksInbound(existingSocksTag, socksPort))

            // Keep only safe non-conflicting localhost unprivileged secondary inbounds (skip tun/socks/http/api/privileged ports)
            for (inb in originalInbounds) {
                val proto = (inb["protocol"] as? JsonPrimitive)?.contentOrNull?.lowercase().orEmpty()
                val port = (inb["port"] as? JsonPrimitive)?.intOrNull
                val tag = (inb["tag"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val listen = (inb["listen"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (proto == "tun" || proto == "socks" || proto == "mixed" || proto == "http") continue
                if (tag.equals("api", ignoreCase = true) || tag == existingSocksTag) continue
                if (port != null && (port < 1024 || port == socksPort || port == LOCAL_SOCKS_PORT || port == LOCAL_HTTP_PORT)) continue
                if (listen.isNotEmpty() && listen != "127.0.0.1" && listen != "localhost") continue
                normalizedInbounds.add(inb)
            }

            entries["inbounds"] = JsonArray(normalizedInbounds)
        }

        val adapted = JsonObject(entries)
        return if (forPing) {
            Json.encodeToString(JsonObject.serializer(), adapted)
        } else {
            prettyJson.encodeToString(JsonObject.serializer(), adapted)
        }
    }

    private fun buildLocalSocksInbound(tag: String, socksPort: Int = LOCAL_SOCKS_PORT): JsonObject = buildJsonObject {
        put("tag", tag)
        put("port", socksPort)
        put("listen", "127.0.0.1")
        put("protocol", "socks")
        put("sniffing", buildJsonObject {
            put("enabled", true)
            put("destOverride", buildJsonArray {
                add(JsonPrimitive("http"))
                add(JsonPrimitive("tls"))
                add(JsonPrimitive("quic"))
            })
            put("routeOnly", false)
        })
        put("settings", buildJsonObject {
            put("auth", "noauth")
            put("udp", true)
        })
    }

    /**
     * Replaces `geoip:private` with explicit CIDRs and strips `geoip:` / `geosite:` entries
     * that require external `.dat` files not bundled in the APK, while keeping all balancers,
     * loopback `inboundTag` rules, domain/IP/port rules, and strategy settings intact.
     */
    private fun sanitizeRoutingForAndroid(routing: JsonObject): JsonObject {
        val rawRules = routing["rules"] as? JsonArray ?: return routing
        val cleanedRules = mutableListOf<JsonElement>()

        for (ruleElem in rawRules) {
            val rule = ruleElem as? JsonObject
            if (rule == null) {
                cleanedRules.add(ruleElem)
                continue
            }

            var modified = false
            val ruleMap = linkedMapOf<String, JsonElement>()
            var hadGeoIpOrSite = false

            for ((k, v) in rule) {
                when (k) {
                    "ip" -> {
                        val arr = v as? JsonArray
                        if (arr != null) {
                            val newIps = mutableListOf<JsonElement>()
                            for (item in arr) {
                                val str = (item as? JsonPrimitive)?.contentOrNull.orEmpty()
                                when {
                                    str.equals("geoip:private", ignoreCase = true) -> {
                                        privateCidrs.forEach { newIps.add(JsonPrimitive(it)) }
                                        modified = true
                                    }
                                    str.startsWith("geoip:", ignoreCase = true) ||
                                        str.startsWith("ext:", ignoreCase = true) -> {
                                        hadGeoIpOrSite = true
                                        modified = true
                                    }
                                    else -> newIps.add(item)
                                }
                            }
                            if (newIps.isNotEmpty()) {
                                ruleMap[k] = JsonArray(newIps)
                            }
                        } else {
                            ruleMap[k] = v
                        }
                    }

                    "domain" -> {
                        val arr = v as? JsonArray
                        if (arr != null) {
                            val newDomains = mutableListOf<JsonElement>()
                            for (item in arr) {
                                val str = (item as? JsonPrimitive)?.contentOrNull.orEmpty()
                                if (str.startsWith("geosite:", ignoreCase = true) ||
                                    str.startsWith("ext:", ignoreCase = true)
                                ) {
                                    hadGeoIpOrSite = true
                                    modified = true
                                } else {
                                    newDomains.add(item)
                                }
                            }
                            if (newDomains.isNotEmpty()) {
                                ruleMap[k] = JsonArray(newDomains)
                            }
                        } else {
                            ruleMap[k] = v
                        }
                    }

                    else -> ruleMap[k] = v
                }
            }

            // If a rule ONLY existed for geoip:/geosite: and now has no matcher left, drop it
            // so it does NOT accidentally turn into a match-everything rule!
            val hasMatcher = ruleMap.keys.any {
                it in setOf(
                    "domain", "ip", "port", "sourcePort", "network",
                    "source", "user", "inboundTag", "protocol", "attrs"
                )
            }
            if (hadGeoIpOrSite && !hasMatcher) {
                continue
            }
            cleanedRules.add(if (modified) JsonObject(ruleMap) else rule)
        }

        val updatedRouting = linkedMapOf<String, JsonElement>()
        for ((k, v) in routing) {
            if (k == "rules") {
                updatedRouting["rules"] = JsonArray(cleanedRules)
            } else {
                updatedRouting[k] = v
            }
        }
        return JsonObject(updatedRouting)
    }

    /**
     * Generates the YAML configuration for hev-socks5-tunnel (TProxyService) bridging
     * the Android TUN file descriptor into Xray-core's local SOCKS5 inbound.
     * Supports dual-stack IPv4 + IPv6 (essential on modern 4G/5G cellular carriers) and
     * mobile-friendly socket timeouts.
     */
    fun buildHevTunnelConfig(
        mtu: Int = TUN_MTU,
        socksAddress: String = "127.0.0.1",
        socksPort: Int = LOCAL_SOCKS_PORT,
        enableIpv6: Boolean = false
    ): String = buildString {
        appendLine("tunnel:")
        appendLine("  mtu: $mtu")
        appendLine("  ipv4: $TUN_IPV4")
        if (enableIpv6) {
            appendLine("  ipv6: '$TUN_IPV6'")
        }
        appendLine("socks5:")
        appendLine("  port: $socksPort")
        appendLine("  address: $socksAddress")
        appendLine("  udp: 'udp'")
        appendLine("misc:")
        appendLine("  task-stack-size: 81920")
        appendLine("  connect-timeout: 8000")
        appendLine("  read-write-timeout: 60000")
        append("  log-level: warn")
    }

    internal fun sanitizeDnsServer(raw: String, fallback: String): String {
        val trimmed = raw.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isEmpty()) return fallback
        // Strict IPv4 check
        val ipv4Parts = trimmed.split('.')
        if (ipv4Parts.size == 4 && ipv4Parts.all { part ->
                part.isNotEmpty() && part.all(Char::isDigit) && (part.toIntOrNull() in 0..255)
            }
        ) {
            return trimmed
        }
        // Strict IPv6 literal check (must contain at least 2 colons and only hex digits, colons, or embedded IPv4 dots)
        val colonCount = trimmed.count { it == ':' }
        if (colonCount >= 2 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return trimmed
        }
        return fallback
    }

    private fun shouldUseTlsFragment(server: ServerNode, settings: AppSettings): Boolean {
        if (!settings.tlsFragmentEnabled || server.isRawXrayJson) return false
        if (server.protocol !in setOf(VpnProtocol.VLESS, VpnProtocol.VMESS, VpnProtocol.TROJAN)) return false
        val sec = server.security.lowercase()
        if (sec != "tls" && sec != "reality") return false
        val net = server.network.ifBlank { "tcp" }.lowercase()
        return net in setOf("tcp", "raw", "ws", "grpc", "xhttp", "splithttp", "httpupgrade")
    }

    private fun buildFragmentOutbound(
        settings: AppSettings,
        domainStrategyOverride: String? = null
    ): JsonObject = buildJsonObject {
        put("tag", "fragment")
        put("protocol", "freedom")
        put("settings", buildJsonObject {
            put("domainStrategy", domainStrategyOverride ?: if (settings.ipv6Enabled) "UseIP" else "UseIPv4")
            put("fragment", buildJsonObject {
                put("packets", "tlshello")
                put("length", "10-20")
                put("interval", "10-20")
            })
        })
        put("streamSettings", buildJsonObject {
            put("sockopt", buildJsonObject {
                put("tcpNoDelay", true)
                put("tcpKeepAliveIdle", 30)
                put("tcpKeepAliveInterval", 15)
            })
        })
    }

    private fun buildProxyOutbound(
        server: ServerNode,
        settings: AppSettings,
        useFragment: Boolean,
        dialAddressOverride: String? = null,
        domainStrategyOverride: String? = null
    ): JsonObject = buildJsonObject {
        val dialAddress = dialAddressOverride?.takeIf { it.isNotBlank() } ?: server.address
        val effectiveDomainStrategy = domainStrategyOverride
            ?: if (settings.ipv6Enabled) "UseIP" else "UseIPv4"

        put("tag", "proxy")
        when (server.protocol) {
            VpnProtocol.VLESS -> {
                put("protocol", "vless")
                put("settings", buildJsonObject {
                    put("vnext", buildJsonArray {
                        add(buildJsonObject {
                            put("address", dialAddress)
                            put("port", server.port)
                            put("users", buildJsonArray {
                                add(buildJsonObject {
                                    put("id", server.uuidOrPassword)
                                    put("encryption", "none")
                                    if (server.flow.isNotBlank()) put("flow", server.flow)
                                })
                            })
                        })
                    })
                })
                put(
                    "streamSettings",
                    buildStreamSettings(
                        server = server,
                        settings = settings,
                        useFragment = useFragment,
                        domainStrategyOverride = effectiveDomainStrategy,
                        dialAddressOverridden = dialAddressOverride != null
                    )
                )
            }

            VpnProtocol.VMESS -> {
                put("protocol", "vmess")
                put("settings", buildJsonObject {
                    put("vnext", buildJsonArray {
                        add(buildJsonObject {
                            put("address", dialAddress)
                            put("port", server.port)
                            put("users", buildJsonArray {
                                add(buildJsonObject {
                                    put("id", server.uuidOrPassword)
                                    put("alterId", 0)
                                    put("security", server.cipher.ifBlank { "auto" })
                                })
                            })
                        })
                    })
                })
                put(
                    "streamSettings",
                    buildStreamSettings(
                        server = server,
                        settings = settings,
                        useFragment = useFragment,
                        domainStrategyOverride = effectiveDomainStrategy,
                        dialAddressOverridden = dialAddressOverride != null
                    )
                )
            }

            VpnProtocol.TROJAN -> {
                put("protocol", "trojan")
                put("settings", buildJsonObject {
                    put("servers", buildJsonArray {
                        add(buildJsonObject {
                            put("address", dialAddress)
                            put("port", server.port)
                            put("password", server.uuidOrPassword)
                        })
                    })
                })
                put(
                    "streamSettings",
                    buildStreamSettings(
                        server = server,
                        settings = settings,
                        useFragment = useFragment,
                        domainStrategyOverride = effectiveDomainStrategy,
                        dialAddressOverridden = dialAddressOverride != null
                    )
                )
            }

            VpnProtocol.SHADOWSOCKS -> {
                put("protocol", "shadowsocks")
                put("settings", buildJsonObject {
                    put("servers", buildJsonArray {
                        add(buildJsonObject {
                            put("address", dialAddress)
                            put("port", server.port)
                            put("method", server.cipher.ifBlank { "aes-256-gcm" })
                            put("password", server.uuidOrPassword)
                        })
                    })
                })
                put("streamSettings", buildJsonObject {
                    put("sockopt", buildJsonObject {
                        put("tcpNoDelay", true)
                        put("tcpKeepAliveIdle", 30)
                        put("tcpKeepAliveInterval", 15)
                        put("domainStrategy", effectiveDomainStrategy)
                    })
                })
            }

            VpnProtocol.HYSTERIA2 -> {
                put("protocol", "hysteria")
                put("settings", buildJsonObject {
                    put("version", 2)
                    put("address", dialAddress)
                    put("port", server.port)
                })
                put("streamSettings", buildJsonObject {
                    put("network", "hysteria")
                    put("security", "tls")
                    put("hysteriaSettings", buildJsonObject {
                        put("version", 2)
                        put("auth", server.uuidOrPassword)
                    })
                    put("tlsSettings", buildJsonObject {
                        put("serverName", server.sni.ifBlank { server.address })
                        put("allowInsecure", server.allowInsecure)
                        put("alpn", buildJsonArray { add(JsonPrimitive("h3")) })
                    })
                })
            }

            VpnProtocol.WIREGUARD, VpnProtocol.AMNEZIA_WG -> {
                val formattedEndpoint = if (dialAddress.contains(':') && !dialAddress.startsWith("[")) {
                    "[$dialAddress]:${server.port}"
                } else {
                    "$dialAddress:${server.port}"
                }
                put("protocol", "wireguard")
                put("settings", buildJsonObject {
                    put("secretKey", server.uuidOrPassword)
                    put("address", buildJsonArray { add(JsonPrimitive("10.0.0.2/32")) })
                    put("mtu", 1280)
                    put("peers", buildJsonArray {
                        add(buildJsonObject {
                            put("publicKey", server.publicKey)
                            put("endpoint", formattedEndpoint)
                            put("keepAlive", 25)
                        })
                    })
                })
            }

            VpnProtocol.CUSTOM_DNS -> {
                put("protocol", "freedom")
                put("settings", buildJsonObject {
                    put("domainStrategy", effectiveDomainStrategy)
                })
            }
        }
    }

    private fun buildStreamSettings(
        server: ServerNode,
        settings: AppSettings,
        useFragment: Boolean,
        domainStrategyOverride: String? = null,
        dialAddressOverridden: Boolean = false
    ): JsonObject = buildJsonObject {
        val net = server.network.ifBlank { "tcp" }.lowercase()
        put("network", net)
        val sec = server.security.ifBlank { "none" }.lowercase()
        put("security", sec)

        val extraMeta = parseExtraMeta(server.extraConfig)
        val spiderX = extraMeta["spx"]?.takeIf { it.startsWith("/") } ?: "/"
        val pinnedCertSha256 = extraMeta["pcs"].orEmpty()

        if (sec == "reality") {
            put("realitySettings", buildJsonObject {
                put("show", false)
                put("fingerprint", server.fingerprint.ifBlank { "chrome" })
                put("serverName", server.sni.ifBlank { server.address })
                put("publicKey", server.publicKey)
                put("shortId", server.shortId)
                put("spiderX", spiderX)
            })
        } else if (sec == "tls") {
            put("tlsSettings", buildJsonObject {
                put("serverName", server.sni.ifBlank { server.address })
                put("allowInsecure", server.allowInsecure)
                put("fingerprint", server.fingerprint.ifBlank { "chrome" })
                if (pinnedCertSha256.isNotBlank()) {
                    put("pinnedPeerCertSha256", pinnedCertSha256)
                }
                if (server.alpn.isNotBlank()) {
                    put("alpn", buildJsonArray {
                        server.alpn.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                            add(JsonPrimitive(it))
                        }
                    })
                }
            })
        }

        // Preserve original domain Host header if outbound address was replaced by a pre-resolved IP
        val effectiveHttpHost = server.host.ifBlank {
            if (dialAddressOverridden && !AndroidNetworkResolver.isIpLiteral(server.address)) {
                server.address
            } else {
                ""
            }
        }

        when (net) {
            "ws" -> put("wsSettings", buildJsonObject {
                put("path", server.path.ifBlank { "/" })
                if (effectiveHttpHost.isNotBlank()) {
                    put("headers", buildJsonObject {
                        put("Host", effectiveHttpHost)
                    })
                }
            })
            "grpc" -> put("grpcSettings", buildJsonObject {
                put("serviceName", server.path)
            })
            "httpupgrade" -> put("httpupgradeSettings", buildJsonObject {
                put("path", server.path.ifBlank { "/" })
                if (effectiveHttpHost.isNotBlank()) put("host", effectiveHttpHost)
            })
            "xhttp", "splithttp" -> put("xhttpSettings", buildJsonObject {
                put("path", server.path.ifBlank { "/" })
                if (effectiveHttpHost.isNotBlank()) put("host", effectiveHttpHost)
            })
        }

        // Mobile-friendly TCP keepalive + domainStrategy (and optional DPI bypass fragment dialer)
        put("sockopt", buildJsonObject {
            put("tcpNoDelay", true)
            put("tcpKeepAliveIdle", 30)
            put("tcpKeepAliveInterval", 15)
            put("domainStrategy", domainStrategyOverride ?: if (settings.ipv6Enabled) "UseIP" else "UseIPv4")
            if (useFragment) {
                put("dialerProxy", "fragment")
            }
        })
    }

    private fun parseExtraMeta(extraConfig: String): Map<String, String> {
        val trimmed = extraConfig.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("{")) return emptyMap()
        if (trimmed.startsWith("/")) return mapOf("spx" to trimmed)
        val map = mutableMapOf<String, String>()
        for (line in trimmed.lines()) {
            val idx = line.indexOf('=')
            if (idx > 0) {
                map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
        }
        return map
    }
}
