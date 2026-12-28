package com.wavevpn.app

import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.ConnectionState
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.VpnProtocol
import com.wavevpn.app.widget.WaveWidgetStateResolver
import com.wavevpn.app.widget.WaveWidgetStatusKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveWidgetStateResolverTest {

    private val parisNode = ServerNode(
        id = "fr-1",
        subscriptionId = "sub-1",
        name = "Paris Wave 01",
        protocol = VpnProtocol.VLESS,
        address = "1.1.1.1",
        port = 443,
        countryCode = "FR",
        flagEmoji = "\uD83C\uDDEB\uD83C\uDDF7",
        latencyMs = 42L,
        rawUri = "vless://test-fr",
        isFavorite = true
    )

    private val amsterdamNode = ServerNode(
        id = "nl-1",
        subscriptionId = "sub-1",
        name = "Amsterdam Fast",
        protocol = VpnProtocol.VLESS,
        address = "2.2.2.2",
        port = 443,
        countryCode = "NL",
        flagEmoji = "\uD83C\uDDF3\uD83C\uDDF1",
        latencyMs = 28L,
        rawUri = "vless://test-nl"
    )

    private val moscowNode = ServerNode(
        id = "ru-1",
        subscriptionId = "sub-1",
        name = "Moscow RU",
        protocol = VpnProtocol.VLESS,
        address = "3.3.3.3",
        port = 443,
        countryCode = "RU",
        flagEmoji = "\uD83C\uDDF7\uD83C\uDDFA",
        latencyMs = 9L,
        rawUri = "vless://test-ru"
    )

    private val allServers = listOf(parisNode, amsterdamNode, moscowNode)

    @Test
    fun connectedStateShowsActiveConnectedServerAndFormattedStats() {
        val state = ConnectionState.Connected(
            server = parisNode,
            mode = SelectionMode.AUTO_FRANCE,
            connectedSinceMs = 1_000L,
            downloadSpeedBps = 2_621_440L, // 2.5 MB/s
            uploadSpeedBps = 512_000L, // 500 KB/s
            totalRxBytes = 104_857_600L, // 100.0 MB
            totalTxBytes = 10_485_760L // 10.0 MB
        )

        val snapshot = WaveWidgetStateResolver.resolve(
            connectionState = state,
            settings = AppSettings(selectionMode = SelectionMode.MANUAL, selectedServerId = amsterdamNode.id),
            allServers = allServers
        )

        assertEquals(WaveWidgetStatusKind.CONNECTED, snapshot.statusKind)
        assertTrue(snapshot.isActive)
        assertEquals("Paris Wave 01", snapshot.serverName)
        assertEquals("\uD83C\uDDEB\uD83C\uDDF7", snapshot.serverFlag)
        assertEquals("42 мс", snapshot.pingText)
        assertTrue(snapshot.downloadSpeedText.contains("МБ/с"))
        assertTrue(snapshot.uploadSpeedText.contains("КБ/с"))
        assertEquals(1, snapshot.favoriteCount)
    }

    @Test
    fun disconnectedManualStateTracksSelectedServerChangesImmediately() {
        val firstSnapshot = WaveWidgetStateResolver.resolve(
            connectionState = ConnectionState.Disconnected,
            settings = AppSettings(selectionMode = SelectionMode.MANUAL, selectedServerId = parisNode.id),
            allServers = allServers
        )
        assertEquals(WaveWidgetStatusKind.DISCONNECTED, firstSnapshot.statusKind)
        assertFalse(firstSnapshot.isActive)
        assertEquals("Paris Wave 01", firstSnapshot.serverName)

        val updatedSnapshot = WaveWidgetStateResolver.resolve(
            connectionState = ConnectionState.Disconnected,
            settings = AppSettings(selectionMode = SelectionMode.MANUAL, selectedServerId = amsterdamNode.id),
            allServers = allServers
        )
        assertEquals("Amsterdam Fast", updatedSnapshot.serverName)
        assertEquals("\uD83C\uDDF3\uD83C\uDDF1", updatedSnapshot.serverFlag)
        assertEquals("28 мс", updatedSnapshot.pingText)
    }

    @Test
    fun disconnectedAutoExceptMoscowRespectsExclusionsAndSkipsMoscow() {
        val snapshot = WaveWidgetStateResolver.resolve(
            connectionState = ConnectionState.Disconnected,
            settings = AppSettings(
                selectionMode = SelectionMode.AUTO_EXCEPT_MOSCOW,
                nonMoscowExcludedServerNames = setOf(amsterdamNode.normalizedName)
            ),
            allServers = allServers
        )

        assertEquals("Самый быстрый", snapshot.serverName)
        assertTrue(snapshot.subtitle.contains("Paris Wave 01"))
        assertEquals("42 мс", snapshot.pingText)
    }

    @Test
    fun disconnectedAutoCountryResolvesCountryAndFastestNode() {
        val snapshot = WaveWidgetStateResolver.resolve(
            connectionState = ConnectionState.Disconnected,
            settings = AppSettings(
                selectionMode = SelectionMode.AUTO_COUNTRY,
                autoCountryCode = "NL"
            ),
            allServers = allServers
        )

        assertEquals("Авто-Нидерланды", snapshot.serverName)
        assertTrue(snapshot.subtitle.contains("Amsterdam Fast"))
        assertEquals("28 мс", snapshot.pingText)
    }
}
