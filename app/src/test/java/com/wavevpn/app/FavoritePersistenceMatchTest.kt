package com.wavevpn.app

import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.VpnProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoritePersistenceMatchTest {

    @Test
    fun matchesWhenProviderAddsEmojiOrSymbolToName() {
        assertTrue(ServerNode.isFuzzyFavoriteNameMatch("🇳🇱 Amsterdam 1", "🇳🇱 Amsterdam 1 ⚡"))
        assertTrue(ServerNode.isFuzzyFavoriteNameMatch("🇫🇷 France-02", "🇫🇷 France 02 [VIP]"))
        assertTrue(ServerNode.isFuzzyFavoriteNameMatch("🇩🇪 Germany 3", "🇩🇪 Germany 3*"))
        assertTrue(ServerNode.isFuzzyFavoriteNameMatch("🇫🇮 Helsinki", "🔥 🇫🇮 Helsinki +"))
        assertTrue(ServerNode.isFuzzyFavoriteNameMatch("🇵🇱 Warsaw #1", "🇵🇱 Warsaw 1!"))
    }

    @Test
    fun matchesWhenProviderAddsOrChangesOneCharacterInName() {
        assertTrue(ServerNode.isFuzzyFavoriteNameMatch("🇳🇱 Amsterdam 1", "🇳🇱 Amsterdam 1a"))
        assertTrue(ServerNode.isFuzzyFavoriteNameMatch("🇫🇷 Paris Fast", "🇫🇷 Paris Fastt"))
        assertTrue(ServerNode.isFuzzyFavoriteNameMatch("🇩🇪 Frankfurt 1", "🇩🇪 Frankfurtt 1"))
        assertTrue(ServerNode.isFuzzyFavoriteNameMatch("🇫🇷 France", "🇫🇷 France 1"))
        assertTrue(ServerNode.isFuzzyFavoriteNameMatch("FR-1", "FR-1x"))
    }

    @Test
    fun doesNotFalseMatchDifferentNumberedServersOrCountries() {
        assertFalse(ServerNode.isFuzzyFavoriteNameMatch("🇳🇱 Amsterdam 1", "🇳🇱 Amsterdam 2"))
        assertFalse(ServerNode.isFuzzyFavoriteNameMatch("🇫🇷 France 01", "🇫🇷 France 02"))
        assertFalse(ServerNode.isFuzzyFavoriteNameMatch("🇩🇪 DE-10", "🇩🇪 DE-11"))
        assertFalse(ServerNode.isFuzzyFavoriteNameMatch("🇫🇷 FR 1", "🇫🇮 FI 1"))
        assertFalse(ServerNode.isFuzzyFavoriteNameMatch("🇫🇮 Finland 1", "🇵🇱 Poland 1"))
        assertFalse(ServerNode.isFuzzyFavoriteNameMatch("NL", "DE"))
    }

    @Test
    fun endpointKeySurvivesRenameAndUuidRotationWhileDistinguishingServers() {
        val before = ServerNode(
            id = "old-id",
            subscriptionId = "sub1",
            name = "🇳🇱 Amsterdam 1",
            protocol = VpnProtocol.VLESS,
            address = "nl1.example.com",
            port = 443,
            countryCode = "NL",
            flagEmoji = "🇳🇱",
            rawUri = "vless://uuid-old@nl1.example.com:443",
            uuidOrPassword = "uuid-old",
            sni = "cdn.example.com",
            publicKey = "abcdef0123456789xyz"
        )
        val afterRenameAndUuidRotate = before.copy(
            id = "new-id",
            name = "🚀 Mega NL Premium",
            uuidOrPassword = "uuid-new",
            rawUri = "vless://uuid-new@nl1.example.com:443"
        )
        val differentServer = before.copy(
            id = "other-id",
            address = "nl2.example.com"
        )

        assertEquals(before.favoriteEndpointKey, afterRenameAndUuidRotate.favoriteEndpointKey)
        assertNotEquals(before.favoriteEndpointKey, differentServer.favoriteEndpointKey)
    }
}
