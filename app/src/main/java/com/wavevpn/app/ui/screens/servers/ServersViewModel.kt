package com.wavevpn.app.ui.screens.servers

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.wavevpn.app.data.preferences.SettingsDataStore
import com.wavevpn.app.data.repository.SubscriptionFetchException
import com.wavevpn.app.data.repository.SubscriptionRepository
import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.ConnectionState
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.Subscription
import com.wavevpn.app.domain.parser.CustomDnsParser
import com.wavevpn.app.domain.usecase.AutoSelectServerUseCase
import com.wavevpn.app.vpn.TunnelManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

enum class ServerFilter {
    ALL,
    FAVORITES,
    FAVORITES_2,
    DNS,
    FRANCE,
    REALITY,
    HYSTERIA2,
    AMNEZIA_WG
}

data class SubscriptionErrorInfo(
    val message: String,
    val finalUrl: String? = null,
    val responsePreview: String? = null,
    val canRetry: Boolean = false
)

data class ServersUiState(
    val subscriptions: List<Subscription> = emptyList(),
    val servers: List<ServerNode> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val connectionState: ConnectionState = ConnectionState.Disconnected,
    val activeServerId: String? = null,
    val highlightedServerId: String? = null,
    val filter: ServerFilter = ServerFilter.ALL,
    val searchQuery: String = "",
    val isRefreshing: Boolean = false,
    val refreshingSubscriptionIds: Set<String> = emptySet(),
    val isPingingAll: Boolean = false,
    val isAddingSubscription: Boolean = false,
    val feedbackMessage: String? = null,
    val errorInfo: SubscriptionErrorInfo? = null,
    // Precomputed on Dispatchers.Default so Compose scrolling & filtering stays at 60/120fps
    val favoriteServers: List<ServerNode> = emptyList(),
    val favorite2Servers: List<ServerNode> = emptyList(),
    val favorite2ServerIds: Set<String> = emptySet(),
    val customDnsServers: List<ServerNode> = emptyList(),
    val franceServers: List<ServerNode> = emptyList(),
    val nonMoscowServers: List<ServerNode> = emptyList(),
    val fastestFranceServer: ServerNode? = null,
    val fastestNonMoscowServer: ServerNode? = null,
    val fastestGlobalServer: ServerNode? = null,
    val displayedFavoriteServers: List<ServerNode> = emptyList(),
    val displayedNonFavoriteServers: List<ServerNode> = emptyList(),
    val filteredServers: List<ServerNode> = emptyList()
) {
    val errorMessage: String?
        get() = errorInfo?.message
}

@HiltViewModel
class ServersViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val subscriptionRepository: SubscriptionRepository,
    private val settingsDataStore: SettingsDataStore,
    private val autoSelectServerUseCase: AutoSelectServerUseCase,
    private val tunnelManager: TunnelManager
) : ViewModel() {

    private sealed interface RetryTarget {
        data class AddUrl(val url: String, val name: String) : RetryTarget
        data class RefreshSub(val subscriptionId: String) : RetryTarget
        data object RefreshAll : RetryTarget
    }

    private data class TransientState(
        val filter: ServerFilter = ServerFilter.ALL,
        val searchQuery: String = "",
        val isRefreshing: Boolean = false,
        val refreshingSubscriptionIds: Set<String> = emptySet(),
        val isPingingAll: Boolean = false,
        val isAddingSubscription: Boolean = false,
        val feedbackMessage: String? = null,
        val errorInfo: SubscriptionErrorInfo? = null,
        val lastRetryTarget: RetryTarget? = null
    )

    private val transient = MutableStateFlow(TransientState())

    /**
     * Strip 1-second traffic counters from ConnectionState.Connected so ServersScreen
     * does not re-filter all servers or recompose every second while connected.
     */
    private val stableConnectionStateFlow = tunnelManager.connectionState
        .map { state ->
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
        }
        .distinctUntilChanged()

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

    private val initialServersState: ServersUiState = run {
        val conn = tunnelManager.connectionState.value
        val cachedSettings = settingsDataStore.getCachedStartupAppSettings()
        val activeId = (conn as? ConnectionState.Connected)?.server?.id
            ?: (conn as? ConnectionState.Connecting)?.targetServer?.id
        ServersUiState(
            settings = cachedSettings,
            connectionState = conn,
            activeServerId = activeId,
            highlightedServerId = resolveHighlightedServerId(conn, cachedSettings)
        )
    }

    val uiState: StateFlow<ServersUiState> = combine(
        subscriptionRepository.subscriptionsFlow,
        subscriptionRepository.serversFlow,
        settingsDataStore.settingsFlow,
        stableConnectionStateFlow,
        combine(transient, subscriptionRepository.isSyncingFlow) { ui, repoSyncing -> ui to repoSyncing }
    ) { subs, servers, settings, connState, (ui, repoSyncing) ->
        val activeId = (connState as? ConnectionState.Connected)?.server?.id
            ?: (connState as? ConnectionState.Connecting)?.targetServer?.id
        val highlightedId = resolveHighlightedServerId(connState, settings)

        val visibleSubs = subs.filterNot { it.id == CustomDnsParser.CUSTOM_DNS_SUBSCRIPTION_ID }
        val customDnsServers = servers.filter { it.isDnsOnly }
        val vpnServers = servers.filterNot { it.isDnsOnly }

        val favoriteServers = servers.filter { it.isFavorite }
        val favorite2Servers = ServerNode.resolveFavorite2Servers(
            servers = servers,
            entries = settings.favorite2Entries,
            legacyIds = settings.favorite2ServerIds,
            legacyNames = settings.favorite2ServerNames
        )
        val favorite2ServerIds = favorite2Servers.mapTo(HashSet()) { it.id }
        val franceServers = vpnServers.filter { it.isFrance }
        val nonMoscowServers = vpnServers.filter { !it.isRussiaOrMoscow }
        val fastestFrance = franceServers.minWithOrNull(
            compareBy<ServerNode> { if (it.isReachable) it.latencyMs else Long.MAX_VALUE }
        )
        val fastestNonMoscow = nonMoscowServers.minWithOrNull(
            compareBy<ServerNode> { if (it.isReachable) it.latencyMs else Long.MAX_VALUE }
        )
        val fastestGlobal = vpnServers.minWithOrNull(
            compareBy<ServerNode> { if (it.isReachable) it.latencyMs else Long.MAX_VALUE }
        )

        val queryTokens = ui.searchQuery
            .trim()
            .lowercase()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }

        val matchesQuery: (ServerNode) -> Boolean = { server ->
            if (queryTokens.isEmpty()) {
                true
            } else {
                val searchable = "${server.name} ${server.countryCode} ${server.address} ${server.protocolBadge} ${server.flagEmoji}".lowercase()
                queryTokens.all { token -> searchable.contains(token) }
            }
        }

        val baseFiltered = when (ui.filter) {
            ServerFilter.ALL -> servers
            ServerFilter.FAVORITES -> favoriteServers
            ServerFilter.FAVORITES_2 -> favorite2Servers
            ServerFilter.DNS -> customDnsServers
            ServerFilter.FRANCE -> franceServers
            ServerFilter.REALITY -> servers.filter { it.security.equals("reality", ignoreCase = true) }
            ServerFilter.HYSTERIA2 -> servers.filter { it.protocol.name == "HYSTERIA2" }
            ServerFilter.AMNEZIA_WG -> servers.filter { it.protocol.isWireGuardFamily }
        }
        val filtered = if (queryTokens.isEmpty()) baseFiltered else baseFiltered.filter(matchesQuery)
        val displayedFavs = if (queryTokens.isEmpty()) favoriteServers else favoriteServers.filter(matchesQuery)
        val displayedNonFavs = servers.filter { !it.isFavorite && matchesQuery(it) }

        ServersUiState(
            subscriptions = visibleSubs,
            servers = servers,
            settings = settings,
            connectionState = connState,
            activeServerId = activeId,
            highlightedServerId = highlightedId,
            filter = ui.filter,
            searchQuery = ui.searchQuery,
            isRefreshing = ui.isRefreshing || repoSyncing,
            refreshingSubscriptionIds = ui.refreshingSubscriptionIds,
            isPingingAll = ui.isPingingAll,
            isAddingSubscription = ui.isAddingSubscription,
            feedbackMessage = ui.feedbackMessage,
            errorInfo = ui.errorInfo,
            favoriteServers = favoriteServers,
            favorite2Servers = favorite2Servers,
            favorite2ServerIds = favorite2ServerIds,
            customDnsServers = customDnsServers,
            franceServers = franceServers,
            nonMoscowServers = nonMoscowServers,
            fastestFranceServer = fastestFrance,
            fastestNonMoscowServer = fastestNonMoscow,
            fastestGlobalServer = fastestGlobal,
            displayedFavoriteServers = displayedFavs,
            displayedNonFavoriteServers = displayedNonFavs,
            filteredServers = filtered
        )
    }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = initialServersState
        )

    fun setFilter(filter: ServerFilter) {
        transient.update { it.copy(filter = filter) }
    }

    fun updateSearchQuery(query: String) {
        transient.update { it.copy(searchQuery = query) }
    }

    fun clearSearch() {
        transient.update { it.copy(searchQuery = "") }
    }

    fun clearMessages() {
        transient.update { it.copy(feedbackMessage = null, errorInfo = null) }
    }

    fun retryLastAction() {
        when (val target = transient.value.lastRetryTarget) {
            is RetryTarget.AddUrl -> addSubscription(target.url, target.name)
            is RetryTarget.RefreshSub -> refreshSubscription(target.subscriptionId)
            RetryTarget.RefreshAll -> refreshAllSubscriptions()
            null -> {
                if (uiState.value.subscriptions.isNotEmpty()) {
                    refreshAllSubscriptions()
                }
            }
        }
    }

    fun toggleFavorite(server: ServerNode) {
        val nextFav = !server.isFavorite
        viewModelScope.launch {
            runCatching {
                subscriptionRepository.setServerFavorite(server.id, nextFav)
            }
            transient.update {
                it.copy(
                    errorInfo = null,
                    feedbackMessage = if (nextFav) {
                        "⭐ Добавлено в избранное: ${server.name}"
                    } else {
                        "Убрано из избранного: ${server.name}"
                    }
                )
            }
        }
    }

    fun toggleFavorite2(server: ServerNode) {
        val nextFav2 = server.id !in uiState.value.favorite2ServerIds
        viewModelScope.launch {
            val ok = runCatching {
                subscriptionRepository.setServerFavorite2(server, nextFav2)
            }.isSuccess
            if (!ok) return@launch
            transient.update {
                it.copy(
                    errorInfo = null,
                    feedbackMessage = if (nextFav2) {
                        "Добавлено в Избранное 2: ${server.name}"
                    } else {
                        "Убрано из Избранного 2: ${server.name}"
                    }
                )
            }
        }
    }

    fun selectAutoFrance() {
        val totalCount = uiState.value.servers.size
        if (totalCount == 0) {
            transient.update {
                it.copy(
                    errorInfo = SubscriptionErrorInfo(
                        message = "🇫🇷 Нет серверов в подписках. Добавьте подписку с серверами Франции."
                    )
                )
            }
            return
        }
        tunnelManager.switchModeAndReconnectIfActive(SelectionMode.AUTO_FRANCE)
        transient.update {
            it.copy(
                errorInfo = null,
                feedbackMessage = "Выбран режим 🇫🇷 Авто-Франция (проверит реальный IP Франции и выберет рабочий узел)"
            )
        }
    }

    fun selectAutoExceptMoscow() {
        val totalCount = uiState.value.servers.size
        if (totalCount == 0) {
            transient.update {
                it.copy(
                    errorInfo = SubscriptionErrorInfo(
                        message = "🌍 Нет серверов в подписках. Добавьте подписку."
                    )
                )
            }
            return
        }
        tunnelManager.switchModeAndReconnectIfActive(SelectionMode.AUTO_EXCEPT_MOSCOW)
        transient.update {
            it.copy(
                errorInfo = null,
                feedbackMessage = "Выбран режим 🌍 Авто-выбор (кроме Москвы) — все страны без серверов Москвы/РФ"
            )
        }
    }

    fun selectAutoGlobal() {
        tunnelManager.switchModeAndReconnectIfActive(SelectionMode.AUTO_GLOBAL)
        transient.update {
            it.copy(
                errorInfo = null,
                feedbackMessage = "Выбран режим ⚡ Авто-выбор (найдёт самый быстрый рабочий сервер)"
            )
        }
    }

    fun selectManualServer(server: ServerNode) {
        tunnelManager.switchModeAndReconnectIfActive(
            mode = SelectionMode.MANUAL,
            serverId = server.id,
            targetServer = server
        )
        transient.update {
            it.copy(
                errorInfo = null,
                feedbackMessage = "Выбран сервер ${server.flagEmoji} ${server.name}"
            )
        }
    }

    fun addSubscription(url: String, customName: String, onSuccess: () -> Unit = {}) {
        val trimmed = url.trim()
        if (!subscriptionRepository.isValidSubscriptionUrl(trimmed)) {
            transient.update {
                it.copy(
                    errorInfo = SubscriptionErrorInfo(
                        message = "Некорректный URL подписки. Начинайте с http:// или https://"
                    )
                )
            }
            return
        }
        viewModelScope.launch {
            transient.update {
                it.copy(
                    isAddingSubscription = true,
                    errorInfo = null,
                    feedbackMessage = null,
                    lastRetryTarget = RetryTarget.AddUrl(trimmed, customName)
                )
            }
            val result = runCatching {
                subscriptionRepository.addSubscriptionFromUrl(trimmed, customName).getOrThrow()
            }
            result.fold(
                onSuccess = { sync ->
                    val frCount = sync.servers.count { it.isFrance }
                    transient.update {
                        it.copy(
                            isAddingSubscription = false,
                            errorInfo = null,
                            lastRetryTarget = null,
                            feedbackMessage = "Добавлена подписка «${sync.subscription.name}»: ${sync.servers.size} серверов (🇫🇷 FR: $frCount)"
                        )
                    }
                    onSuccess()
                    tunnelManager.onSubscriptionsUpdated(sync.changed)
                    pingAllServers()
                },
                onFailure = { err ->
                    transient.update {
                        it.copy(
                            isAddingSubscription = false,
                            errorInfo = buildErrorInfo(err, canRetry = true)
                        )
                    }
                }
            )
        }
    }

    fun importRawConfig(rawText: String, name: String, onSuccess: () -> Unit = {}) {
        if (rawText.isBlank()) {
            transient.update {
                it.copy(
                    errorInfo = SubscriptionErrorInfo(
                        message = "Вставьте Base64, URI, Xray JSON или Clash YAML"
                    )
                )
            }
            return
        }
        viewModelScope.launch {
            transient.update { it.copy(isAddingSubscription = true, errorInfo = null) }
            val result = runCatching {
                subscriptionRepository.importRawConfig(rawText, name.ifBlank { "Импорт конфига" }).getOrThrow()
            }
            result.fold(
                onSuccess = { sync ->
                    transient.update {
                        it.copy(
                            isAddingSubscription = false,
                            errorInfo = null,
                            feedbackMessage = "Импортировано серверов: ${sync.servers.size}"
                        )
                    }
                    onSuccess()
                    tunnelManager.onSubscriptionsUpdated(true)
                    pingAllServers()
                },
                onFailure = { err ->
                    transient.update {
                        it.copy(
                            isAddingSubscription = false,
                            errorInfo = buildErrorInfo(err, canRetry = false)
                        )
                    }
                }
            )
        }
    }

    fun importConfigFile(uri: Uri, customName: String, onSuccess: () -> Unit = {}) {
        viewModelScope.launch {
            transient.update { it.copy(isAddingSubscription = true, errorInfo = null, feedbackMessage = null) }
            val result = runCatching {
                val (fileName, rawText) = readConfigFileFromUri(uri)
                val cleanBaseName = stripConfigExtension(fileName)
                val effectiveName = customName.trim()
                    .ifBlank { cleanBaseName.ifBlank { "Конфиг-файл" } }
                    .replace('\n', ' ')
                    .replace('\r', ' ')
                    .trim()
                val normalizedContent = attachDefaultWgCommentName(rawText, effectiveName)
                subscriptionRepository.importRawConfig(normalizedContent, effectiveName).getOrThrow()
            }
            result.fold(
                onSuccess = { sync ->
                    transient.update {
                        it.copy(
                            isAddingSubscription = false,
                            errorInfo = null,
                            feedbackMessage = "Импортирован конфиг «${sync.subscription.name}»: серверов ${sync.servers.size}"
                        )
                    }
                    onSuccess()
                    tunnelManager.onSubscriptionsUpdated(true)
                    pingAllServers()
                },
                onFailure = { err ->
                    transient.update {
                        it.copy(
                            isAddingSubscription = false,
                            errorInfo = buildErrorInfo(err, canRetry = false)
                        )
                    }
                }
            )
        }
    }

    private suspend fun readConfigFileFromUri(uri: Uri): Pair<String, String> = withContext(Dispatchers.IO) {
        val resolver = appContext.contentResolver
        var displayName = ""
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        displayName = cursor.getString(idx).orEmpty()
                    }
                }
            }
        }
        if (displayName.isBlank()) {
            displayName = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
        }

        val maxBytes = 5 * 1024 * 1024 // 5 MB safety cap for text config files
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IOException("Файл слишком большой (максимум 5 МБ). Выберите текстовый конфиг-файл VPN.")
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        } ?: throw IOException("Не удалось открыть выбранный файл")

        if (bytes.isEmpty()) {
            throw IllegalArgumentException("Выбранный файл пуст (0 байт)")
        }
        // Reject obvious binary files (e.g., images, archives, executables)
        val probeLen = minOf(bytes.size, 4096)
        var nullCount = 0
        for (i in 0 until probeLen) {
            if (bytes[i] == 0.toByte()) nullCount++
        }
        if (nullCount > 0) {
            throw IllegalArgumentException("Файл не похож на текстовый конфиг VPN (.conf, .json, .yaml, .txt, .vpn)")
        }

        val content = String(bytes, StandardCharsets.UTF_8).removePrefix("\uFEFF").trim()
        if (content.isBlank()) {
            throw IllegalArgumentException("Выбранный файл не содержит данных конфигурации")
        }
        displayName to content
    }

    private fun stripConfigExtension(fileName: String): String {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty()) return ""
        val dot = trimmed.lastIndexOf('.')
        return if (dot > 0) trimmed.substring(0, dot).trim() else trimmed
    }

    private fun attachDefaultWgCommentName(rawText: String, effectiveName: String): String {
        val isWgIni = rawText.contains("[Interface]", ignoreCase = true) &&
            rawText.contains("[Peer]", ignoreCase = true)
        if (!isWgIni || effectiveName.isBlank()) return rawText
        val hasCommentName = rawText.lineSequence().any { it.trim().startsWith("#") }
        return if (hasCommentName) rawText else "# $effectiveName\n$rawText"
    }

    fun refreshSubscription(subscriptionId: String) {
        if (subscriptionId in transient.value.refreshingSubscriptionIds) return
        viewModelScope.launch {
            transient.update {
                it.copy(
                    refreshingSubscriptionIds = it.refreshingSubscriptionIds + subscriptionId,
                    errorInfo = null,
                    lastRetryTarget = RetryTarget.RefreshSub(subscriptionId)
                )
            }
            val result = runCatching {
                subscriptionRepository.refreshSubscription(subscriptionId).getOrThrow()
            }
            result.fold(
                onSuccess = { sync ->
                    if (sync.changed) {
                        tunnelManager.onSubscriptionsUpdated(changed = true)
                    }
                    transient.update {
                        it.copy(
                            refreshingSubscriptionIds = it.refreshingSubscriptionIds - subscriptionId,
                            errorInfo = null,
                            feedbackMessage = "Подписка «${sync.subscription.name}» обновлена: ${sync.servers.size} узлов"
                        )
                    }
                },
                onFailure = { err ->
                    transient.update {
                        it.copy(
                            refreshingSubscriptionIds = it.refreshingSubscriptionIds - subscriptionId,
                            errorInfo = buildErrorInfo(err, canRetry = true)
                        )
                    }
                }
            )
        }
    }

    fun refreshAllSubscriptions() {
        if (transient.value.isRefreshing) return
        viewModelScope.launch {
            val allSubIds = uiState.value.subscriptions.map { it.id }.toSet()
            transient.update {
                it.copy(
                    isRefreshing = true,
                    refreshingSubscriptionIds = it.refreshingSubscriptionIds + allSubIds,
                    errorInfo = null,
                    lastRetryTarget = RetryTarget.RefreshAll
                )
            }
            val results = runCatching { subscriptionRepository.refreshAllSubscriptions() }
                .getOrDefault(emptyList())
            val anyChanged = results.any { it.getOrNull()?.changed == true }
            val successCount = results.count { it.isSuccess }
            val failCount = results.count { it.isFailure }
            val firstError = results.firstNotNullOfOrNull { it.exceptionOrNull() }
            if (anyChanged) {
                tunnelManager.onSubscriptionsUpdated(changed = true)
            }
            transient.update {
                it.copy(
                    isRefreshing = false,
                    refreshingSubscriptionIds = it.refreshingSubscriptionIds - allSubIds,
                    errorInfo = firstError?.let { err -> buildErrorInfo(err, canRetry = true) },
                    feedbackMessage = when {
                        results.isEmpty() -> "Нет URL-подписок для обновления"
                        failCount == 0 -> "Обновлено подписок: $successCount"
                        else -> if (successCount > 0) "Обновлено: $successCount, ошибок: $failCount" else null
                    }
                )
            }
        }
    }

    fun deleteSubscription(subscriptionId: String) {
        viewModelScope.launch {
            runCatching { subscriptionRepository.deleteSubscription(subscriptionId) }
            transient.update { it.copy(feedbackMessage = "Подписка удалена") }
        }
    }

    fun deleteCustomDnsServer(server: ServerNode) {
        if (!server.isDnsOnly) return
        viewModelScope.launch {
            val activeId = (tunnelManager.connectionState.value as? ConnectionState.Connected)?.server?.id
                ?: (tunnelManager.connectionState.value as? ConnectionState.Connecting)?.targetServer?.id
            if (activeId == server.id) {
                tunnelManager.disconnect()
            }
            runCatching { subscriptionRepository.deleteCustomDnsServer(server.id) }
            transient.update { state ->
                val resetFilter = if (state.filter == ServerFilter.DNS && uiState.value.customDnsServers.size <= 1) {
                    ServerFilter.ALL
                } else {
                    state.filter
                }
                state.copy(
                    filter = resetFilter,
                    errorInfo = null,
                    feedbackMessage = "DNS-сервер «${server.name}» удалён"
                )
            }
        }
    }

    fun pingAllServers() {
        val currentServers = uiState.value.servers
        if (currentServers.isEmpty() || transient.value.isPingingAll) return
        viewModelScope.launch {
            transient.update { it.copy(isPingingAll = true) }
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
            val results = try {
                runCatching {
                    autoSelectServerUseCase.pingAllServers(currentServers) { serverId, latency ->
                        pendingLatencies[serverId] = latency
                    }
                }.getOrDefault(emptyMap())
            } finally {
                flushJob.cancel()
                if (pendingLatencies.isNotEmpty()) {
                    runCatching {
                        subscriptionRepository.updateServerLatenciesBatch(HashMap(pendingLatencies))
                    }
                }
            }
            val reachable = results.values.count { it > 0L }
            transient.update {
                it.copy(
                    isPingingAll = false,
                    feedbackMessage = "Замер завершён: доступно $reachable из ${currentServers.size}"
                )
            }
        }
    }

    private fun buildErrorInfo(err: Throwable, canRetry: Boolean): SubscriptionErrorInfo {
        val fetchEx = err as? SubscriptionFetchException
        return SubscriptionErrorInfo(
            message = err.localizedMessage ?: "Не удалось загрузить подписку",
            finalUrl = fetchEx?.finalUrl,
            responsePreview = fetchEx?.responsePreview?.takeIf { it.isNotBlank() },
            canRetry = canRetry
        )
    }
}
