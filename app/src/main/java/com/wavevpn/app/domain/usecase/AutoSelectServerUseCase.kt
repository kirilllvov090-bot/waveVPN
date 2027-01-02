package com.wavevpn.app.domain.usecase

import com.wavevpn.app.domain.model.CustomAutoSelectGroup
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.VpnProtocol
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Abstraction over server latency & real end-to-end proxy verification:
 * - `measureLatencyMs`: fast reachability probe (TCP connect / quick ping)
 * - `verifyProxyDelayMs`: real end-to-end proxy request through the server (e.g. Xray generate_204)
 *   to guarantee the server actually forwards traffic and is not dead/blocked/expired.
 */
interface ServerPinger {
    val isMobileNetwork: Boolean
        get() = false

    suspend fun measureLatencyMs(server: ServerNode): Long?

    suspend fun verifyProxyDelayMs(server: ServerNode): Long? = measureLatencyMs(server)

    suspend fun verifyProxyConfirmationMs(server: ServerNode): Long? = verifyProxyDelayMs(server)
}

/**
 * Resolves real destination IP geolocation country codes (ISO-2, e.g. "FR", "DE", "NL")
 * keyed by `ServerNode.id`. Used by country auto-select to prioritize servers hosted on real target-country IPs.
 */
interface GeoCountryResolver {
    suspend fun resolveCountryCodes(servers: List<ServerNode>): Map<String, String>
}

object NoOpGeoCountryResolver : GeoCountryResolver {
    override suspend fun resolveCountryCodes(servers: List<ServerNode>): Map<String, String> = emptyMap()
}

sealed interface AutoSelectResult {
    data class Selected(
        val server: ServerNode,
        val testedCount: Int,
        val reachableCount: Int,
        val latencyByServerId: Map<String, Long>
    ) : AutoSelectResult

    data object NoFranceServers : AutoSelectResult
    data class NoCountryServers(val countryCode: String) : AutoSelectResult
    data object NoNonMoscowServers : AutoSelectResult
    data class NoCustomGroupServers(val groupName: String) : AutoSelectResult
    data object NoServersAvailable : AutoSelectResult
    data class AllServersUnreachable(
        val fallbackServer: ServerNode?,
        val testedCount: Int
    ) : AutoSelectResult
}

/**
 * Implements WaveVPN's automatic server selection modes with mobile (4G/5G) & Wi-Fi resilience:
 * 1. Country Auto-Select (FR, NL, DE, and any future country in `AutoSelectCountries.supported`):
 *    prioritizes GeoIP-confirmed target-country IPs, and seamlessly falls back to labeled relay /
 *    whitelist servers when direct foreign IPs are blocked on mobile carriers or GeoIP is unreachable.
 * 2. Auto-Except-Moscow (🌍 Все страны кроме Москвы): excludes Moscow / Russia servers (preserving
 *    explicitly foreign-labeled mobile relay nodes).
 * 3. Fastest Global (⚡ Самый быстрый): checks all non-Moscow servers using fast Stage 1 pre-filtering
 *    and prioritized wave-based Stage 2 real proxy verification so connection starts in seconds.
 */
class AutoSelectServerUseCase(
    private val pinger: ServerPinger,
    private val geoCountryResolver: GeoCountryResolver = NoOpGeoCountryResolver,
    private val maxConcurrency: Int = 8,
    private val verifyConcurrency: Int = 2
) {

    companion object {
        private const val MAX_VERIFY_CANDIDATES_COUNTRY = 18
        private const val MAX_VERIFY_CANDIDATES_GLOBAL = 24
        private const val VERIFY_WAVE_SIZE = 4
        private const val MAX_ACCEPTABLE_PROXY_MS = 5000L
        private const val MAX_ACCEPTABLE_COMPOSITE_MS = 7000L
        private const val MAX_EXTRA_GEO_SCAN = 60
        private const val UNSTABLE_DROP_PENALTY_MS = 10_000L
    }

    private fun normalizeExclusions(names: Set<String>): Set<String> =
        names.asSequence()
            .map { ServerNode.normalizeName(it) }
            .filter { it.isNotBlank() }
            .toSet()

    suspend fun selectBestFranceServer(
        allServers: List<ServerNode>,
        excludeServerIds: Set<String> = emptySet(),
        hardExcludedServerNames: Set<String> = emptySet(),
        onLatencyMeasured: suspend (serverId: String, latencyMs: Long) -> Unit = { _, _ -> }
    ): AutoSelectResult = selectBestForCountry(
        countryCode = "FR",
        allServers = allServers,
        excludeServerIds = excludeServerIds,
        hardExcludedServerNames = hardExcludedServerNames,
        onLatencyMeasured = onLatencyMeasured
    )

    /**
     * Unified, extensible country auto-select engine.
     * Works identically for FR, NL, DE, and any future country added to [AutoSelectCountries.supported]:
     * 1. Strictly filters out any user-configured [hardExcludedServerNames] so excluded nodes are never chosen.
     * 2. Prioritizes servers whose real IP GeoIP confirms [countryCode].
     * 3. If direct GeoIP-confirmed nodes are unreachable on mobile (or all labeled servers are mobile
     *    relay/whitelist bridges whose entry IP is in another country), falls back cleanly to the
     *    country-labeled servers instead of falsely failing with "No servers".
     */
    suspend fun selectBestForCountry(
        countryCode: String,
        allServers: List<ServerNode>,
        excludeServerIds: Set<String> = emptySet(),
        hardExcludedServerNames: Set<String> = emptySet(),
        onLatencyMeasured: suspend (serverId: String, latencyMs: Long) -> Unit = { _, _ -> }
    ): AutoSelectResult {
        val targetCode = countryCode.trim().uppercase()
        val emptyResult: AutoSelectResult = if (targetCode == "FR") {
            AutoSelectResult.NoFranceServers
        } else {
            AutoSelectResult.NoCountryServers(targetCode)
        }

        val normalizedHardExcluded = normalizeExclusions(hardExcludedServerNames)
        val validAll = allServers
            .filter(::isValidServerCandidate)
            .filterNot { it.normalizedName in normalizedHardExcluded }
        if (validAll.isEmpty()) return emptyResult

        val activePool = validAll.filter { it.id !in excludeServerIds }.ifEmpty { validAll }

        // 1. Start with servers labeled for this country, and verify their real IP country via GeoIP
        val labeledForCountry = activePool.filter { it.countryCode.equals(targetCode, ignoreCase = true) }
        val geoById = HashMap<String, String>()

        if (labeledForCountry.isNotEmpty()) {
            geoById.putAll(geoCountryResolver.resolveCountryCodes(labeledForCountry))
        }

        val verifiedLabeled = labeledForCountry.filter { geoById[it.id].equals(targetCode, ignoreCase = true) }

        // 2. Scan additional unlabeled/other candidates ONLY when GeoIP is reachable (or no labeled nodes exist)
        val shouldScanExtra = verifiedLabeled.size < 3 && (geoById.isNotEmpty() || labeledForCountry.isEmpty())
        if (shouldScanExtra) {
            val others = activePool
                .filter { it.id !in geoById && !it.countryCode.equals(targetCode, ignoreCase = true) }
                .take(MAX_EXTRA_GEO_SCAN)
            if (others.isNotEmpty()) {
                geoById.putAll(geoCountryResolver.resolveCountryCodes(others))
            }
        }

        val allVerified = activePool.filter { geoById[it.id].equals(targetCode, ignoreCase = true) }
        val verifiedIds = allVerified.map { it.id }.toSet()
        val labeledRelayFallback = labeledForCountry.filter { it.id !in verifiedIds }

        return when {
            // Priority 1: GeoIP-verified nodes in the target country
            allVerified.isNotEmpty() -> {
                val primaryResult = selectVerifiedFastestFromPool(
                    pool = allVerified,
                    maxVerifyCandidates = MAX_VERIFY_CANDIDATES_COUNTRY,
                    onLatencyMeasured = onLatencyMeasured
                )
                val countryHealthyThresholdMs = if (pinger.isMobileNetwork) 650L else 450L
                val primaryLatency = (primaryResult as? AutoSelectResult.Selected)?.server?.latencyMs
                val primaryIsHealthy = primaryResult is AutoSelectResult.Selected &&
                    primaryLatency != null &&
                    primaryLatency in 1L..countryHealthyThresholdMs

                if (primaryIsHealthy || labeledRelayFallback.isEmpty()) {
                    primaryResult
                } else {
                    // Direct foreign IPs may be blocked or heavily throttled by ISP/carrier DPI;
                    // probe labeled relay/whitelist nodes and prefer them if primary failed OR relay is dramatically faster.
                    val fallbackResult = selectVerifiedFastestFromPool(
                        pool = labeledRelayFallback,
                        maxVerifyCandidates = MAX_VERIFY_CANDIDATES_COUNTRY,
                        onLatencyMeasured = onLatencyMeasured
                    )
                    when {
                        primaryResult !is AutoSelectResult.Selected && fallbackResult is AutoSelectResult.Selected ->
                            fallbackResult
                        primaryResult is AutoSelectResult.Selected && fallbackResult is AutoSelectResult.Selected -> {
                            val pMs = primaryResult.server.latencyMs ?: Long.MAX_VALUE
                            val fMs = fallbackResult.server.latencyMs ?: Long.MAX_VALUE
                            if (fMs <= 420L && fMs + 220L < pMs && fMs * 2L <= pMs) {
                                fallbackResult
                            } else {
                                primaryResult
                            }
                        }
                        else -> primaryResult
                    }
                }
            }

            // Priority 2: Country-labeled nodes (covers offline GeoIP and mobile relay/whitelist bridges)
            labeledForCountry.isNotEmpty() -> {
                selectVerifiedFastestFromPool(
                    pool = labeledForCountry,
                    maxVerifyCandidates = MAX_VERIFY_CANDIDATES_COUNTRY,
                    onLatencyMeasured = onLatencyMeasured
                )
            }

            else -> emptyResult
        }
    }

    suspend fun selectBestExcludingMoscow(
        allServers: List<ServerNode>,
        excludeServerIds: Set<String> = emptySet(),
        hardExcludedServerNames: Set<String> = emptySet(),
        onLatencyMeasured: suspend (serverId: String, latencyMs: Long) -> Unit = { _, _ -> }
    ): AutoSelectResult {
        val normalizedHardExcluded = normalizeExclusions(hardExcludedServerNames)
        val validAll = allServers
            .filter(::isValidServerCandidate)
            .filterNot { it.normalizedName in normalizedHardExcluded }
        if (validAll.isEmpty()) return AutoSelectResult.NoNonMoscowServers

        val activePool = validAll.filter { it.id !in excludeServerIds }.ifEmpty { validAll }
        val nonRuByMeta = activePool.filter { !it.isRussiaOrMoscow }
        if (nonRuByMeta.isEmpty()) return AutoSelectResult.NoNonMoscowServers

        // Only GeoIP-check unlabeled ("UN") nodes so explicitly foreign-labeled mobile relay servers
        // (e.g. "🇩🇪 Белые списки Германия" using a whitelisted bridge entry IP) are never discarded!
        val unlabeledGeoCandidates = nonRuByMeta
            .filter { !it.isRawXrayJson && (it.countryCode.isBlank() || it.countryCode.equals("UN", ignoreCase = true)) }
            .take(MAX_EXTRA_GEO_SCAN)
        val geoById = if (unlabeledGeoCandidates.isNotEmpty()) {
            geoCountryResolver.resolveCountryCodes(unlabeledGeoCandidates)
        } else {
            emptyMap()
        }

        val nonRuPool = nonRuByMeta.filter { node ->
            !geoById[node.id].equals("RU", ignoreCase = true)
        }
        if (nonRuPool.isEmpty()) return AutoSelectResult.NoNonMoscowServers

        return selectVerifiedFastestFromPool(
            pool = nonRuPool,
            maxVerifyCandidates = MAX_VERIFY_CANDIDATES_GLOBAL,
            onLatencyMeasured = onLatencyMeasured
        )
    }

    /**
     * Fastest server across ALL countries, ALWAYS excluding Moscow servers
     * and any user-configured permanent exclusions [hardExcludedServerNames]
     * (while allowing non-Moscow Russian servers and all international countries to participate).
     */
    suspend fun selectBestGlobalServer(
        allServers: List<ServerNode>,
        excludeServerIds: Set<String> = emptySet(),
        hardExcludedServerNames: Set<String> = emptySet(),
        onLatencyMeasured: suspend (serverId: String, latencyMs: Long) -> Unit = { _, _ -> }
    ): AutoSelectResult {
        val normalizedHardExcluded = normalizeExclusions(hardExcludedServerNames)
        val validAll = allServers
            .filter(::isValidServerCandidate)
            .filterNot { it.isMoscow }
            .filterNot { it.normalizedName in normalizedHardExcluded }
        if (validAll.isEmpty()) return AutoSelectResult.NoNonMoscowServers
        val candidates = validAll.filter { it.id !in excludeServerIds }.ifEmpty { validAll }
        return selectVerifiedFastestFromPool(
            pool = candidates,
            maxVerifyCandidates = MAX_VERIFY_CANDIDATES_GLOBAL,
            onLatencyMeasured = onLatencyMeasured
        )
    }

    /**
     * Selects the fastest stable server from a user-defined [CustomAutoSelectGroup],
     * strictly honoring global user exclusions [hardExcludedServerNames].
     * Servers are matched by canonical normalized name so custom groups survive subscription updates.
     */
    suspend fun selectBestFromCustomGroup(
        group: CustomAutoSelectGroup,
        allServers: List<ServerNode>,
        excludeServerIds: Set<String> = emptySet(),
        hardExcludedServerNames: Set<String> = emptySet(),
        onLatencyMeasured: suspend (serverId: String, latencyMs: Long) -> Unit = { _, _ -> }
    ): AutoSelectResult {
        val allowedNames = group.serverNames.map { ServerNode.normalizeName(it) }.filter { it.isNotBlank() }.toSet()
        if (allowedNames.isEmpty()) return AutoSelectResult.NoCustomGroupServers(group.name)

        val normalizedHardExcluded = normalizeExclusions(hardExcludedServerNames)
        val matched = allServers
            .filter(::isValidServerCandidate)
            .filter { it.normalizedName in allowedNames }
            .filterNot { it.normalizedName in normalizedHardExcluded }
        if (matched.isEmpty()) return AutoSelectResult.NoCustomGroupServers(group.name)

        val candidates = matched.filter { it.id !in excludeServerIds }.ifEmpty { matched }
        return selectVerifiedFastestFromPool(
            pool = candidates,
            maxVerifyCandidates = MAX_VERIFY_CANDIDATES_GLOBAL,
            onLatencyMeasured = onLatencyMeasured
        )
    }

    suspend fun selectForMode(
        mode: SelectionMode,
        allServers: List<ServerNode>,
        manualServerId: String?,
        autoCountryCode: String? = null,
        excludeServerIds: Set<String> = emptySet(),
        hardExcludedServerNames: Set<String> = emptySet(),
        customAutoGroup: CustomAutoSelectGroup? = null,
        onLatencyMeasured: suspend (serverId: String, latencyMs: Long) -> Unit = { _, _ -> }
    ): AutoSelectResult = when (mode) {
        SelectionMode.AUTO_FRANCE -> selectBestForCountry(
            countryCode = "FR",
            allServers = allServers,
            excludeServerIds = excludeServerIds,
            hardExcludedServerNames = hardExcludedServerNames,
            onLatencyMeasured = onLatencyMeasured
        )
        SelectionMode.AUTO_COUNTRY -> selectBestForCountry(
            countryCode = autoCountryCode?.takeIf { it.isNotBlank() } ?: "FR",
            allServers = allServers,
            excludeServerIds = excludeServerIds,
            hardExcludedServerNames = hardExcludedServerNames,
            onLatencyMeasured = onLatencyMeasured
        )
        SelectionMode.AUTO_EXCEPT_MOSCOW -> selectBestExcludingMoscow(
            allServers = allServers,
            excludeServerIds = excludeServerIds,
            hardExcludedServerNames = hardExcludedServerNames,
            onLatencyMeasured = onLatencyMeasured
        )
        SelectionMode.AUTO_GLOBAL -> selectBestGlobalServer(
            allServers = allServers,
            excludeServerIds = excludeServerIds,
            hardExcludedServerNames = hardExcludedServerNames,
            onLatencyMeasured = onLatencyMeasured
        )
        SelectionMode.AUTO_CUSTOM -> {
            if (customAutoGroup == null) {
                AutoSelectResult.NoCustomGroupServers("Свой автовыбор")
            } else {
                selectBestFromCustomGroup(
                    group = customAutoGroup,
                    allServers = allServers,
                    excludeServerIds = excludeServerIds,
                    hardExcludedServerNames = hardExcludedServerNames,
                    onLatencyMeasured = onLatencyMeasured
                )
            }
        }
        SelectionMode.MANUAL -> {
            val manual = allServers.firstOrNull { it.id == manualServerId }
            if (manual == null) {
                if (allServers.isEmpty()) AutoSelectResult.NoServersAvailable
                else selectBestGlobalServer(
                    allServers = allServers,
                    excludeServerIds = excludeServerIds,
                    hardExcludedServerNames = hardExcludedServerNames,
                    onLatencyMeasured = onLatencyMeasured
                )
            } else {
                AutoSelectResult.Selected(
                    server = manual,
                    testedCount = 1,
                    reachableCount = 1,
                    latencyByServerId = manual.latencyMs?.let { mapOf(manual.id to it) } ?: emptyMap()
                )
            }
        }
    }

    suspend fun pingAllServers(
        servers: List<ServerNode>,
        onLatencyMeasured: suspend (serverId: String, latencyMs: Long) -> Unit = { _, _ -> }
    ): Map<String, Long> = coroutineScope {
        val stage1Concurrency = if (pinger.isMobileNetwork) {
            minOf(maxConcurrency, 5).coerceAtLeast(1)
        } else {
            maxConcurrency.coerceAtLeast(1)
        }
        val semaphore = Semaphore(stage1Concurrency)
        servers.map { server ->
            async {
                val measured = if (!server.isDnsOnly && !isValidServerCandidate(server)) {
                    null
                } else {
                    semaphore.withPermit {
                        pinger.measureLatencyMs(server)
                    }
                }
                val finalLatency = measured?.takeIf { it > 0L } ?: -1L
                onLatencyMeasured(server.id, finalLatency)
                server.id to finalLatency
            }
        }.awaitAll().toMap()
    }

    private data class ScoredCandidate(
        val server: ServerNode,
        val scoreMs: Long,
        val avgMs: Long,
        val jitterMs: Long,
        val confirmedBothProbes: Boolean,
        val isHealthyStable: Boolean,
        val isVerifiedProxy: Boolean
    )

    /**
     * Interleaves candidates by unique host/IP so Wave 1 and Wave 2 probe genuinely distinct physical
     * servers rather than spending all wave slots on multiple ports/protocols of one overloaded host.
     */
    private fun interleaveByHost(sortedServers: List<ServerNode>): List<ServerNode> {
        if (sortedServers.size <= 2) return sortedServers
        val queues = LinkedHashMap<String, ArrayDeque<ServerNode>>()
        for (srv in sortedServers) {
            val hostKey = if (srv.isRawXrayJson) "raw_${srv.id}" else srv.address.trim().lowercase()
            queues.getOrPut(hostKey) { ArrayDeque() }.addLast(srv)
        }
        val result = ArrayList<ServerNode>(sortedServers.size)
        while (queues.isNotEmpty()) {
            val iter = queues.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                result.add(entry.value.removeFirst())
                if (entry.value.isEmpty()) {
                    iter.remove()
                }
            }
        }
        return result
    }

    /**
     * 2-stage mobile/Wi-Fi resilient verified selection with real stability & anti-lag scoring:
     * - Stage 1: Fast parallel reachability pre-filter + host-interleaved prioritization (demoting
     *   previously failed or very slow nodes so fresh/healthy distinct hosts are probed first).
     * - Stage 2: Multi-wave real end-to-end `verifyProxyDelayMs` followed by independent
     *   `verifyProxyConfirmationMs` on top finalists to verify:
     *   1) Consistent responsiveness (nodes dropping probe 2 never beat 2/2 confirmed nodes),
     *   2) Truly low latency (never stops on mediocre Wave-1 servers when Wave 2+ may hold faster nodes),
     *   3) Low jitter, peak latency, and TCP-to-proxy bloat (filtering overloaded/throttled relays).
     */
    private suspend fun selectVerifiedFastestFromPool(
        pool: List<ServerNode>,
        maxVerifyCandidates: Int,
        onLatencyMeasured: suspend (serverId: String, latencyMs: Long) -> Unit
    ): AutoSelectResult {
        if (pool.isEmpty()) return AutoSelectResult.NoServersAvailable

        // Stage 1: Fast parallel reachability pre-filter
        val fastLatencies = pingAllServers(pool, onLatencyMeasured = { _, _ -> }).toMutableMap()

        // Partition reachable servers: healthy/fresh nodes first, previously failed/very-slow nodes second,
        // and interleave each tier by unique physical host so early waves test diverse servers.
        val rawReachable = pool.filter { (fastLatencies[it.id] ?: -1L) > 0L }
        val healthyTier = rawReachable
            .filter { srv ->
                val prev = srv.latencyMs
                prev == null || (prev in 1L..900L)
            }
            .sortedWith(
                compareBy<ServerNode>(
                    { it.protocol.isWireGuardFamily },
                    { fastLatencies[it.id] ?: Long.MAX_VALUE }
                )
            )
        val demotedTier = rawReachable
            .filter { srv ->
                val prev = srv.latencyMs
                prev != null && (prev <= 0L || prev > 900L)
            }
            .sortedBy { fastLatencies[it.id] ?: Long.MAX_VALUE }

        val fastReachable = interleaveByHost(healthyTier) + interleaveByHost(demotedTier)

        // Always allow UDP-only nodes (Hysteria2/WG) & composite Xray JSON profiles into Stage 2
        val specialExtras = pool
            .filter {
                (it.protocol == VpnProtocol.HYSTERIA2 || it.protocol.isWireGuardFamily || it.isRawXrayJson) &&
                    (fastLatencies[it.id] ?: -1L) <= 0L
            }
            .take(4)

        val candidatesToVerify = buildList {
            addAll(fastReachable.take(maxVerifyCandidates))
            addAll(specialExtras)
            // If mobile carrier dropped raw TCP SYN during Stage 1 burst, still probe top nodes via real Xray core
            if (isEmpty()) {
                addAll(interleaveByHost(pool).take(minOf(8, maxVerifyCandidates)))
            }
        }.distinctBy { it.id }

        if (candidatesToVerify.isEmpty()) {
            for ((id, ms) in fastLatencies) {
                onLatencyMeasured(id, ms)
            }
            return AutoSelectResult.AllServersUnreachable(
                fallbackServer = pool.firstOrNull(),
                testedCount = pool.size
            )
        }

        // Stage 2: Wave-based real end-to-end proxy verification (3 concurrent on cellular, up to 4 on Wi-Fi)
        val stage2Concurrency = if (pinger.isMobileNetwork) {
            minOf(verifyConcurrency, 3).coerceAtLeast(1)
        } else {
            minOf(verifyConcurrency, 4).coerceAtLeast(1)
        }
        val excellentThresholdMs = if (pinger.isMobileNetwork) 260L else 160L
        val goodWaveThresholdMs = if (pinger.isMobileNetwork) 420L else 280L
        val maxHealthyJitterMs = if (pinger.isMobileNetwork) 240L else 200L
        val maxHealthyPeakMs = if (pinger.isMobileNetwork) 1300L else 950L

        val verifiedMap = LinkedHashMap<String, Long>()
        val verifiedWorking = mutableListOf<ServerNode>()
        val confirmedById = LinkedHashMap<String, ScoredCandidate>()
        val waves = candidatesToVerify.chunked(VERIFY_WAVE_SIZE)

        suspend fun confirmFinalists(candidates: List<ServerNode>) {
            val unconfirmed = candidates
                .filter { it.id !in confirmedById }
                .take(4)
            if (unconfirmed.isEmpty()) return

            val newlyScored = coroutineScope {
                val semaphore = Semaphore(stage2Concurrency)
                unconfirmed.map { finalist ->
                    async {
                        val firstMs = finalist.latencyMs ?: MAX_ACCEPTABLE_PROXY_MS
                        val baseTcpMs = fastLatencies[finalist.id]?.takeIf { it > 0L }
                        if (finalist.protocol.isWireGuardFamily) {
                            return@async ScoredCandidate(
                                server = finalist,
                                scoreMs = firstMs,
                                avgMs = firstMs,
                                jitterMs = 0L,
                                confirmedBothProbes = true,
                                isHealthyStable = firstMs <= maxHealthyPeakMs,
                                isVerifiedProxy = false
                            )
                        }
                        val maxAcceptableMs = if (finalist.isRawXrayJson) {
                            MAX_ACCEPTABLE_COMPOSITE_MS
                        } else {
                            MAX_ACCEPTABLE_PROXY_MS
                        }
                        val secondMs = semaphore.withPermit {
                            pinger.verifyProxyConfirmationMs(finalist)
                        }?.takeIf { it in 1L..maxAcceptableMs }

                        if (secondMs != null) {
                            val avgMs = ((firstMs + secondMs) / 2L).coerceAtLeast(1L)
                            val peakMs = maxOf(firstMs, secondMs)
                            val jitterMs = kotlin.math.abs(firstMs - secondMs)

                            // Penalize jitter (spiky/unstable servers), high peak latency, and severe TCP-to-proxy bloat
                            val jitterPenalty = (jitterMs * 2L) +
                                if (jitterMs > maxHealthyJitterMs) jitterMs else 0L
                            val tailPenalty = if (peakMs > goodWaveThresholdMs) {
                                (peakMs - goodWaveThresholdMs) / 2L
                            } else {
                                0L
                            }
                            val bloatPenalty = if (
                                baseTcpMs != null &&
                                avgMs > baseTcpMs * 4L &&
                                (avgMs - baseTcpMs) > 300L
                            ) {
                                (avgMs - baseTcpMs) / 2L
                            } else {
                                0L
                            }
                            val stabilityScore = avgMs + jitterPenalty + tailPenalty + bloatPenalty
                            val healthyStable = jitterMs <= maxHealthyJitterMs && peakMs <= maxHealthyPeakMs
                            verifiedMap[finalist.id] = avgMs
                            ScoredCandidate(
                                server = finalist.copy(latencyMs = avgMs),
                                scoreMs = stabilityScore,
                                avgMs = avgMs,
                                jitterMs = jitterMs,
                                confirmedBothProbes = true,
                                isHealthyStable = healthyStable,
                                isVerifiedProxy = true
                            )
                        } else {
                            // Dropped the confirmation probe -> flaky/packet-loss server, heavily penalize
                            ScoredCandidate(
                                server = finalist,
                                scoreMs = firstMs + UNSTABLE_DROP_PENALTY_MS,
                                avgMs = firstMs,
                                jitterMs = UNSTABLE_DROP_PENALTY_MS,
                                confirmedBothProbes = false,
                                isHealthyStable = false,
                                isVerifiedProxy = true
                            )
                        }
                    }
                }.awaitAll()
            }
            for (scored in newlyScored) {
                confirmedById[scored.server.id] = scored
            }
        }

        for ((waveIndex, wave) in waves.withIndex()) {
            currentCoroutineContext().ensureActive()
            val waveResults = coroutineScope {
                val semaphore = Semaphore(stage2Concurrency)
                wave.map { server ->
                    async {
                        val maxAcceptableMs = if (server.isRawXrayJson) {
                            MAX_ACCEPTABLE_COMPOSITE_MS
                        } else {
                            MAX_ACCEPTABLE_PROXY_MS
                        }
                        val realMs = semaphore.withPermit {
                            pinger.verifyProxyDelayMs(server)
                        }?.takeIf { it in 1L..maxAcceptableMs }
                        server to (realMs ?: -1L)
                    }
                }.awaitAll()
            }

            for ((node, ms) in waveResults) {
                verifiedMap[node.id] = ms
                if (ms > 0L) {
                    verifiedWorking.add(node.copy(latencyMs = ms))
                }
            }

            val hasMoreWaves = waveIndex < waves.lastIndex
            val bestSoFar = verifiedWorking.minOfOrNull { it.latencyMs ?: Long.MAX_VALUE } ?: Long.MAX_VALUE
            val goodCount = verifiedWorking.count { (it.latencyMs ?: Long.MAX_VALUE) <= goodWaveThresholdMs }

            // Wave 1 only triggers early confirmation if an elite low-latency server was found;
            // Wave 2+ confirms once we have at least 2 good servers or reached the last wave.
            val readyToConfirm = when {
                !hasMoreWaves -> true
                waveIndex == 0 -> bestSoFar <= excellentThresholdMs
                else -> goodCount >= 2 || bestSoFar <= goodWaveThresholdMs
            }

            if (readyToConfirm && verifiedWorking.isNotEmpty()) {
                val topFinalists = verifiedWorking
                    .sortedBy { it.latencyMs ?: Long.MAX_VALUE }
                    .take(4)
                confirmFinalists(topFinalists)

                val confirmedStable = confirmedById.values.filter { it.confirmedBothProbes && it.isHealthyStable }
                val hasEliteWinner = confirmedStable.any {
                    it.isVerifiedProxy && it.avgMs <= excellentThresholdMs && it.jitterMs <= 90L
                }
                val hasGoodAfterMultipleWaves = waveIndex >= 1 && confirmedStable.any {
                    it.avgMs <= goodWaveThresholdMs
                }
                if (hasEliteWinner || hasGoodAfterMultipleWaves || !hasMoreWaves) {
                    break
                }
            }
        }

        // Ensure top finalists are always confirmed before picking the winner
        if (verifiedWorking.isNotEmpty()) {
            val topFinalists = verifiedWorking
                .sortedBy { it.latencyMs ?: Long.MAX_VALUE }
                .take(4)
            confirmFinalists(topFinalists)
        }

        // Merge verified latencies (failed real verification overwrites fake-fast TCP latency with -1L!)
        for ((id, verifiedMs) in verifiedMap) {
            fastLatencies[id] = verifiedMs
        }
        for ((id, ms) in fastLatencies) {
            onLatencyMeasured(id, ms)
        }

        // Strongly prefer servers that passed BOTH probes cleanly over flaky 1/2 servers
        val scoredList = confirmedById.values.toList()
        val bothPassed = scoredList.filter { it.confirmedBothProbes }
        val poolForWinner = bothPassed.ifEmpty { scoredList }
        val bestWinner = poolForWinner.minByOrNull { it.scoreMs }?.server

        return if (bestWinner != null) {
            AutoSelectResult.Selected(
                server = bestWinner,
                testedCount = pool.size,
                reachableCount = verifiedWorking.size,
                latencyByServerId = fastLatencies
            )
        } else {
            AutoSelectResult.AllServersUnreachable(
                fallbackServer = fastReachable.firstOrNull() ?: pool.firstOrNull(),
                testedCount = pool.size
            )
        }
    }

    internal fun isValidServerCandidate(server: ServerNode): Boolean {
        if (server.isDnsOnly) return false
        if (server.isRawXrayJson) return true
        val host = server.address.trim().lowercase()
        if (host.isEmpty() || server.port !in 1..65535) return false
        if (host == "0.0.0.0" ||
            host == "127.0.0.1" ||
            host == "::1" ||
            host == "localhost" ||
            host == "example.com" ||
            host.startsWith("127.")
        ) {
            return false
        }
        return true
    }
}
