package com.wavevpn.app.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Mobile & Wi-Fi resilient network helper for WaveVPN:
 * - Locates the active physical (non-VPN) Android Network so sockets & DNS work reliably on 4G/5G/Wi-Fi
 *   even while a previous VPN/AmneziaWG tunnel is active or transitioning.
 * - Reads real carrier/router DNS servers from Android `LinkProperties` (fixing Go/Xray's broken `"localhost"`
 *   DNS lookup on Android and blocked `1.1.1.1`/`8.8.8.8` UDP:53 on mobile carriers).
 * - Pre-resolves VPN server hostnames via Android `netd` (`network.getAllByName`), preferring IPv4
 *   while gracefully falling back to IPv6 on IPv6-only/NAT64 cellular carriers.
 */
object AndroidNetworkResolver {

    private const val DNS_CACHE_TTL_MS = 60_000L
    private const val DNS_RESOLVE_TIMEOUT_MS = 2_400L
    private const val RAW_XRAY_PRE_RESOLVE_BUDGET_MS = 4_000L

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private data class CachedAddresses(
        val addresses: List<InetAddress>,
        val resolvedAtMs: Long,
        val networkHandle: Long
    )

    private val addressCache = ConcurrentHashMap<String, CachedAddresses>()

    @Volatile
    private var lastNetworkHandle: Long = -1L

    fun findActivePhysicalNetwork(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null

        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                return active
            }
        }

        @Suppress("DEPRECATION")
        val allPhysical = cm.allNetworks.filter { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        if (allPhysical.isEmpty()) return null

        // Prefer a validated physical network, then Wi-Fi or Cellular
        return allPhysical.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        } ?: allPhysical.firstOrNull()
    }

    fun isCellularActive(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val physical = findActivePhysicalNetwork(context) ?: return false
        val caps = cm.getNetworkCapabilities(physical) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    /**
     * Reads real working DNS servers from the active physical network (carrier LTE/5G or Wi-Fi router).
     * Prefers IPv4 DNS servers; falls back to IPv6 DNS servers if the carrier is IPv6-only (NAT64).
     */
    fun getSystemDnsServers(context: Context, includeIpv6: Boolean = false): List<String> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return emptyList()
        val network = findActivePhysicalNetwork(context) ?: return emptyList()
        val linkProps = runCatching { cm.getLinkProperties(network) }.getOrNull() ?: return emptyList()

        val rawIps = linkProps.dnsServers
            .mapNotNull { it.hostAddress?.substringBefore('%')?.trim() }
            .filter { ip ->
                ip.isNotEmpty() &&
                    ip != "0.0.0.0" &&
                    ip != "::1" &&
                    !ip.startsWith("127.") &&
                    !ip.startsWith("fe80:", ignoreCase = true)
            }
            .distinct()

        val ipv4 = rawIps.filter { !it.contains(':') }
        val ipv6 = rawIps.filter { it.contains(':') }

        return when {
            includeIpv6 -> (ipv4 + ipv6).take(4)
            ipv4.isNotEmpty() -> ipv4.take(3)
            // IPv6-only mobile carrier (464XLAT/NAT64): keep IPv6 DNS so Xray still has a working resolver
            else -> ipv6.take(2)
        }
    }

    /**
     * Creates a Socket bound to the active physical network when available, avoiding stale routes
     * or accidental routing through an existing AmneziaWG tunnel during server probing.
     */
    fun createPhysicalSocket(context: Context): Socket {
        val network = findActivePhysicalNetwork(context)
        return runCatching { network?.socketFactory?.createSocket() }.getOrNull() ?: Socket()
    }

    /**
     * Resolves all IP addresses for [host] via Android's active physical network DNS (`netd`),
     * preferring IPv4 when [preferIpv6] is false while keeping IPv6 fallbacks for NAT64 cellular.
     * Strictly time-bounded via [NativeBlockingGuard] so dead DNS never hangs a VPN connection.
     */
    fun resolveAllAddresses(
        context: Context,
        host: String,
        preferIpv6: Boolean = false,
        timeoutMs: Long = DNS_RESOLVE_TIMEOUT_MS
    ): List<InetAddress> {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return emptyList()

        if (isIpLiteral(clean)) {
            return runCatching { listOf(InetAddress.getByName(clean)) }.getOrDefault(emptyList())
        }

        val network = findActivePhysicalNetwork(context)
        val currentHandle = network?.networkHandle ?: -1L
        if (currentHandle != lastNetworkHandle) {
            addressCache.clear()
            lastNetworkHandle = currentHandle
        }

        val cacheKey = clean.lowercase(Locale.ROOT)
        val now = SystemClock.elapsedRealtime()
        val cached = addressCache[cacheKey]
        val rawAddresses = if (cached != null &&
            cached.networkHandle == currentHandle &&
            (now - cached.resolvedAtMs) < DNS_CACHE_TTL_MS &&
            cached.addresses.isNotEmpty()
        ) {
            cached.addresses
        } else {
            val resolved = NativeBlockingGuard.runSyncWithTimeout(timeoutMs) {
                runCatching {
                    network?.getAllByName(clean)?.toList()
                }.getOrNull()?.takeIf { it.isNotEmpty() }
                    ?: runCatching { InetAddress.getAllByName(clean).toList() }.getOrDefault(emptyList())
            }.orEmpty()

            val valid = resolved.filter { addr ->
                val ip = addr.hostAddress.orEmpty()
                ip.isNotEmpty() && ip != "0.0.0.0" && !ip.startsWith("127.") && ip != "::1"
            }
            if (valid.isNotEmpty()) {
                addressCache[cacheKey] = CachedAddresses(
                    addresses = valid,
                    resolvedAtMs = now,
                    networkHandle = currentHandle
                )
            }
            valid
        }

        if (rawAddresses.isEmpty()) return emptyList()
        val ipv4 = rawAddresses.filterIsInstance<Inet4Address>()
        val ipv6 = rawAddresses.filterIsInstance<Inet6Address>()
        return if (preferIpv6) ipv6 + ipv4 else ipv4 + ipv6
    }

    fun resolvePreferredIp(
        context: Context,
        host: String,
        preferIpv6: Boolean = false,
        timeoutMs: Long = DNS_RESOLVE_TIMEOUT_MS
    ): String? {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return null
        if (isIpLiteral(clean)) return clean
        return resolveAllAddresses(context, clean, preferIpv6, timeoutMs)
            .firstOrNull()
            ?.hostAddress
            ?.substringBefore('%')
    }

    /**
     * Pre-resolves domain names found inside a composite raw Xray JSON config (outbounds)
     * so Xray's `dns.hosts` has immediate local IP mappings on mobile networks where `1.1.1.1` is blocked.
     * Enforces an overall time budget so many unreachable domains cannot stall VPN connection.
     */
    fun preResolveRawXrayHosts(
        context: Context,
        rawJson: String,
        preferIpv6: Boolean = false,
        maxHosts: Int = 20
    ): Map<String, String> {
        val hosts = extractOutboundHostsFromRawJson(rawJson).take(maxHosts)
        if (hosts.isEmpty()) return emptyMap()
        val resolved = LinkedHashMap<String, String>(hosts.size)
        val deadline = SystemClock.elapsedRealtime() + RAW_XRAY_PRE_RESOLVE_BUDGET_MS
        for (host in hosts) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 200L) break
            val ip = resolvePreferredIp(
                context = context,
                host = host,
                preferIpv6 = preferIpv6,
                timeoutMs = minOf(remaining, 1_500L)
            )
            if (!ip.isNullOrBlank()) {
                resolved[host] = ip
            }
        }
        return resolved
    }

    fun extractOutboundHostsFromRawJson(rawJson: String): List<String> {
        val root = runCatching { lenientJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return emptyList()
        val outbounds = root["outbounds"] as? JsonArray ?: return emptyList()
        val hosts = LinkedHashSet<String>()

        fun maybeAdd(raw: String?) {
            val clean = raw?.trim()?.removePrefix("[")?.removeSuffix("]").orEmpty()
            if (clean.isNotEmpty() && !isIpLiteral(clean) && !isLocalHost(clean)) {
                hosts.add(clean)
            }
        }

        for (elem in outbounds) {
            val obj = elem as? JsonObject ?: continue
            val settings = obj["settings"] as? JsonObject ?: continue
            maybeAdd((settings["address"] as? JsonPrimitive)?.contentOrNull)

            (settings["vnext"] as? JsonArray)?.forEach { item ->
                val v = item as? JsonObject ?: return@forEach
                maybeAdd((v["address"] as? JsonPrimitive)?.contentOrNull)
            }
            (settings["servers"] as? JsonArray)?.forEach { item ->
                val s = item as? JsonObject ?: return@forEach
                maybeAdd((s["address"] as? JsonPrimitive)?.contentOrNull)
            }
            (settings["peers"] as? JsonArray)?.forEach { item ->
                val p = item as? JsonObject ?: return@forEach
                val ep = (p["endpoint"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (ep.isNotEmpty()) {
                    val epHost = if (ep.startsWith("[")) {
                        ep.substringAfter("[").substringBefore("]")
                    } else {
                        ep.substringBeforeLast(":")
                    }
                    maybeAdd(epHost)
                }
            }
        }
        return hosts.toList()
    }

    fun isIpLiteral(host: String): Boolean {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return false
        if (clean.contains(':')) return true
        val parts = clean.split('.')
        return parts.size == 4 && parts.all { part ->
            val n = part.toIntOrNull()
            n != null && n in 0..255
        }
    }

    private fun isLocalHost(host: String): Boolean {
        val lower = host.lowercase(Locale.ROOT)
        return lower == "localhost" || lower == "0.0.0.0" || lower == "::1" || lower.startsWith("127.")
    }
}
