package com.wavevpn.app

import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.Favorite2Entry
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.VpnProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Favorite2IndependenceTest {

    private fun sampleServer(
        id: String,
        name: String,
        address: String,
        port: Int = 443,
        isFavorite: Boolean = false
    ): ServerNode = ServerNode(
        id = id,
        subscriptionId = "sub_1",
        name = name,
        protocol = VpnProtocol.VLESS,
        address = address,
        port = port,
        countryCode = "NL",
        flagEmoji = "\uD83C\uDDF3\uD83C\uDDF1",
        rawUri = "vless://uuid-$id@$address:$port#$name",
        isFavorite = isFavorite
    )

    @Test
    fun `primary favorite and second favorite are completely independent`() {
        val primaryOnly = sampleServer(id = "s1", name = "NL Fast 1", address = "1.1.1.1", isFavorite = true)
        val secondOnly = sampleServer(id = "s2", name = "FR Ultra 2", address = "2.2.2.2", isFavorite = false)
        val both = sampleServer(id = "s3", name = "DE Core 3", address = "3.3.3.3", isFavorite = true)

        val settings = AppSettings(
            favorite2ServerIds = setOf(secondOnly.id, both.id)
        )

        assertTrue(primaryOnly.isFavorite)
        assertFalse(primaryOnly.isInFavorite2(settings.favorite2ServerIds, settings.favorite2ServerNames))

        assertFalse(secondOnly.isFavorite)
        assertTrue(secondOnly.isInFavorite2(settings.favorite2ServerIds, settings.favorite2ServerNames))

        assertTrue(both.isFavorite)
        assertTrue(both.isInFavorite2(settings.favorite2ServerIds, settings.favorite2ServerNames))
    }

    @Test
    fun `adding one server to Favorite 2 NEVER matches sibling servers with shared endpoint or similar names`() {
        val sharedHost = "cdn-relay.example.com"
        val servers = listOf(
            sampleServer(id = "de_base", name = "🇩🇪 Germany", address = sharedHost),
            sampleServer(id = "de_1", name = "🇩🇪 Germany 1", address = sharedHost),
            sampleServer(id = "de_2", name = "🇩🇪 Germany 2", address = sharedHost),
            sampleServer(id = "de_3", name = "🇩🇪 Germany 3", address = sharedHost),
            sampleServer(id = "de_tcp", name = "🇩🇪 Germany [TCP]", address = sharedHost),
            sampleServer(id = "de_ws", name = "🇩🇪 Germany [WS]", address = sharedHost),
            sampleServer(id = "de_dup_name", name = "🇩🇪 Germany", address = sharedHost),
            sampleServer(id = "fr_a", name = "🇫🇷 Frankfurt A", address = sharedHost),
            sampleServer(id = "fr_b", name = "🇫🇷 Frankfurt B", address = sharedHost),
            sampleServer(id = "fr_c", name = "🇫🇷 Frankfurt C", address = sharedHost)
        )

        // User taps the rainbow star on ONLY "de_base"
        val entry = Favorite2Entry(
            id = "de_base",
            normalizedName = ServerNode.normalizeName("🇩🇪 Germany"),
            endpointKey = servers.first().favoriteEndpointKey
        )

        val resolved = ServerNode.resolveFavorite2Servers(
            servers = servers,
            entries = listOf(entry)
        )
        assertEquals(listOf("de_base"), resolved.map { it.id })
    }

    @Test
    fun `Favorite 2 server survives ID rotation and slight rename during subscription refresh strictly 1-to-1`() {
        val sharedHost = "cdn-relay.example.com"
        val entry = Favorite2Entry(
            id = "old_uuid_fr_1",
            normalizedName = ServerNode.normalizeName("🇫🇷 Paris Core"),
            endpointKey = "VLESS|$sharedHost:443"
        )

        // After subscription refresh: ID rotated AND provider appended "[v2]", plus 4 sibling servers share the same CDN host
        val refreshedServers = listOf(
            sampleServer(id = "new_uuid_fr_1", name = "🇫🇷 Paris Core [v2]", address = sharedHost),
            sampleServer(id = "new_uuid_fr_2", name = "🇫🇷 Paris Core 2", address = sharedHost),
            sampleServer(id = "new_uuid_de_1", name = "🇩🇪 Berlin 1", address = sharedHost),
            sampleServer(id = "new_uuid_nl_1", name = "🇳🇱 Amsterdam 1", address = sharedHost)
        )

        val resolved = ServerNode.resolveFavorite2Servers(
            servers = refreshedServers,
            entries = listOf(entry)
        )
        assertEquals(listOf("new_uuid_fr_1"), resolved.map { it.id })
    }

    @Test
    fun `Favorite 2 server survives temporary disappearance during flaky refresh or internet loss and reappears 1-to-1`() {
        val favEntry = Favorite2Entry(
            id = "s_finland_v1",
            normalizedName = ServerNode.normalizeName("🇫🇮 Helsinki Turbo"),
            endpointKey = "VLESS|198.51.100.10:443"
        )

        // Flaky partial refresh: Finland server temporarily missing
        val partialRefreshServers = listOf(
            sampleServer(id = "s_other_1", name = "🇩🇪 Frankfurt 1", address = "198.51.100.20")
        )
        val duringOutage = ServerNode.resolveFavorite2Servers(
            servers = partialRefreshServers,
            entries = listOf(favEntry)
        )
        assertTrue(duringOutage.isEmpty())

        // Next successful refresh after internet returns: Finland server returns with a new rotated ID
        val recoveredServers = listOf(
            sampleServer(id = "s_other_1", name = "🇩🇪 Frankfurt 1", address = "198.51.100.20"),
            sampleServer(id = "s_finland_v2", name = "🇫🇮 Helsinki Turbo", address = "198.51.100.10"),
            sampleServer(id = "s_finland_extra", name = "🇫🇮 Helsinki Turbo 2", address = "198.51.100.11")
        )
        val afterRecovery = ServerNode.resolveFavorite2Servers(
            servers = recoveredServers,
            entries = listOf(favEntry)
        )
        assertEquals(listOf("s_finland_v2"), afterRecovery.map { it.id })
    }

    @Test
    fun `legacy Favorite 2 exact name still matches without fuzzy fan-out to numbered siblings`() {
        val target = sampleServer(id = "s1", name = "🇫🇮 Finland", address = "10.0.0.1")
        val sibling1 = sampleServer(id = "s2", name = "🇫🇮 Finland 1", address = "10.0.0.1")
        val sibling2 = sampleServer(id = "s3", name = "🇫🇮 Finland [VIP]", address = "10.0.0.1")

        val legacyNames = setOf(ServerNode.normalizeName(target.name))
        val legacyEndpoints = setOf(target.favoriteEndpointKey)

        assertTrue(target.isInFavorite2(savedNames = legacyNames, savedEndpoints = legacyEndpoints))
        assertFalse(sibling1.isInFavorite2(savedNames = legacyNames, savedEndpoints = legacyEndpoints))
        assertFalse(sibling2.isInFavorite2(savedNames = legacyNames, savedEndpoints = legacyEndpoints))
    }
}
