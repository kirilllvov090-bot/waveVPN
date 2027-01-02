package com.wavevpn.app.ui.screens.home

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.wavevpn.app.data.preferences.SettingsDataStore
import com.wavevpn.app.data.repository.SubscriptionRepository
import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.AutoSelectCountries
import com.wavevpn.app.domain.model.AutoSelectCountrySpec
import com.wavevpn.app.domain.model.ConnectionState
import com.wavevpn.app.domain.model.CustomAutoSelectGroup
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.usecase.AutoSelectServerUseCase
import com.wavevpn.app.vpn.TunnelManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

data class CountryAutoStat(
    val spec: AutoSelectCountrySpec,
    val count: Int,
    val bestServer: ServerNode?
)

data class CustomAutoStat(
    val group: CustomAutoSelectGroup,
    val matchedCount: Int,
    val bestServer: ServerNode?
)

data class HomeUiState(
    val connectionState: ConnectionState = ConnectionState.Disconnected,
    val settings: AppSettings = AppSettings(),
    val activeServer: ServerNode? = null,
    val highlightedServerId: String? = null,
    val totalServers: Int = 0,
    val franceServersCount: Int = 0,
    val bestFrancePreview: ServerNode? = null,
    val fastestNonMoscowCount: Int = 0,
    val bestFastestNonMoscow: ServerNode? = null,
    val countryAutoStats: List<CountryAutoStat> = AutoSelectCountries.supported.map {
        CountryAutoStat(spec = it, count = 0, bestServer = null)
    },
    val customAutoStats: List<CustomAutoStat> = emptyList(),
    val favoriteServers: List<ServerNode> = emptyList(),
    val favorite2Servers: List<ServerNode> = emptyList(),
    val manualServerPreview: ServerNode? = null,
    val statusBanner: String? = null,
    val isRefreshingServer: Boolean = false
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val tunnelManager: TunnelManager,
    settingsDataStore: SettingsDataStore,
    private val subscriptionRepository: SubscriptionRepository,
    private val autoSelectServerUseCase: AutoSelectServerUseCase
) : ViewModel() {

    private val _isRefreshingServer = MutableStateFlow(false)

    private fun sanitizeConnectionState(state: ConnectionState): ConnectionState =
        if (state is ConnectionState.Connected) {
            state.copy(
                downloadSpeedBps = 0L,
                uploadSpeedBps = 0L,
                totalRxBytes = 0L,
                totalTxBytes = 0L
            )
        } else {
            state
        }

    private fun resolveHighlightedServerId(
        connState: ConnectionState,
        settings: AppSettings
    ): String? = when (connState) {
        is ConnectionState.Connecting -> connState.targetServer?.id
            ?: if (settings.selectionMode == SelectionMode.MANUAL) settings.selectedServerId else null
        is ConnectionState.Connected -> connState.server.id
        is ConnectionState.Disconnected,
        is ConnectionState.Disconnecting,
        is ConnectionState.Error -> if (settings.selectionMode == SelectionMode.MANUAL) {
            settings.selectedServerId
        } else {
            null
        }
    }

    // Build synchronous initial state so frame 0 IMMEDIATELY shows Connected + active server
    // (or last selected server preview) without flickering "Подключить" / "Выберите сервер".
    private val initialHomeState: HomeUiState = run {
        val liveConn = sanitizeConnectionState(tunnelManager.connectionState.value)
        val liveActive = tunnelManager.activeServer.value
            ?: (liveConn as? ConnectionState.Connected)?.server
            ?: (liveConn as? ConnectionState.Connecting)?.targetServer
        val cachedSettings = settingsDataStore.getCachedStartupAppSettings()
        val cachedPreview = liveActive ?: settingsDataStore.getCachedServerPreview()
        HomeUiState(
            connectionState = liveConn,
            settings = cachedSettings,
            activeServer = liveActive,
            highlightedServerId = resolveHighlightedServerId(liveConn, cachedSettings),
            bestFrancePreview = if (cachedSettings.selectionMode == SelectionMode.AUTO_FRANCE) cachedPreview else null,
            bestFastestNonMoscow = if (
                cachedSettings.selectionMode == SelectionMode.AUTO_EXCEPT_MOSCOW ||
                cachedSettings.selectionMode == SelectionMode.AUTO_GLOBAL
            ) cachedPreview else null,
            manualServerPreview = if (cachedSettings.selectionMode == SelectionMode.MANUAL) cachedPreview else null,
            statusBanner = tunnelManager.statusBanner.value
        )
    }

    // Strip 1-second traffic speed/byte counters so HomeScreen never recomposes or re-sorts
    // servers every second while connected (eliminates periodic UI jank on weak devices)
    private val stableConnectionStateFlow = tunnelManager.connectionState
        .map(::sanitizeConnectionState)
        .distinctUntilChanged()

    private val coreStateFlow = combine(
        stableConnectionStateFlow,
        settingsDataStore.settingsFlow,
        tunnelManager.activeServer,
        subscriptionRepository.serversFlow,
        tunnelManager.statusBanner
    ) { connState, settings, active, servers, banner ->
        val latencyComparator = compareBy<ServerNode> { if (it.isReachable) it.latencyMs else Long.MAX_VALUE }
        val excludedNames = settings.nonMoscowExcludedServerNames
            .map { ServerNode.normalizeName(it) }
            .toSet()
        val autoEligibleServers = servers.filterNot { it.isDnsOnly || it.normalizedName in excludedNames }
        val frNodes = autoEligibleServers.filter { it.isFrance }
        val bestFr = frNodes.minWithOrNull(latencyComparator)
        val nonMoscowNodes = autoEligibleServers.filterNot { it.isMoscow }
        val bestNonMoscow = nonMoscowNodes.minWithOrNull(latencyComparator)
        val countryStats = AutoSelectCountries.supported.map { spec ->
            val matching = autoEligibleServers.filter { it.countryCode.equals(spec.countryCode, ignoreCase = true) }
            CountryAutoStat(
                spec = spec,
                count = matching.size,
                bestServer = matching.minWithOrNull(latencyComparator)
            )
        }
        val customStats = settings.customAutoSelectGroups.map { group ->
            val allowedNames = group.serverNames.map { ServerNode.normalizeName(it) }.toSet()
            val matching = autoEligibleServers.filter { it.normalizedName in allowedNames }
            CustomAutoStat(
                group = group,
                matchedCount = matching.size,
                bestServer = matching.minWithOrNull(latencyComparator)
            )
        }
        val favorites = servers.filter { it.isFavorite }
        val favorites2 = ServerNode.resolveFavorite2Servers(
            servers = servers,
            entries = settings.favorite2Entries,
            legacyIds = settings.favorite2ServerIds,
            legacyNames = settings.favorite2ServerNames
        )
        val manualPreview = settings.selectedServerId?.let { id -> servers.firstOrNull { it.id == id } }

        val previewToCache = active
            ?: when (settings.selectionMode) {
                SelectionMode.MANUAL -> manualPreview
                SelectionMode.AUTO_FRANCE -> bestFr
                SelectionMode.AUTO_COUNTRY -> countryStats.firstOrNull {
                    it.spec.countryCode.equals(settings.autoCountryCode, ignoreCase = true)
                }?.bestServer
                SelectionMode.AUTO_CUSTOM -> customStats.firstOrNull {
                    it.group.id == settings.selectedCustomAutoId
                }?.bestServer
                else -> bestNonMoscow
            }
        settingsDataStore.cacheSelectedServerPreviewSync(
            mode = settings.selectionMode,
            selectedServerId = settings.selectedServerId,
            autoCountryCode = settings.autoCountryCode,
            selectedCustomAutoId = settings.selectedCustomAutoId,
            server = previewToCache
        )

        HomeUiState(
            connectionState = connState,
            settings = settings,
            activeServer = active,
            highlightedServerId = resolveHighlightedServerId(connState, settings),
            totalServers = servers.size,
            franceServersCount = frNodes.size,
            bestFrancePreview = bestFr,
            fastestNonMoscowCount = nonMoscowNodes.size,
            bestFastestNonMoscow = bestNonMoscow,
            countryAutoStats = countryStats,
            customAutoStats = customStats,
            favoriteServers = favorites,
            favorite2Servers = favorites2,
            manualServerPreview = manualPreview,
            statusBanner = banner
        )
    }.flowOn(Dispatchers.Default)

    val uiState: StateFlow<HomeUiState> = combine(
        coreStateFlow,
        _isRefreshingServer
    ) { base, refreshing ->
        base.copy(isRefreshingServer = refreshing)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = initialHomeState
    )

    fun prepareVpnIntent(): Intent? = tunnelManager.prepareVpnIntent()

    fun onConnectButtonClicked() {
        when (tunnelManager.connectionState.value) {
            is ConnectionState.Connected,
            is ConnectionState.Connecting,
            is ConnectionState.Disconnecting -> tunnelManager.disconnect()
            is ConnectionState.Disconnected,
            is ConnectionState.Error -> tunnelManager.connect()
        }
    }

    fun startConnectionAfterPermissionGranted() {
        tunnelManager.connect()
    }

    fun selectFastestExcludingMoscow() {
        tunnelManager.switchModeAndReconnectIfActive(mode = SelectionMode.AUTO_GLOBAL)
    }

    fun selectAutoCountry(countryCode: String) {
        val code = countryCode.trim().uppercase()
        if (code == "FR") {
            tunnelManager.switchModeAndReconnectIfActive(mode = SelectionMode.AUTO_FRANCE, autoCountryCode = "FR")
        } else {
            tunnelManager.switchModeAndReconnectIfActive(mode = SelectionMode.AUTO_COUNTRY, autoCountryCode = code)
        }
    }

    fun selectCustomAutoGroup(groupId: String) {
        tunnelManager.switchModeAndReconnectIfActive(mode = SelectionMode.AUTO_CUSTOM, customAutoId = groupId)
    }

    fun selectFavoriteServer(server: ServerNode) {
        tunnelManager.switchModeAndReconnectIfActive(
            mode = SelectionMode.MANUAL,
            serverId = server.id,
            targetServer = server
        )
    }

    /**
     * Circular refresh button beneath the Connect button:
     * - When connected/connecting: immediately switches/refreshes to a fresh fast server in the current mode.
     * - When disconnected: refreshes subscriptions and re-pings servers so the displayed server & ping update.
     */
    fun onRefreshServerClicked() {
        val state = tunnelManager.connectionState.value
        if (state is ConnectionState.Connected || state is ConnectionState.Connecting) {
            tunnelManager.refreshOrSwitchServer()
            return
        }
        if (_isRefreshingServer.value) return
        viewModelScope.launch {
            _isRefreshingServer.value = true
            try {
                runCatching { subscriptionRepository.refreshAllSubscriptions() }
                val servers = runCatching { subscriptionRepository.getAllServers() }.getOrDefault(emptyList())
                if (servers.isNotEmpty()) {
                    val settings = uiState.value.settings
                    val vpnServers = servers.filterNot { it.isDnsOnly }
                    val targetPool = when (settings.selectionMode) {
                        SelectionMode.AUTO_FRANCE -> vpnServers.filter { it.isFrance }.ifEmpty { vpnServers.take(12) }
                        SelectionMode.AUTO_COUNTRY -> {
                            val code = settings.autoCountryCode
                            vpnServers.filter { it.countryCode.equals(code, ignoreCase = true) }.ifEmpty { vpnServers.take(12) }
                        }
                        SelectionMode.AUTO_CUSTOM -> {
                            val group = settings.customAutoSelectGroups.firstOrNull { it.id == settings.selectedCustomAutoId }
                            val allowed = group?.serverNames?.map { ServerNode.normalizeName(it) }?.toSet().orEmpty()
                            vpnServers.filter { it.normalizedName in allowed }.ifEmpty { vpnServers.take(12) }
                        }
                        SelectionMode.MANUAL -> {
                            val manual = settings.selectedServerId?.let { id -> servers.firstOrNull { it.id == id } }
                            if (manual != null) listOf(manual) else servers.take(12)
                        }
                        else -> vpnServers.filterNot {
                            it.isMoscow || it.normalizedName in settings.nonMoscowExcludedServerNames
                        }.take(16).ifEmpty { vpnServers.take(12) }
                    }
                    val pendingLatencies = ConcurrentHashMap<String, Long>()
                    val flushJob = viewModelScope.launch(Dispatchers.IO) {
                        while (isActive) {
                            delay(450L)
                            if (pendingLatencies.isNotEmpty()) {
                                val snapshot = HashMap<String, Long>()
                                val iter = pendingLatencies.entries.iterator()
                                while (iter.hasNext()) {
                                    val entry = iter.next()
                                    snapshot[entry.key] = entry.value
                                    iter.remove()
                                }
                                if (snapshot.isNotEmpty()) {
                                    runCatching { subscriptionRepository.updateServerLatenciesBatch(snapshot) }
                                }
                            }
                        }
                    }
                    try {
                        autoSelectServerUseCase.pingAllServers(targetPool) { id, ms ->
                            pendingLatencies[id] = ms
                        }
                    } finally {
                        flushJob.cancel()
                        if (pendingLatencies.isNotEmpty()) {
                            runCatching {
                                subscriptionRepository.updateServerLatenciesBatch(HashMap(pendingLatencies))
                            }
                        }
                    }
                }
            } finally {
                _isRefreshingServer.value = false
            }
        }
    }

    fun toggleFavorite(server: ServerNode) {
        viewModelScope.launch {
            runCatching {
                subscriptionRepository.setServerFavorite(server.id, !server.isFavorite)
            }
        }
    }

    fun toggleFavorite2(server: ServerNode) {
        val nextFav2 = uiState.value.favorite2Servers.none { it.id == server.id }
        viewModelScope.launch {
            runCatching {
                subscriptionRepository.setServerFavorite2(server, nextFav2)
            }
        }
    }

    fun removeFromFavorite2(server: ServerNode) {
        viewModelScope.launch {
            runCatching {
                subscriptionRepository.setServerFavorite2(server, false)
            }
        }
    }

    fun dismissBanner() {
        tunnelManager.clearBanner()
    }
}
