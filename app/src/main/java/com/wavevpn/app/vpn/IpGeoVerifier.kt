package com.wavevpn.app.vpn

import android.content.Context
import android.os.SystemClock
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.usecase.GeoCountryResolver
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves each server's real destination IP address and verifies its actual GeoIP country code
 * via HTTPS batch GeoIP lookup (GeoJS + country.is fallback), with in-memory caching and fast
 * mobile-safe backoff when GeoIP endpoints are blocked or throttled by a cellular carrier.
 */
@Singleton
class IpGeoVerifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient
) : GeoCountryResolver {

    companion object {
        private const val GEO_BATCH_TIMEOUT_MS = 2800L
        private const val GEO_HTTP_TIMEOUT_MS = 2000L
        private const val GEO_UNAVAILABLE_BACKOFF_MS = 60_000L
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // IP string -> ISO-3166-1 alpha-2 country code (e.g. "FR", "DE", "NL")
    private val ipCountryCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var geoUnavailableUntilMs: Long = 0L

    @Volatile
    private var geoUnavailableNetworkHandle: Long = -1L

    private fun buildPhysicalGeoClient(): OkHttpClient {
        val builder = okHttpClient.newBuilder()
            .connectTimeout(GEO_HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(GEO_HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(GEO_BATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val physicalNet = AndroidNetworkResolver.findActivePhysicalNetwork(context)
        if (physicalNet != null) {
            runCatching { builder.socketFactory(physicalNet.socketFactory) }
        }
        return builder.build()
    }

    override suspend fun resolveCountryCodes(servers: List<ServerNode>): Map<String, String> =
        withContext(Dispatchers.IO) {
            if (servers.isEmpty()) return@withContext emptyMap()

            val currentNetHandle = AndroidNetworkResolver.findActivePhysicalNetwork(context)?.networkHandle ?: -1L
            val now = SystemClock.elapsedRealtime()
            val geoServiceInBackoff = currentNetHandle == geoUnavailableNetworkHandle && now < geoUnavailableUntilMs

            withTimeoutOrNull(GEO_BATCH_TIMEOUT_MS) {
                // 1. Resolve unique hostnames -> IPs via Android's physical network netd (fast cached)
                val uniqueHosts = servers
                    .map { it.address.trim() }
                    .filter { it.isNotEmpty() && !isPrivateOrLocalHost(it) }
                    .distinct()

                val hostToIp = resolveHostsToIps(uniqueHosts)
                val ipsToLookup = hostToIp.values
                    .filter { it.isNotEmpty() && !isPrivateOrLocalIp(it) && !ipCountryCache.containsKey(it) }
                    .distinct()

                // 2. Batch-query GeoIP over HTTPS (skip network call if GeoIP recently failed on this network)
                if (ipsToLookup.isNotEmpty() && !geoServiceInBackoff) {
                    val client = buildPhysicalGeoClient()
                    val chunks = ipsToLookup.chunked(40).take(2)
                    var anySuccess = false
                    coroutineScope {
                        val results = chunks.map { chunk ->
                            async { queryGeoJsBatch(client, chunk) }
                        }.awaitAll()
                        anySuccess = results.any { it }
                    }

                    // Only try per-IP fallback for a tiny list if GeoJS failed and time allows
                    val stillMissing = ipsToLookup.filter { !ipCountryCache.containsKey(it) }.take(4)
                    if (!anySuccess && stillMissing.isNotEmpty()) {
                        anySuccess = queryCountryIsFallback(client, stillMissing)
                    }

                    if (!anySuccess) {
                        // Carrier/ISP is blocking GeoIP endpoints; avoid stalling repeated auto-selects for 60s
                        geoUnavailableNetworkHandle = currentNetHandle
                        geoUnavailableUntilMs = SystemClock.elapsedRealtime() + GEO_UNAVAILABLE_BACKOFF_MS
                    }
                }

                // 3. Build serverId -> verified ISO2 countryCode map
                val result = HashMap<String, String>(servers.size)
                for (server in servers) {
                    val ip = hostToIp[server.address.trim()] ?: continue
                    val country = ipCountryCache[ip] ?: continue
                    if (country.length == 2) {
                        result[server.id] = country
                    }
                }
                result
            } ?: run {
                geoUnavailableNetworkHandle = currentNetHandle
                geoUnavailableUntilMs = SystemClock.elapsedRealtime() + GEO_UNAVAILABLE_BACKOFF_MS
                emptyMap()
            }
        }

    private suspend fun resolveHostsToIps(hosts: List<String>): Map<String, String> = coroutineScope {
        val semaphore = Semaphore(8)
        hosts.map { host ->
            async {
                val ip = if (isIpLiteral(host)) {
                    host
                } else {
                    semaphore.withPermit {
                        withTimeoutOrNull(1200L) {
                            AndroidNetworkResolver.resolvePreferredIp(context, host, preferIpv6 = false)
                        }
                    }
                }
                if (ip != null) host to ip else null
            }
        }.awaitAll().filterNotNull().toMap()
    }

    /**
     * GeoJS HTTPS batch endpoint: https://get.geojs.io/v1/ip/country.json?ip=1.1.1.1,2.2.2.2
     * Single IP returns a JsonObject; multiple IPs return a JsonArray of JsonObjects.
     */
    private fun queryGeoJsBatch(client: OkHttpClient, ips: List<String>): Boolean {
        if (ips.isEmpty()) return false
        return runCatching {
            val joined = ips.joinToString(",")
            val request = Request.Builder()
                .url("https://get.geojs.io/v1/ip/country.json?ip=$joined")
                .header("Accept", "application/json")
                .header("User-Agent", "WaveVPN/1.0")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use false
                val body = response.body?.string()?.trim().orEmpty()
                if (body.isEmpty()) return@use false

                val element = json.parseToJsonElement(body)
                var recorded = false
                when (element) {
                    is JsonArray -> {
                        for (item in element) {
                            val obj = item as? JsonObject ?: continue
                            if (recordGeoJsObject(obj)) recorded = true
                        }
                    }
                    is JsonObject -> recorded = recordGeoJsObject(element)
                    else -> Unit
                }
                recorded
            }
        }.onFailure { err ->
            Timber.d(err, "GeoJS batch lookup failed for %d IPs", ips.size)
        }.getOrDefault(false)
    }

    private fun recordGeoJsObject(obj: JsonObject): Boolean {
        val ip = (obj["ip"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val country = (obj["country"] as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (ip.isNotEmpty() && country.length == 2 && country != "XX" && country != "ZZ") {
            ipCountryCache[ip] = country
            return true
        }
        return false
    }

    private suspend fun queryCountryIsFallback(client: OkHttpClient, ips: List<String>): Boolean = coroutineScope {
        val semaphore = Semaphore(2)
        ips.map { ip ->
            async {
                semaphore.withPermit {
                    withTimeoutOrNull(1600L) {
                        runCatching {
                            val request = Request.Builder()
                                .url("https://api.country.is/$ip")
                                .header("Accept", "application/json")
                                .build()
                            client.newCall(request).execute().use { response ->
                                if (!response.isSuccessful) return@use false
                                val body = response.body?.string()?.trim().orEmpty()
                                val obj = json.parseToJsonElement(body) as? JsonObject ?: return@use false
                                val country = (obj["country"] as? JsonPrimitive)
                                    ?.contentOrNull?.trim()?.uppercase(Locale.ROOT).orEmpty()
                                if (country.length == 2 && country != "XX" && country != "ZZ") {
                                    ipCountryCache[ip] = country
                                    true
                                } else false
                            }
                        }.getOrDefault(false)
                    } ?: false
                }
            }
        }.awaitAll().any { it }
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true // IPv6
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part ->
            val n = part.toIntOrNull()
            n != null && n in 0..255
        }
    }

    private fun isPrivateOrLocalHost(host: String): Boolean {
        val lower = host.lowercase(Locale.ROOT)
        return lower == "localhost" || lower == "0.0.0.0" || lower == "::1" || lower.startsWith("127.")
    }

    private fun isPrivateOrLocalIp(ip: String): Boolean {
        return ip == "0.0.0.0" ||
            ip == "::1" ||
            ip.startsWith("127.") ||
            ip.startsWith("10.") ||
            ip.startsWith("192.168.") ||
            ip.startsWith("169.254.") ||
            ip.startsWith("fc") ||
            ip.startsWith("fd") ||
            ip.startsWith("fe80:")
    }
}
