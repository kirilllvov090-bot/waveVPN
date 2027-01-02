package com.wavevpn.app.domain.model

import com.wavevpn.app.domain.parser.CountryDetector
import kotlinx.serialization.Serializable

@Serializable
enum class VpnProtocol(val displayName: String, val scheme: String) {
    VLESS("VLESS", "vless"),
    VMESS("VMess", "vmess"),
    TROJAN("Trojan", "trojan"),
    SHADOWSOCKS("Shadowsocks", "ss"),
    HYSTERIA2("Hysteria2", "hysteria2"),
    WIREGUARD("WireGuard", "wireguard"),
    AMNEZIA_WG("AmneziaWG", "awg"),
    CUSTOM_DNS("DNS", "dns");

    val isWireGuardFamily: Boolean
        get() = this == WIREGUARD || this == AMNEZIA_WG

    val isDnsOnly: Boolean
        get() = this == CUSTOM_DNS

    companion object {
        fun fromString(value: String): VpnProtocol = when (value.lowercase().trim()) {
            "vless" -> VLESS
            "vmess" -> VMESS
            "trojan" -> TROJAN
            "ss", "shadowsocks" -> SHADOWSOCKS
            "hysteria2", "hy2", "hysteria" -> HYSTERIA2
            "wireguard", "wg" -> WIREGUARD
            "amneziawg", "amnezia_wg", "awg" -> AMNEZIA_WG
            "custom_dns", "dns", "doh", "dot" -> CUSTOM_DNS
            else -> VLESS
        }
    }
}

@Serializable
data class ServerNode(
    val id: String,
    val subscriptionId: String,
    val name: String,
    val protocol: VpnProtocol,
    val address: String,
    val port: Int,
    val countryCode: String,
    val flagEmoji: String,
    val rawUri: String,
    val uuidOrPassword: String = "",
    val security: String = "none",
    val network: String = "tcp",
    val sni: String = "",
    val publicKey: String = "",
    val shortId: String = "",
    val flow: String = "",
    val fingerprint: String = "chrome",
    val path: String = "",
    val host: String = "",
    val alpn: String = "",
    val cipher: String = "",
    val obfs: String = "",
    val obfsPassword: String = "",
    val allowInsecure: Boolean = false,
    val extraConfig: String = "",
    val latencyMs: Long? = null,
    val lastTestedAt: Long = 0L,
    val isFavorite: Boolean = false
) {
    val isFrance: Boolean
        get() = countryCode.equals("FR", ignoreCase = true)

    val isMoscow: Boolean
        get() = CountryDetector.isMoscowServer(name, address)

    val isRussiaOrMoscow: Boolean
        get() = CountryDetector.isRussiaOrMoscow(name, address, countryCode)

    val normalizedName: String
        get() = normalizeName(name)

    /**
     * Stable technical endpoint signature that survives display-name edits/emojis/tags
     * and UUID/password rotations while distinguishing distinct endpoints on shared hosts.
     */
    val favoriteEndpointKey: String
        get() = if (isRawXrayJson) {
            ""
        } else {
            buildEndpointKey(
                protocol = protocol,
                address = address,
                port = port,
                sni = sni,
                host = host,
                path = path,
                shortId = shortId,
                publicKey = publicKey
            )
        }

    val isRawXrayJson: Boolean
        get() {
            val trimmed = extraConfig.trimStart()
            return trimmed.startsWith("{") && trimmed.contains("\"outbounds\"")
        }

    val isDnsOnly: Boolean
        get() = protocol.isDnsOnly

    val isReachable: Boolean
        get() = latencyMs != null && latencyMs > 0L

    val protocolBadge: String
        get() = when {
            protocol == VpnProtocol.CUSTOM_DNS -> when (network.lowercase()) {
                "doh" -> "DNS • DoH"
                "dot" -> "DNS • DoT"
                "udp" -> "DNS • IP"
                else -> "DNS • Авто"
            }
            isRawXrayJson -> {
                if (extraConfig.contains("\"burstObservatory\"") ||
                    extraConfig.contains("\"observatory\"") ||
                    extraConfig.contains("\"balancers\"")
                ) {
                    "Xray • Авто-профиль"
                } else {
                    "Xray JSON"
                }
            }
            protocol == VpnProtocol.AMNEZIA_WG -> "AmneziaWG"
            protocol == VpnProtocol.WIREGUARD -> "WireGuard"
            protocol == VpnProtocol.VLESS && security.equals("reality", ignoreCase = true) -> {
                if (network.equals("xhttp", ignoreCase = true) || network.equals("splithttp", ignoreCase = true)) {
                    "VLESS • Reality • XHTTP"
                } else {
                    "VLESS • Reality"
                }
            }
            protocol == VpnProtocol.HYSTERIA2 -> "Hysteria2"
            security.equals("tls", ignoreCase = true) -> "${protocol.displayName} • TLS"
            else -> protocol.displayName
        }

    /**
     * Checks membership in the independent second Favorites folder ("Избранное 2")
     * for a single server against explicit IDs or exact legacy names.
     * For full lists, prefer [resolveFavorite2Servers] which enforces strict 1-to-1 matching.
     */
    fun isInFavorite2(
        savedIds: Set<String> = emptySet(),
        savedNames: Set<String> = emptySet(),
        savedEndpoints: Set<String> = emptySet()
    ): Boolean {
        if (id.isNotBlank() && id in savedIds) return true
        if (savedNames.isNotEmpty()) {
            val normName = normalizeName(name)
            if (normName.isNotBlank() && normName in savedNames) return true
        }
        return false
    }

    companion object {
        /**
         * Resolves Favorite 2 servers with a strict 1-to-1 guarantee:
         * each saved [Favorite2Entry] can claim AT MOST ONE [ServerNode].
         * - Pass 1: exact server ID match
         * - Pass 2: exact normalized name match (for rotated config/UUID after refresh)
         * - Pass 3: unique endpoint key match (only if non-blank and unique among unclaimed servers)
         * - Pass 4: fuzzy name match (only if provider tweaked 1-2 chars/emojis on refresh)
         *
         * Because each entry claims at most one server, tapping 1 server can NEVER add 2, 5, or 10;
         * and because entries retain (id, normalizedName, endpointKey) permanently across flaky refreshes
         * or internet drops, servers automatically re-bind 1-to-1 instead of disappearing.
         */
        fun resolveFavorite2Servers(
            servers: List<ServerNode>,
            entries: List<Favorite2Entry>,
            legacyIds: Set<String> = emptySet(),
            legacyNames: Set<String> = emptySet()
        ): List<ServerNode> {
            if (servers.isEmpty()) return emptyList()
            if (entries.isEmpty() && legacyIds.isEmpty() && legacyNames.isEmpty()) return emptyList()

            val byId = servers.associateBy { it.id }
            val matchedIds = LinkedHashSet<String>()
            val unmatchedEntries = mutableListOf<Favorite2Entry>()

            // Pass 1: exact server ID match for structured entries + legacy IDs
            for (entry in entries) {
                val direct = entry.id.takeIf { it.isNotBlank() }?.let { byId[it] }
                if (direct != null && direct.id !in matchedIds) {
                    matchedIds.add(direct.id)
                } else {
                    unmatchedEntries.add(entry)
                }
            }
            for (legacyId in legacyIds) {
                val direct = legacyId.takeIf { it.isNotBlank() }?.let { byId[it] }
                if (direct != null) {
                    matchedIds.add(direct.id)
                }
            }

            if (unmatchedEntries.isNotEmpty()) {
                val remaining = servers.filterTo(mutableListOf()) { it.id !in matchedIds }
                val stillUnmatched = mutableListOf<Favorite2Entry>()

                // Pass 2: exact normalized name (1-to-1)
                for (entry in unmatchedEntries) {
                    val norm = entry.normalizedName.takeIf { it.isNotBlank() }
                    val hit = if (norm != null) {
                        remaining.firstOrNull { it.normalizedName == norm }
                    } else null
                    if (hit != null) {
                        matchedIds.add(hit.id)
                        remaining.remove(hit)
                    } else {
                        stillUnmatched.add(entry)
                    }
                }

                // Pass 3: unique endpoint key (1-to-1, never shared CDN hosts)
                if (stillUnmatched.isNotEmpty() && remaining.isNotEmpty()) {
                    val endpointCounts = remaining
                        .mapNotNull { it.favoriteEndpointKey.takeIf { k -> k.isNotBlank() } }
                        .groupingBy { it }
                        .eachCount()
                    val afterEndpoint = mutableListOf<Favorite2Entry>()
                    for (entry in stillUnmatched) {
                        val ep = entry.endpointKey.takeIf { it.isNotBlank() }
                        val hit = if (ep != null && (endpointCounts[ep] ?: 0) == 1) {
                            remaining.firstOrNull { it.favoriteEndpointKey == ep }
                        } else null
                        if (hit != null) {
                            matchedIds.add(hit.id)
                            remaining.remove(hit)
                        } else {
                            afterEndpoint.add(entry)
                        }
                    }

                    // Pass 4: fuzzy name match (1-to-1, survives 1-2 char/emoji edits on refresh)
                    for (entry in afterEndpoint) {
                        val norm = entry.normalizedName.takeIf { it.isNotBlank() } ?: continue
                        val hit = remaining.firstOrNull { isFuzzyFavoriteNameMatch(norm, it.normalizedName) }
                        if (hit != null) {
                            matchedIds.add(hit.id)
                            remaining.remove(hit)
                        }
                    }
                }
            }

            // Legacy name fallback (at most 1 exact server per legacy name)
            if (legacyNames.isNotEmpty()) {
                for (legacyName in legacyNames) {
                    val norm = normalizeName(legacyName)
                    if (norm.isBlank()) continue
                    val hit = servers.firstOrNull { it.id !in matchedIds && it.normalizedName == norm }
                    if (hit != null) {
                        matchedIds.add(hit.id)
                    }
                }
            }

            return servers.filter { it.id in matchedIds }
        }
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val NON_ALNUM_CORE_REGEX = Regex("[^\\p{L}\\p{Nd}]")
        private val NUMBER_TOKEN_REGEX = Regex("\\p{Nd}+")
        private val BRACKET_TAG_REGEX = Regex("\\[[^\\]]{1,16}\\]|\\([^)]{1,16}\\)")

        fun normalizeName(name: String): String =
            name.trim().replace(MULTI_SPACE_REGEX, " ").lowercase()

        fun buildEndpointKey(
            protocol: VpnProtocol,
            address: String,
            port: Int,
            sni: String = "",
            host: String = "",
            path: String = "",
            shortId: String = "",
            publicKey: String = ""
        ): String {
            val cleanHost = address.trim().lowercase()
            if (cleanHost.isBlank() || port <= 0) return ""
            return listOf(
                protocol.name.lowercase(),
                cleanHost,
                port.toString(),
                sni.trim().lowercase(),
                host.trim().lowercase(),
                path.trim().lowercase(),
                shortId.trim().lowercase(),
                publicKey.trim().take(16).lowercase()
            ).joinToString("|")
        }

        /**
         * Strips emojis, flags, punctuation, brackets, and spaces to compare the core server identity.
         */
        fun stripSymbolsCore(name: String): String =
            name.lowercase().replace(NON_ALNUM_CORE_REGEX, "")

        /**
         * Resilient matcher for favorite servers across subscription refreshes:
         * - Survives added/removed emojis, spaces, brackets, or decorative symbols (e.g. `⚡`, `★`, `+`, `!`).
         * - Survives 1–2 character edits/insertions/deletions in server names.
         * - Prevents false positives between numbered siblings (e.g. `NL 1` will NEVER match `NL 2`)
         *   and short country codes (e.g. `FR 1` will NEVER match `FI 1`).
         */
        fun isFuzzyFavoriteNameMatch(nameA: String, nameB: String): Boolean {
            val normA = normalizeName(nameA)
            val normB = normalizeName(nameB)
            if (normA.isBlank() || normB.isBlank()) return false
            if (normA == normB) return true

            val coreA = stripSymbolsCore(normA)
            val coreB = stripSymbolsCore(normB)

            // Emoji/symbol-only server names
            if (coreA.isEmpty() || coreB.isEmpty()) {
                if (coreA.isNotEmpty() || coreB.isNotEmpty()) return false
                val lenDiff = kotlin.math.abs(normA.length - normB.length)
                return lenDiff <= 2 && (normA.startsWith(normB) || normB.startsWith(normA))
            }

            // Exact match after ignoring symbols, emojis, punctuation, and whitespace
            if (coreA == coreB) return true

            // If only one side gained/lost a bracketed badge like "[VIP]" or "(New)", compare the base core
            val hasBracketA = BRACKET_TAG_REGEX.containsMatchIn(normA)
            val hasBracketB = BRACKET_TAG_REGEX.containsMatchIn(normB)
            if (hasBracketA != hasBracketB) {
                val baseA = stripSymbolsCore(normA.replace(BRACKET_TAG_REGEX, ""))
                val baseB = stripSymbolsCore(normB.replace(BRACKET_TAG_REGEX, ""))
                if (baseA.length >= 4 && baseA == baseB) return true
            }

            val minLen = minOf(coreA.length, coreB.length)
            val lenDiff = kotlin.math.abs(coreA.length - coreB.length)
            if (minLen < 3 || lenDiff > 2) return false

            val numsA = NUMBER_TOKEN_REGEX.findAll(coreA).map { it.value.trimStart('0').ifEmpty { "0" } }.toList()
            val numsB = NUMBER_TOKEN_REGEX.findAll(coreB).map { it.value.trimStart('0').ifEmpty { "0" } }.toList()

            if (numsA != numsB) {
                // Never match two differently-numbered sibling servers (e.g. "NL 1" vs "NL 2")
                if (numsA.isNotEmpty() && numsB.isNotEmpty()) return false
                // Allow a single trailing digit added to an otherwise identical base name (e.g. "France" -> "France 1")
                return minLen >= 4 && lenDiff == 1 && (coreA.startsWith(coreB) || coreB.startsWith(coreA))
            }

            // For short names (3..5 chars), only allow a pure 1-character insertion/deletion (no substitutions like FR1 <-> FI1)
            if (minLen <= 5) {
                return lenDiff == 1 && boundedLevenshtein(coreA, coreB, maxDist = 1) == 1
            }

            val maxAllowedDist = if (minLen >= 8) 2 else 1
            return boundedLevenshtein(coreA, coreB, maxDist = maxAllowedDist) <= maxAllowedDist
        }

        private fun boundedLevenshtein(a: String, b: String, maxDist: Int): Int {
            val n = a.length
            val m = b.length
            if (kotlin.math.abs(n - m) > maxDist) return maxDist + 1
            var prev = IntArray(m + 1) { it }
            var curr = IntArray(m + 1)
            for (i in 1..n) {
                curr[0] = i
                var rowMin = curr[0]
                val ca = a[i - 1]
                for (j in 1..m) {
                    val cost = if (ca == b[j - 1]) 0 else 1
                    val v = minOf(
                        prev[j] + 1,
                        curr[j - 1] + 1,
                        prev[j - 1] + cost
                    )
                    curr[j] = v
                    if (v < rowMin) rowMin = v
                }
                if (rowMin > maxDist) return maxDist + 1
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[m]
        }
    }
}

@Serializable
data class Subscription(
    val id: String,
    val name: String,
    val url: String,
    val lastUpdated: Long = 0L,
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val expireTimestamp: Long = 0L,
    val serverCount: Int = 0,
    val autoUpdateEnabled: Boolean = true,
    val lastError: String? = null
) {
    val usedBytes: Long
        get() = (uploadBytes + downloadBytes).coerceAtLeast(0L)

    val hasTrafficInfo: Boolean
        get() = totalBytes > 0L || usedBytes > 0L

    val isExpired: Boolean
        get() = expireTimestamp > 0L && (expireTimestamp * 1000L) < System.currentTimeMillis()
}

@Serializable
enum class SelectionMode {
    AUTO_FRANCE,
    AUTO_COUNTRY,
    AUTO_EXCEPT_MOSCOW,
    AUTO_GLOBAL,
    AUTO_CUSTOM,
    MANUAL
}

@Serializable
data class CustomAutoSelectGroup(
    val id: String,
    val name: String,
    val serverNames: List<String> = emptyList()
)

/**
 * Single-line extensible country specification for the Home Auto-Select sheet & engine.
 */
@Serializable
data class AutoSelectCountrySpec(
    val countryCode: String,
    val flagEmoji: String,
    val displayName: String,
    val verifyRealGeoIp: Boolean = true
)

/**
 * Extensible registry of countries offered in the Home "Авто-выбор сервера" menu.
 * Adding a new country (e.g. Poland) requires adding just ONE line here —
 * UI cards, GeoIP/ping selection, and connection flow all adapt automatically.
 */
object AutoSelectCountries {
    val supported: List<AutoSelectCountrySpec> = listOf(
        AutoSelectCountrySpec(countryCode = "FR", flagEmoji = "\uD83C\uDDEB\uD83C\uDDF7", displayName = "Франция"),
        AutoSelectCountrySpec(countryCode = "NL", flagEmoji = "\uD83C\uDDF3\uD83C\uDDF1", displayName = "Нидерланды"),
        AutoSelectCountrySpec(countryCode = "DE", flagEmoji = "\uD83C\uDDE9\uD83C\uDDEA", displayName = "Германия"),
        AutoSelectCountrySpec(countryCode = "FI", flagEmoji = "\uD83C\uDDEB\uD83C\uDDEE", displayName = "Финляндия"),
        AutoSelectCountrySpec(countryCode = "PL", flagEmoji = "\uD83C\uDDF5\uD83C\uDDF1", displayName = "Польша"),
        AutoSelectCountrySpec(countryCode = "EE", flagEmoji = "\uD83C\uDDEA\uD83C\uDDEA", displayName = "Эстония")
    )

    fun findByCode(code: String?): AutoSelectCountrySpec? =
        code?.let { c -> supported.firstOrNull { it.countryCode.equals(c, ignoreCase = true) } }
}

@Serializable
enum class SplitTunnelMode {
    ALL_APPS,
    ALLOW_SELECTED,
    DISALLOW_SELECTED
}

@Serializable
enum class ThemeMode {
    DYNAMIC,
    SYSTEM,
    LIGHT,
    DARK,
    WARM_BEIGE,
    WARM_DARK
}

@Serializable
data class Favorite2Entry(
    val id: String,
    val normalizedName: String = "",
    val endpointKey: String = ""
)

data class AppSettings(
    val selectionMode: SelectionMode = SelectionMode.AUTO_FRANCE,
    val selectedServerId: String? = null,
    val autoCountryCode: String? = null,
    val selectedCustomAutoId: String? = null,
    val nonMoscowExcludedServerNames: Set<String> = emptySet(),
    val customAutoSelectGroups: List<CustomAutoSelectGroup> = emptyList(),
    val splitTunnelMode: SplitTunnelMode = SplitTunnelMode.ALL_APPS,
    val splitTunnelPackages: Set<String> = emptySet(),
    val autoFailover: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.DYNAMIC,
    val autoRefreshHours: Int = 12,
    val autoRefreshOnLaunch: Boolean = true,
    val sendHwid: Boolean = true,
    val deviceHwid: String = "",
    val bootAutoReconnect: Boolean = false,
    val showSpeedInNotification: Boolean = true,
    val dnsPrimary: String = "1.1.1.1",
    val dnsSecondary: String = "8.8.8.8",
    val ipv6Enabled: Boolean = false,
    val tlsFragmentEnabled: Boolean = false,
    val reducedAnimations: Boolean = false,
    val favorite2Entries: List<Favorite2Entry> = emptyList(),
    val favorite2ServerIds: Set<String> = emptySet(),
    val favorite2ServerNames: Set<String> = emptySet(),
    val favorite2ServerEndpoints: Set<String> = emptySet()
)

sealed interface ConnectionState {
    data object Disconnected : ConnectionState

    data class Connecting(
        val statusHint: String = "Поиск лучшего узла…",
        val targetServer: ServerNode? = null
    ) : ConnectionState

    data class Connected(
        val server: ServerNode,
        val mode: SelectionMode,
        val connectedSinceMs: Long,
        val downloadSpeedBps: Long = 0L,
        val uploadSpeedBps: Long = 0L,
        val totalRxBytes: Long = 0L,
        val totalTxBytes: Long = 0L,
        val coreEngineLabel: String = "Xray-core"
    ) : ConnectionState

    data object Disconnecting : ConnectionState

    data class Error(
        val message: String,
        val recoverable: Boolean = true
    ) : ConnectionState
}

@Serializable
data class IpInfo(
    val ip: String,
    val country: String,
    val countryCode: String,
    val flagEmoji: String,
    val city: String,
    val region: String,
    val org: String,
    val timezone: String,
    val connectionType: String,
    val isVpnActive: Boolean,
    val checkedAtMs: Long = System.currentTimeMillis()
)

data class InstalledAppInfo(
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean
)
