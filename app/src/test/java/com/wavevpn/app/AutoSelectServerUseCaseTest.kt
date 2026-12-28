package com.wavevpn.app

import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.VpnProtocol
import com.wavevpn.app.domain.usecase.AutoSelectResult
import com.wavevpn.app.domain.usecase.AutoSelectServerUseCase
import com.wavevpn.app.domain.usecase.ServerPinger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSelectServerUseCaseTest {

    private fun server(id: String, name: String, countryCode: String): ServerNode = ServerNode(
        id = id,
        subscriptionId = "sub",
        name = name,
        protocol = VpnProtocol.VLESS,
        address = "$id.example.com",
        port = 443,
        countryCode = countryCode,
        flagEmoji = if (countryCode == "FR") "\uD83C\uDDEB\uD83C\uDDF7" else "\uD83C\uDDE9\uD83C\uDDEA",
        rawUri = "vless://uuid@$id.example.com:443#$name"
    )

    @Test
    fun `auto France selects fastest reachable French server and ignores faster non-FR servers`() = runTest {
        val latencies = mapOf(
            "de-fast" to 15L,
            "fr-slow" to 120L,
            "fr-fast" to 42L,
            "fr-dead" to null
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            }
        )

        val servers = listOf(
            server("de-fast", "🇩🇪 Frankfurt", "DE"),
            server("fr-slow", "🇫🇷 Marseille", "FR"),
            server("fr-fast", "🇫🇷 Paris Reality", "FR"),
            server("fr-dead", "🇫🇷 Lyon Offline", "FR")
        )

        val result = useCase.selectBestFranceServer(servers)
        assertTrue(result is AutoSelectResult.Selected)
        val selected = result as AutoSelectResult.Selected
        assertEquals("fr-fast", selected.server.id)
        assertEquals(42L, selected.server.latencyMs)
        assertEquals(3, selected.testedCount)
        assertEquals(2, selected.reachableCount)
    }

    @Test
    fun `auto France returns NoFranceServers gracefully when no French nodes exist`() = runTest {
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long = 20L
            }
        )

        val servers = listOf(
            server("de-1", "🇩🇪 Frankfurt", "DE"),
            server("nl-1", "🇳🇱 Amsterdam", "NL")
        )

        val result = useCase.selectForMode(SelectionMode.AUTO_FRANCE, servers, manualServerId = null)
        assertEquals(AutoSelectResult.NoFranceServers, result)
    }

    @Test
    fun `auto Global picks fastest node and supports failover exclusions`() = runTest {
        val latencies = mapOf(
            "fi-1" to 28L,
            "de-1" to 45L,
            "us-1" to 155L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            }
        )

        val servers = listOf(
            server("fi-1", "🇫🇮 Helsinki", "FI"),
            server("de-1", "🇩🇪 Frankfurt", "DE"),
            server("us-1", "🇺🇸 New York", "US")
        )

        // Initial selection picks fi-1 (28ms)
        val first = useCase.selectBestGlobalServer(servers) as AutoSelectResult.Selected
        assertEquals("fi-1", first.server.id)

        // Failover excludes fi-1 and seamlessly picks de-1 (45ms)
        val failover = useCase.selectBestGlobalServer(
            allServers = servers,
            excludeServerIds = setOf("fi-1")
        ) as AutoSelectResult.Selected
        assertEquals("de-1", failover.server.id)
    }

    @Test
    fun `returns AllServersUnreachable with fallback when every ping fails`() = runTest {
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = null
            }
        )

        val servers = listOf(
            server("fr-1", "🇫🇷 Paris", "FR"),
            server("fr-2", "🇫🇷 Lyon", "FR")
        )

        val result = useCase.selectBestFranceServer(servers)
        assertTrue(result is AutoSelectResult.AllServersUnreachable)
        val unreachable = result as AutoSelectResult.AllServersUnreachable
        assertEquals("fr-1", unreachable.fallbackServer?.id)
        assertEquals(2, unreachable.testedCount)
    }

    @Test
    fun `auto France strictly uses real GeoIP France servers and skips mislabeled non-FR IPs`() = runTest {
        val latencies = mapOf(
            "fake-fr" to 18L,
            "real-fr-unlabeled" to 55L,
            "real-fr-labeled" to 90L
        )
        val geoMap = mapOf(
            "fake-fr" to "DE", // Labeled France in name, actually German IP!
            "real-fr-unlabeled" to "FR", // Real French IP without FR label
            "real-fr-labeled" to "FR"
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            },
            geoCountryResolver = object : com.wavevpn.app.domain.usecase.GeoCountryResolver {
                override suspend fun resolveCountryCodes(servers: List<ServerNode>): Map<String, String> =
                    servers.mapNotNull { s -> geoMap[s.id]?.let { s.id to it } }.toMap()
            }
        )

        val servers = listOf(
            server("fake-fr", "🇫🇷 Fake France", "FR"),
            server("real-fr-unlabeled", "🌐 Node 42", "UN"),
            server("real-fr-labeled", "🇫🇷 Paris 2", "FR")
        )

        val result = useCase.selectBestFranceServer(servers)
        assertTrue(result is AutoSelectResult.Selected)
        val selected = result as AutoSelectResult.Selected
        assertEquals("real-fr-unlabeled", selected.server.id)
        assertEquals(55L, selected.server.latencyMs)
    }

    @Test
    fun `auto France falls back to labeled mobile relay servers when direct FR GeoIP nodes are blocked or absent`() = runTest {
        val latencies = mapOf(
            "direct-fr-blocked" to null,
            "relay-fr-working" to 65L
        )
        val geoMap = mapOf(
            "direct-fr-blocked" to "FR", // Direct FR IP blocked on mobile carrier
            "relay-fr-working" to "RU"   // Whitelist/relay bridge IP forwarding to France exit
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override val isMobileNetwork: Boolean = true
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            },
            geoCountryResolver = object : com.wavevpn.app.domain.usecase.GeoCountryResolver {
                override suspend fun resolveCountryCodes(servers: List<ServerNode>): Map<String, String> =
                    servers.mapNotNull { s -> geoMap[s.id]?.let { s.id to it } }.toMap()
            }
        )

        val servers = listOf(
            server("direct-fr-blocked", "🇫🇷 Direct Paris", "FR"),
            server("relay-fr-working", "🇫🇷 Белые списки Франция", "FR")
        )
        val result = useCase.selectBestFranceServer(servers)
        assertTrue(result is AutoSelectResult.Selected)
        val selected = result as AutoSelectResult.Selected
        assertEquals("relay-fr-working", selected.server.id)
        assertEquals(65L, selected.server.latencyMs)
    }

    @Test
    fun `wave-based auto-select early-exits on Wave 1 and advances to Wave 2 when Wave 1 fails`() = runTest {
        val verifiedCalls = mutableListOf<String>()
        val tcpLatencies = mapOf(
            "n1" to 10L, "n2" to 20L, "n3" to 30L, "n4" to 40L,
            "n5" to 50L, "n6" to 60L
        )
        val proxyLatencies = mapOf(
            "n1" to null, "n2" to null, "n3" to null, "n4" to null, // Wave 1 blocked on mobile
            "n5" to 140L, "n6" to 95L                               // Wave 2 working!
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override val isMobileNetwork: Boolean = true
                override suspend fun measureLatencyMs(server: ServerNode): Long? = tcpLatencies[server.id]
                override suspend fun verifyProxyDelayMs(server: ServerNode): Long? {
                    verifiedCalls.add(server.id)
                    return proxyLatencies[server.id]
                }
            }
        )

        val servers = (1..6).map { i -> server("n$i", "🇩🇪 Node $i", "DE") }
        val result = useCase.selectBestGlobalServer(servers)
        assertTrue(result is AutoSelectResult.Selected)
        val selected = result as AutoSelectResult.Selected
        assertEquals("n6", selected.server.id)
        assertEquals(95L, selected.server.latencyMs)
        // 6 initial probes (Wave 1 + Wave 2) + 2 anti-lag stability confirmation probes for n5 & n6
        assertEquals(8, verifiedCalls.size)
    }

    @Test
    fun `auto select rejects broken servers that pass TCP but fail real proxy verification and skips placeholders`() = runTest {
        val tcpLatencies = mapOf(
            "info-placeholder" to 1L,
            "broken-fast-tcp" to 12L,
            "working-node" to 64L
        )
        val realProxyLatencies = mapOf(
            "broken-fast-tcp" to null, // Accepts TCP SYN-ACK but drops real proxy traffic!
            "working-node" to 85L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = tcpLatencies[server.id]
                override suspend fun verifyProxyDelayMs(server: ServerNode): Long? = realProxyLatencies[server.id]
            }
        )

        val servers = listOf(
            server("info-placeholder", "📅 Подписка активна", "UN").copy(address = "0.0.0.0"),
            server("broken-fast-tcp", "🇩🇪 Broken Fast", "DE"),
            server("working-node", "🇳🇱 Working Node", "NL")
        )

        val result = useCase.selectBestGlobalServer(servers)
        assertTrue(result is AutoSelectResult.Selected)
        val selected = result as AutoSelectResult.Selected
        assertEquals("working-node", selected.server.id)
        assertEquals(85L, selected.server.latencyMs)
        assertEquals(-1L, selected.latencyByServerId["broken-fast-tcp"])
    }

    @Test
    fun `country detector respects explicit non-FR flag even when Reality SNI ends with fr`() {
        val match = com.wavevpn.app.domain.parser.CountryDetector.detect(
            name = "🇩🇪 Germany Reality",
            host = "185.10.20.30",
            sni = "www.orange.fr"
        )
        assertEquals("DE", match.code)
        assertEquals(
            false,
            com.wavevpn.app.domain.parser.CountryDetector.isFranceServer(
                name = "🇩🇪 Germany Reality",
                host = "185.10.20.30",
                sni = "www.orange.fr"
            )
        )
    }

    @Test
    fun `auto except Moscow skips Moscow, Russia, and GeoIP-RU servers and picks fastest foreign server`() = runTest {
        val latencies = mapOf(
            "ru-moscow" to 8L,
            "ru-hidden" to 12L,
            "de-fast" to 48L,
            "nl-slow" to 80L
        )
        val geoMap = mapOf(
            "ru-hidden" to "RU",
            "de-fast" to "DE",
            "nl-slow" to "NL"
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            },
            geoCountryResolver = object : com.wavevpn.app.domain.usecase.GeoCountryResolver {
                override suspend fun resolveCountryCodes(servers: List<ServerNode>): Map<String, String> =
                    servers.mapNotNull { s -> geoMap[s.id]?.let { s.id to it } }.toMap()
            }
        )

        val servers = listOf(
            server("ru-moscow", "🇷🇺 Москва Быстрый", "RU"),
            server("ru-hidden", "🌐 Fast Relay 01", "UN"),
            server("de-fast", "🇩🇪 Frankfurt", "DE"),
            server("nl-slow", "🇳🇱 Amsterdam", "NL")
        )

        val result = useCase.selectForMode(
            mode = SelectionMode.AUTO_EXCEPT_MOSCOW,
            allServers = servers,
            manualServerId = null
        )
        assertTrue(result is AutoSelectResult.Selected)
        val selected = result as AutoSelectResult.Selected
        assertEquals("de-fast", selected.server.id)
        assertEquals(48L, selected.server.latencyMs)
    }

    @Test
    fun `auto except Moscow returns NoNonMoscowServers when only Moscow or Russia servers exist`() = runTest {
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long = 10L
            }
        )

        val servers = listOf(
            server("msk-1", "🇷🇺 Москва 1", "RU"),
            server("msk-2", "Moscow MSK-02", "UN")
        )

        val result = useCase.selectForMode(
            mode = SelectionMode.AUTO_EXCEPT_MOSCOW,
            allServers = servers,
            manualServerId = null
        )
        assertEquals(AutoSelectResult.NoNonMoscowServers, result)
    }

    @Test
    fun `fastest global auto-select always skips Moscow but allows non-Moscow Russian servers`() = runTest {
        val latencies = mapOf(
            "ru-msk-1" to 4L,
            "ru-msk-host" to 6L,
            "ru-spb" to 19L,
            "de-1" to 48L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            }
        )

        val servers = listOf(
            server("ru-msk-1", "🇷🇺 Москва MSK-01", "RU"),
            server("ru-msk-host", "🇷🇺 Fast Node", "RU").copy(address = "msk01.example.com"),
            server("ru-spb", "🇷🇺 Санкт-Петербург SPB-1", "RU"),
            server("de-1", "🇩🇪 Frankfurt", "DE")
        )

        val result = useCase.selectBestGlobalServer(servers)
        assertTrue(result is AutoSelectResult.Selected)
        val selected = result as AutoSelectResult.Selected
        assertEquals("ru-spb", selected.server.id)
        assertEquals(19L, selected.server.latencyMs)
    }

    @Test
    fun `extensible country auto-select works for NL, DE, and future countries and safely reports missing countries`() = runTest {
        val latencies = mapOf(
            "nl-slow" to 74L,
            "nl-fast" to 29L,
            "de-1" to 38L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            }
        )

        val servers = listOf(
            server("nl-slow", "🇳🇱 Rotterdam", "NL"),
            server("nl-fast", "🇳🇱 Amsterdam", "NL"),
            server("de-1", "🇩🇪 Frankfurt", "DE")
        )

        val nlResult = useCase.selectForMode(
            mode = SelectionMode.AUTO_COUNTRY,
            allServers = servers,
            manualServerId = null,
            autoCountryCode = "NL"
        )
        assertTrue(nlResult is AutoSelectResult.Selected)
        assertEquals("nl-fast", (nlResult as AutoSelectResult.Selected).server.id)

        val deResult = useCase.selectBestForCountry("DE", servers)
        assertTrue(deResult is AutoSelectResult.Selected)
        assertEquals("de-1", (deResult as AutoSelectResult.Selected).server.id)

        // Future country (e.g., Poland) with 0 servers fails safely without crashing
        val plResult = useCase.selectForMode(
            mode = SelectionMode.AUTO_COUNTRY,
            allServers = servers,
            manualServerId = null,
            autoCountryCode = "PL"
        )
        assertEquals(AutoSelectResult.NoCountryServers("PL"), plResult)
    }

    @Test
    fun `anti-lag stability check prefers steady low-jitter server over spiky server for gaming`() = runTest {
        val probeCounts = mutableMapOf<String, Int>()
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long = when (server.id) {
                    "spiky-node" -> 40L
                    "steady-node" -> 55L
                    else -> 80L
                }

                override suspend fun verifyProxyDelayMs(server: ServerNode): Long? {
                    val count = (probeCounts[server.id] ?: 0) + 1
                    probeCounts[server.id] = count
                    return when (server.id) {
                        // Fast on first probe, then lags badly on second probe (high jitter)
                        "spiky-node" -> if (count == 1) 70L else 460L
                        // Slightly slower first probe, rock-steady on second probe
                        "steady-node" -> if (count == 1) 105L else 109L
                        else -> null
                    }
                }
            }
        )

        val servers = listOf(
            server("spiky-node", "🇩🇪 Frankfurt Spiky", "DE"),
            server("steady-node", "🇩🇪 Frankfurt Steady", "DE")
        )

        val result = useCase.selectBestGlobalServer(servers)
        assertTrue(result is AutoSelectResult.Selected)
        val selected = result as AutoSelectResult.Selected
        assertEquals("steady-node", selected.server.id)
    }

    @Test
    fun `non-Moscow auto-select strictly excludes user-configured servers and never switches to them`() = runTest {
        val latencies = mapOf(
            "ru-msk" to 5L,
            "de-excluded" to 15L,
            "nl-allowed" to 42L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            }
        )
        val servers = listOf(
            server("ru-msk", "🇷🇺 Москва 1", "RU"),
            server("de-excluded", "🇩🇪 Frankfurt Fast", "DE"),
            server("nl-allowed", "🇳🇱 Amsterdam", "NL")
        )
        val excluded = setOf(ServerNode.normalizeName("🇩🇪 Frankfurt Fast"))

        val globalResult = useCase.selectForMode(
            mode = SelectionMode.AUTO_GLOBAL,
            allServers = servers,
            manualServerId = null,
            hardExcludedServerNames = excluded
        )
        assertTrue(globalResult is AutoSelectResult.Selected)
        assertEquals("nl-allowed", (globalResult as AutoSelectResult.Selected).server.id)

        // If ALL non-Moscow servers are excluded, it must NEVER fall back to an excluded server
        val allExcluded = setOf(
            ServerNode.normalizeName("🇩🇪 Frankfurt Fast"),
            ServerNode.normalizeName("🇳🇱 Amsterdam")
        )
        val emptyResult = useCase.selectForMode(
            mode = SelectionMode.AUTO_GLOBAL,
            allServers = servers,
            manualServerId = null,
            hardExcludedServerNames = allExcluded
        )
        assertEquals(AutoSelectResult.NoNonMoscowServers, emptyResult)
    }

    @Test
    fun `custom auto-select group picks fastest server only from user-selected servers by name`() = runTest {
        val latencies = mapOf(
            "fi-outside" to 10L,
            "de-custom-slow" to 65L,
            "nl-custom-fast" to 28L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            }
        )
        val servers = listOf(
            server("fi-outside", "🇫🇮 Helsinki", "FI"),
            server("de-custom-slow", "🇩🇪 Frankfurt", "DE"),
            server("nl-custom-fast", "🇳🇱 Amsterdam", "NL")
        )
        val customGroup = com.wavevpn.app.domain.model.CustomAutoSelectGroup(
            id = "gaming-1",
            name = "Игры",
            serverNames = listOf(
                ServerNode.normalizeName("🇩🇪 Frankfurt"),
                ServerNode.normalizeName("🇳🇱 Amsterdam")
            )
        )

        val result = useCase.selectForMode(
            mode = SelectionMode.AUTO_CUSTOM,
            allServers = servers,
            manualServerId = null,
            customAutoGroup = customGroup
        )
        assertTrue(result is AutoSelectResult.Selected)
        assertEquals("nl-custom-fast", (result as AutoSelectResult.Selected).server.id)

        // Missing servers in custom group returns NoCustomGroupServers safely
        val emptyGroup = customGroup.copy(serverNames = listOf("non-existent-server"))
        val missingResult = useCase.selectForMode(
            mode = SelectionMode.AUTO_CUSTOM,
            allServers = servers,
            manualServerId = null,
            customAutoGroup = emptyGroup
        )
        assertEquals(AutoSelectResult.NoCustomGroupServers("Игры"), missingResult)
    }

    @Test
    fun `exclusions from settings are strictly enforced in country, France, and custom auto-select modes`() = runTest {
        val latencies = mapOf(
            "nl-bad" to 12L,
            "nl-good" to 45L,
            "fr-bad" to 15L,
            "fr-good" to 52L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            }
        )
        val servers = listOf(
            server("nl-bad", "🇳🇱 Amsterdam Bad", "NL"),
            server("nl-good", "🇳🇱 Rotterdam Good", "NL"),
            server("fr-bad", "🇫🇷 Paris Bad", "FR"),
            server("fr-good", "🇫🇷 Marseille Good", "FR")
        )
        val excluded = setOf(
            ServerNode.normalizeName("🇳🇱 Amsterdam Bad"),
            ServerNode.normalizeName("🇫🇷 Paris Bad")
        )

        // Country auto-select (NL) skips excluded nl-bad and connects to nl-good
        val nlResult = useCase.selectForMode(
            mode = SelectionMode.AUTO_COUNTRY,
            allServers = servers,
            manualServerId = null,
            autoCountryCode = "NL",
            hardExcludedServerNames = excluded
        )
        assertTrue(nlResult is AutoSelectResult.Selected)
        assertEquals("nl-good", (nlResult as AutoSelectResult.Selected).server.id)

        // France auto-select skips excluded fr-bad and connects to fr-good
        val frResult = useCase.selectForMode(
            mode = SelectionMode.AUTO_FRANCE,
            allServers = servers,
            manualServerId = null,
            hardExcludedServerNames = excluded
        )
        assertTrue(frResult is AutoSelectResult.Selected)
        assertEquals("fr-good", (frResult as AutoSelectResult.Selected).server.id)

        // Custom auto-select group also honors global exclusions
        val customGroup = com.wavevpn.app.domain.model.CustomAutoSelectGroup(
            id = "mix-1",
            name = "Европа",
            serverNames = listOf("🇳🇱 Amsterdam Bad", "🇫🇷 Marseille Good")
        )
        val customResult = useCase.selectForMode(
            mode = SelectionMode.AUTO_CUSTOM,
            allServers = servers,
            manualServerId = null,
            hardExcludedServerNames = excluded,
            customAutoGroup = customGroup
        )
        assertTrue(customResult is AutoSelectResult.Selected)
        assertEquals("fr-good", (customResult as AutoSelectResult.Selected).server.id)

        // When ALL NL servers are excluded, never fall back to an excluded NL server
        val allNlExcluded = setOf("🇳🇱 Amsterdam Bad", "🇳🇱 Rotterdam Good")
        val nlEmpty = useCase.selectForMode(
            mode = SelectionMode.AUTO_COUNTRY,
            allServers = servers,
            manualServerId = null,
            autoCountryCode = "NL",
            hardExcludedServerNames = allNlExcluded
        )
        assertEquals(AutoSelectResult.NoCountryServers("NL"), nlEmpty)
    }

    @Test
    fun `auto-select rejects flaky Wave 1 server that drops confirmation probe and advances to stable Wave 2 node`() = runTest {
        val probeCounts = mutableMapOf<String, Int>()
        val tcpLatencies = mapOf(
            "w1-flaky-1" to 15L,
            "w1-flaky-2" to 20L,
            "w1-dead-3" to 25L,
            "w1-dead-4" to 30L,
            "w2-stable" to 60L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = tcpLatencies[server.id]
                override suspend fun verifyProxyDelayMs(server: ServerNode): Long? {
                    val count = (probeCounts[server.id] ?: 0) + 1
                    probeCounts[server.id] = count
                    return when (server.id) {
                        // Passes first probe quickly, then drops confirmation probe (packet loss / unstable)
                        "w1-flaky-1" -> if (count == 1) 95L else null
                        // Passes first probe, then spikes massively on confirmation probe (lagging)
                        "w1-flaky-2" -> if (count == 1) 120L else 1850L
                        // Dead on real proxy
                        "w1-dead-3", "w1-dead-4" -> null
                        // Wave 2: slightly higher base TCP ping, rock-solid on both real proxy probes
                        "w2-stable" -> if (count == 1) 145L else 150L
                        else -> null
                    }
                }
            }
        )

        val servers = listOf(
            server("w1-flaky-1", "🇳🇱 NL Flaky Drop", "NL"),
            server("w1-flaky-2", "🇳🇱 NL Flaky Spike", "NL"),
            server("w1-dead-3", "🇳🇱 NL Dead 3", "NL"),
            server("w1-dead-4", "🇳🇱 NL Dead 4", "NL"),
            server("w2-stable", "🇳🇱 NL Stable Wave2", "NL")
        )

        val result = useCase.selectBestForCountry("NL", servers)
        assertTrue(result is AutoSelectResult.Selected)
        assertEquals("w2-stable", (result as AutoSelectResult.Selected).server.id)
    }

    @Test
    fun `auto-select penalizes overloaded server with fast TCP ping but bloated real proxy delay`() = runTest {
        val tcpLatencies = mapOf(
            "bloated-relay" to 18L,
            "healthy-direct" to 85L
        )
        val proxyLatencies = mapOf(
            "bloated-relay" to 920L,
            "healthy-direct" to 170L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = tcpLatencies[server.id]
                override suspend fun verifyProxyDelayMs(server: ServerNode): Long? = proxyLatencies[server.id]
            }
        )
        val servers = listOf(
            server("bloated-relay", "🇳🇱 Bloated Relay", "NL"),
            server("healthy-direct", "🇳🇱 Healthy Direct", "NL")
        )

        val result = useCase.selectBestForCountry("NL", servers)
        assertTrue(result is AutoSelectResult.Selected)
        assertEquals("healthy-direct", (result as AutoSelectResult.Selected).server.id)
    }

    @Test
    fun `auto-select does not stop prematurely on mediocre Wave 1 servers and discovers elite Wave 2 server`() = runTest {
        val tcpLatencies = mapOf(
            "w1-a" to 20L, "w1-b" to 25L, "w1-c" to 30L, "w1-d" to 35L,
            "w2-elite" to 65L
        )
        val proxyLatencies = mapOf(
            "w1-a" to 330L, "w1-b" to 380L, "w1-c" to 420L, "w1-d" to 460L,
            "w2-elite" to 92L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = tcpLatencies[server.id]
                override suspend fun verifyProxyDelayMs(server: ServerNode): Long? = proxyLatencies[server.id]
            }
        )
        val servers = listOf(
            server("w1-a", "🇫🇮 Helsinki Mediocre 1", "FI"),
            server("w1-b", "🇫🇮 Helsinki Mediocre 2", "FI"),
            server("w1-c", "🇫🇮 Helsinki Mediocre 3", "FI"),
            server("w1-d", "🇫🇮 Helsinki Mediocre 4", "FI"),
            server("w2-elite", "🇫🇮 Helsinki Elite", "FI")
        )

        val result = useCase.selectBestForCountry("FI", servers)
        assertTrue(result is AutoSelectResult.Selected)
        assertEquals("w2-elite", (result as AutoSelectResult.Selected).server.id)
    }

    @Test
    fun `host interleaving probes distinct physical servers in Wave 1 instead of duplicate configs on one slow host`() = runTest {
        val verifyOrder = mutableListOf<String>()
        val servers = listOf(
            server("dup-1", "🇵🇱 Warsaw Port 443", "PL").copy(address = "shared-slow.example.com"),
            server("dup-2", "🇵🇱 Warsaw Port 8443", "PL").copy(address = "shared-slow.example.com"),
            server("dup-3", "🇵🇱 Warsaw Port 2053", "PL").copy(address = "shared-slow.example.com"),
            server("dup-4", "🇵🇱 Warsaw Port 2083", "PL").copy(address = "shared-slow.example.com"),
            server("distinct-fast", "🇵🇱 Warsaw Dedicated", "PL").copy(address = "dedicated-fast.example.com")
        )
        val tcpLatencies = mapOf(
            "dup-1" to 20L, "dup-2" to 21L, "dup-3" to 22L, "dup-4" to 23L,
            "distinct-fast" to 55L
        )
        val proxyLatencies = mapOf(
            "dup-1" to 520L, "dup-2" to 540L, "dup-3" to 560L, "dup-4" to 580L,
            "distinct-fast" to 85L
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = tcpLatencies[server.id]
                override suspend fun verifyProxyDelayMs(server: ServerNode): Long? {
                    synchronized(verifyOrder) { verifyOrder.add(server.id) }
                    return proxyLatencies[server.id]
                }
            }
        )

        val result = useCase.selectBestForCountry("PL", servers)
        assertTrue(result is AutoSelectResult.Selected)
        assertEquals("distinct-fast", (result as AutoSelectResult.Selected).server.id)
        // distinct-fast must be included in Wave 1 (first 4 probed) thanks to host interleaving!
        assertTrue(verifyOrder.take(4).contains("distinct-fast"))
    }

    @Test
    fun `country auto-select rescues quality via labeled relay when direct GeoIP node is severely throttled`() = runTest {
        val latencies = mapOf(
            "ee-direct-throttled" to 1350L,
            "ee-relay-fast" to 110L
        )
        val geoMap = mapOf(
            "ee-direct-throttled" to "EE",
            "ee-relay-fast" to "DE"
        )
        val useCase = AutoSelectServerUseCase(
            pinger = object : ServerPinger {
                override suspend fun measureLatencyMs(server: ServerNode): Long? = latencies[server.id]
            },
            geoCountryResolver = object : com.wavevpn.app.domain.usecase.GeoCountryResolver {
                override suspend fun resolveCountryCodes(servers: List<ServerNode>): Map<String, String> =
                    servers.mapNotNull { s -> geoMap[s.id]?.let { s.id to it } }.toMap()
            }
        )
        val servers = listOf(
            server("ee-direct-throttled", "🇪🇪 Tallinn Direct", "EE"),
            server("ee-relay-fast", "🇪🇪 Эстония Релей", "EE")
        )

        val result = useCase.selectBestForCountry("EE", servers)
        assertTrue(result is AutoSelectResult.Selected)
        assertEquals("ee-relay-fast", (result as AutoSelectResult.Selected).server.id)
    }
}

