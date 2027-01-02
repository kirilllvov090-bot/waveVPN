package com.wavevpn.app.data.repository

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.wavevpn.app.data.local.ServerDao
import com.wavevpn.app.data.local.SubscriptionDao
import com.wavevpn.app.data.local.toDomain
import com.wavevpn.app.data.local.toEntity
import com.wavevpn.app.domain.model.InstalledAppInfo
import com.wavevpn.app.domain.model.IpInfo
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.Subscription
import com.wavevpn.app.domain.parser.CountryDetector
import com.wavevpn.app.domain.parser.CustomDnsParser
import com.wavevpn.app.domain.parser.SubscriptionParser
import com.wavevpn.app.vpn.Socks5hPlaceholderDns
import com.wavevpn.app.vpn.Socks5hSocketFactory
import com.wavevpn.app.vpn.XrayCoreWrapper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import timber.log.Timber
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

data class SubscriptionSyncResult(
    val subscription: Subscription,
    val servers: List<ServerNode>,
    val changed: Boolean
)

class SubscriptionFetchException(
    message: String,
    val finalUrl: String? = null,
    val responsePreview: String? = null,
    val httpCode: Int? = null
) : IOException(message)

@Singleton
class SubscriptionRepository @Inject constructor(
    private val subscriptionDao: SubscriptionDao,
    private val serverDao: ServerDao,
    private val settingsDataStore: com.wavevpn.app.data.preferences.SettingsDataStore,
    private val okHttpClient: OkHttpClient,
    private val parser: SubscriptionParser,
    private val xrayCoreWrapper: XrayCoreWrapper
) {
    companion object {
        private const val SUBPARSE_TAG = "SUBPARSE"
        private val CLIENT_PROFILES = listOf(
            "Happ/2.5.0/Android",
            "v2RayTun/3.12.0",
            "HiddifyNext/2.5.7 (android)",
            "v2rayNG/1.9.16"
        )

        /**
         * Canonical server name key used to preserve Favorites & manual selection
         * across subscription refreshes even when server host/port/UUID/params rotate.
         */
        fun normalizeServerName(name: String): String =
            name.trim().replace(Regex("\\s+"), " ").lowercase()
    }

    private val syncMutex = Mutex()
    private val _isSyncingFlow = MutableStateFlow(false)
    val isSyncingFlow: StateFlow<Boolean> = _isSyncingFlow.asStateFlow()

    private val _serversUpdatedEvents = MutableSharedFlow<Long>(extraBufferCapacity = 1)
    val serversUpdatedEvents: SharedFlow<Long> = _serversUpdatedEvents.asSharedFlow()

    @Volatile
    private var lastAppOpenSyncMs: Long = 0L

    val subscriptionsFlow: Flow<List<Subscription>> =
        subscriptionDao.observeAll().map { list -> list.map { it.toDomain() } }

    val serversFlow: Flow<List<ServerNode>> =
        serverDao.observeAll().map { list -> list.map { it.toDomain() } }

    suspend fun getAllServers(): List<ServerNode> =
        serverDao.getAll().map { it.toDomain() }

    suspend fun getServerById(id: String): ServerNode? =
        serverDao.getById(id)?.toDomain()

    suspend fun findServerByNormalizedName(name: String): ServerNode? {
        val target = normalizeServerName(name)
        if (target.isBlank()) return null
        return serverDao.getAll()
            .map { it.toDomain() }
            .firstOrNull { normalizeServerName(it.name) == target }
    }

    suspend fun updateServerLatency(serverId: String, latencyMs: Long) {
        serverDao.updateLatency(serverId, latencyMs, System.currentTimeMillis())
    }

    suspend fun updateServerLatenciesBatch(updates: Map<String, Long>) {
        if (updates.isEmpty()) return
        serverDao.updateLatenciesBatch(updates, System.currentTimeMillis())
    }

    suspend fun setServerFavorite(serverId: String, isFavorite: Boolean) = withContext(Dispatchers.IO) {
        val server = serverDao.getById(serverId)?.toDomain()
        serverDao.updateFavorite(serverId, isFavorite)
        if (server != null) {
            val normalized = normalizeServerName(server.name)
            val endpointKey = server.favoriteEndpointKey
            settingsDataStore.setFavoriteServer(
                normalizedName = normalized,
                endpointKey = endpointKey,
                isFavorite = isFavorite
            )
            // Keep any duplicate-named or same-endpoint nodes across subscriptions in sync too
            serverDao.getAll()
                .map { it.toDomain() }
                .filter { sibling ->
                    sibling.id != serverId && (
                        (normalized.isNotBlank() && normalizeServerName(sibling.name) == normalized) ||
                            (endpointKey.isNotBlank() && sibling.favoriteEndpointKey == endpointKey)
                        )
                }
                .forEach { sibling -> serverDao.updateFavorite(sibling.id, isFavorite) }
        }
    }

    /**
     * Toggles membership in the independent second Favorites folder ("Избранное 2").
     * Does not intersect with or modify the primary Favorites list.
     */
    suspend fun setServerFavorite2(server: ServerNode, isFavorite2: Boolean) = withContext(Dispatchers.IO) {
        settingsDataStore.setFavorite2Server(
            server = server,
            isFavorite2 = isFavorite2
        )
    }

    /**
     * Atomically toggles membership in "Избранное 2" and returns the new membership state.
     */
    suspend fun toggleServerFavorite2(server: ServerNode): Boolean = withContext(Dispatchers.IO) {
        settingsDataStore.toggleFavorite2Server(server)
    }

    fun isValidSubscriptionUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) return false
        return runCatching {
            val uri = URI(trimmed)
            !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }

    suspend fun addSubscriptionFromUrl(
        url: String,
        customName: String? = null
    ): Result<SubscriptionSyncResult> = withContext(Dispatchers.IO) {
        val trimmedUrl = url.trim()
        if (!isValidSubscriptionUrl(trimmedUrl)) {
            return@withContext Result.failure(
                IllegalArgumentException("Некорректный URL подписки. Используйте http:// или https://")
            )
        }
        val id = UUID.randomUUID().toString()
        val fallbackName = customName?.trim()?.takeIf { it.isNotBlank() }
            ?: runCatching { URI(trimmedUrl).host ?: "Подписка" }.getOrDefault("Подписка")
        val draft = Subscription(
            id = id,
            name = fallbackName,
            url = trimmedUrl,
            lastUpdated = System.currentTimeMillis()
        )
        fetchAndPersist(draft, preferredName = customName?.trim()?.takeIf { it.isNotBlank() })
    }

    suspend fun importRawConfig(
        rawContent: String,
        name: String = "Импорт конфигурации"
    ): Result<SubscriptionSyncResult> = withContext(Dispatchers.IO) {
        runCatching {
            val id = UUID.randomUUID().toString()
            val result = parser.parseWithDiagnostics(rawContent, id)
            val parsed = filterOutPlaceholders(result.servers)
            if (parsed.isEmpty()) {
                throw IllegalArgumentException(
                    "Найдены только служебные заглушки (0.0.0.0:1): ${result.servers.joinToString(" • ") { it.name }}"
                )
            }
            val savedFavoriteNames = settingsDataStore.getFavoriteServerNames()
            val savedFavoriteEndpoints = settingsDataStore.getFavoriteServerEndpoints()
            val healedNames = mutableSetOf<String>()
            val healedEndpoints = mutableSetOf<String>()
            val mergedParsed = parsed.map { node ->
                val norm = normalizeServerName(node.name)
                val endpoint = node.favoriteEndpointKey
                val isFav = (norm.isNotBlank() && norm in savedFavoriteNames) ||
                    (endpoint.isNotBlank() && endpoint in savedFavoriteEndpoints) ||
                    (norm.isNotBlank() && savedFavoriteNames.any { saved ->
                        ServerNode.isFuzzyFavoriteNameMatch(saved, norm)
                    })
                if (isFav) {
                    if (norm.isNotBlank() && norm !in savedFavoriteNames) healedNames.add(norm)
                    if (endpoint.isNotBlank() && endpoint !in savedFavoriteEndpoints) healedEndpoints.add(endpoint)
                    node.copy(isFavorite = true)
                } else node
            }
            if (healedNames.isNotEmpty() || healedEndpoints.isNotEmpty()) {
                settingsDataStore.mergeFavoriteServerKeys(healedNames, healedEndpoints)
            }
            val sub = Subscription(
                id = id,
                name = name.ifBlank { "Локальный импорт" },
                url = "local://import/${id.take(8)}",
                lastUpdated = System.currentTimeMillis(),
                serverCount = mergedParsed.size,
                autoUpdateEnabled = false
            )
            subscriptionDao.upsert(sub.toEntity())
            serverDao.upsertAll(mergedParsed.map { it.toEntity() })
            SubscriptionSyncResult(sub, mergedParsed, changed = true)
        }
    }

    suspend fun refreshSubscription(subscriptionId: String): Result<SubscriptionSyncResult> =
        withContext(Dispatchers.IO) {
            val existing = subscriptionDao.getById(subscriptionId)?.toDomain()
                ?: return@withContext Result.failure(IllegalStateException("Подписка не найдена"))
            if (!isValidSubscriptionUrl(existing.url)) {
                return@withContext Result.success(
                    SubscriptionSyncResult(
                        subscription = existing,
                        servers = serverDao.getBySubscription(subscriptionId).map { it.toDomain() },
                        changed = false
                    )
                )
            }
            val result = fetchAndPersist(existing, preferredName = existing.name)
            if (result.isSuccess) {
                _serversUpdatedEvents.tryEmit(System.currentTimeMillis())
            }
            result
        }

    suspend fun refreshAllSubscriptions(): List<Result<SubscriptionSyncResult>> =
        withContext(Dispatchers.IO) {
            syncMutex.withLock {
                _isSyncingFlow.value = true
                try {
                    val subs = subscriptionDao.getAll().map { it.toDomain() }
                        .filter { it.autoUpdateEnabled && isValidSubscriptionUrl(it.url) }
                    val results = subs.map { sub -> fetchAndPersist(sub, preferredName = sub.name) }
                    lastAppOpenSyncMs = System.currentTimeMillis()
                    if (results.any { it.isSuccess }) {
                        _serversUpdatedEvents.tryEmit(System.currentTimeMillis())
                    }
                    results
                } finally {
                    _isSyncingFlow.value = false
                }
            }
        }

    /**
     * Automatically refreshes all enabled URL subscriptions when the user opens or returns to the app,
     * debounced so configuration changes / rapid switches do not spam duplicate network requests.
     */
    suspend fun refreshOnAppOpenIfNeeded(minIntervalMs: Long = 60_000L): List<Result<SubscriptionSyncResult>> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            if (lastAppOpenSyncMs > 0L && (now - lastAppOpenSyncMs) < minIntervalMs) {
                return@withContext emptyList()
            }
            refreshAllSubscriptions()
        }

    suspend fun deleteSubscription(subscriptionId: String) = withContext(Dispatchers.IO) {
        serverDao.deleteBySubscription(subscriptionId)
        subscriptionDao.deleteById(subscriptionId)
    }

    suspend fun deleteServer(serverId: String) = withContext(Dispatchers.IO) {
        serverDao.deleteById(serverId)
    }

    suspend fun addCustomDnsServer(
        rawAddress: String,
        customName: String = ""
    ): Result<ServerNode> = withContext(Dispatchers.IO) {
        val parsed = CustomDnsParser.parse(rawAddress).getOrElse { err ->
            return@withContext Result.failure(err)
        }
        val existingNodes = serverDao.getBySubscription(CustomDnsParser.CUSTOM_DNS_SUBSCRIPTION_ID)
            .map { it.toDomain() }
        val duplicate = existingNodes.firstOrNull {
            it.rawUri.equals(parsed.canonicalUri, ignoreCase = true)
        }
        if (duplicate != null) {
            return@withContext Result.failure(
                IllegalArgumentException("Этот DNS-сервер уже добавлен («${duplicate.name}»)")
            )
        }
        val node = CustomDnsParser.toServerNode(
            parsed = parsed,
            customName = customName
        )
        val now = System.currentTimeMillis()
        val parentSub = Subscription(
            id = CustomDnsParser.CUSTOM_DNS_SUBSCRIPTION_ID,
            name = "Свои DNS-серверы",
            url = "local://custom-dns",
            lastUpdated = now,
            serverCount = existingNodes.size + 1,
            autoUpdateEnabled = false
        )
        subscriptionDao.upsert(parentSub.toEntity())
        serverDao.upsertAll(listOf(node.toEntity()))
        _serversUpdatedEvents.tryEmit(now)
        Result.success(node)
    }

    suspend fun deleteCustomDnsServer(serverId: String) = withContext(Dispatchers.IO) {
        val target = serverDao.getById(serverId)?.toDomain()
        serverDao.deleteById(serverId)
        if (target != null) {
            if (target.isFavorite) {
                runCatching {
                    settingsDataStore.setFavoriteServer(
                        normalizedName = normalizeServerName(target.name),
                        endpointKey = target.favoriteEndpointKey,
                        isFavorite = false
                    )
                }
            }
            runCatching { settingsDataStore.setFavorite2Server(target, isFavorite2 = false) }
        }
        val remaining = serverDao.getBySubscription(CustomDnsParser.CUSTOM_DNS_SUBSCRIPTION_ID)
        if (remaining.isEmpty()) {
            subscriptionDao.deleteById(CustomDnsParser.CUSTOM_DNS_SUBSCRIPTION_ID)
        } else {
            val existingSub = subscriptionDao.getById(CustomDnsParser.CUSTOM_DNS_SUBSCRIPTION_ID)?.toDomain()
            if (existingSub != null) {
                subscriptionDao.upsert(
                    existingSub.copy(
                        serverCount = remaining.size,
                        lastUpdated = System.currentTimeMillis()
                    ).toEntity()
                )
            }
        }
        _serversUpdatedEvents.tryEmit(System.currentTimeMillis())
    }

    private data class AttemptPayload(
        val nodes: List<ServerNode>,
        val userInfoHeader: String?,
        val profileTitleHeader: String?,
        val finalUrl: String,
        val formatDetected: String,
        val lineCount: Int
    )

    private suspend fun fetchAndPersist(
        base: Subscription,
        preferredName: String?
    ): Result<SubscriptionSyncResult> {
        return try {
            val settings = settingsDataStore.getCurrentSettings()
            val hwid = if (settings.sendHwid) settingsDataStore.getOrCreateDeviceHwid() else null
            val deviceOs = "Android"
            val osVersion = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: "14"
            val deviceModel = listOf(Build.MANUFACTURER, Build.MODEL)
                .filter { !it.isNullOrBlank() }
                .joinToString(" ")
                .ifBlank { "Android Device" }

            var winningPayload: AttemptPayload? = null
            var lastFailure: Exception? = null
            var placeholderOnlySummary: String? = null
            var lastFinalUrl: String? = null

            val directClient = okHttpClient
            val tunnelFallbackPort = xrayCoreWrapper.activeSocksPort
            val clientsToTry = buildList {
                add(false to directClient)
                if (tunnelFallbackPort > 0 && xrayCoreWrapper.isCoreHealthy()) {
                    add(true to buildVpnTunnelSubscriptionClient(tunnelFallbackPort))
                }
            }

            clientLoop@ for ((viaVpnTunnel, client) in clientsToTry) {
                var hadTransportFailure = false
                for (userAgent in CLIENT_PROFILES) {
                    currentCoroutineContext().ensureActive()
                    val reqBuilder = Request.Builder()
                        .url(base.url)
                        .header("User-Agent", userAgent)
                        .header("Accept", "*/*")

                    if (hwid != null) {
                        reqBuilder
                            .header("x-hwid", hwid)
                            .header("x-device-os", deviceOs)
                            .header("x-ver-os", osVersion)
                            .header("x-device-model", deviceModel)
                    }

                    var stopTryingOtherAgents = false
                    try {
                        executeCallCancellable(client, reqBuilder.build()).use { response ->
                            val finalUrl = response.request.url.toString()
                            lastFinalUrl = finalUrl
                            val httpCode = response.code
                            val contentType = response.header("Content-Type").orEmpty()
                            val hwidMaxReached = response.header("x-hwid-max-devices-reached")
                                ?.equals("true", ignoreCase = true) == true
                            val body = response.body?.string().orEmpty()

                            android.util.Log.d(
                                SUBPARSE_TAG,
                                "ua=$userAgent viaVpn=$viaVpnTunnel hwid=${hwid != null} finalUrl=$finalUrl code=$httpCode type=$contentType len=${body.length} maxDev=$hwidMaxReached"
                            )

                            if (hwidMaxReached) {
                                lastFailure = SubscriptionFetchException(
                                    message = "Превышен лимит устройств по HWID для этой подписки. Удалите старое устройство в личном кабинете провайдера.",
                                    finalUrl = finalUrl,
                                    responsePreview = "x-hwid: ${hwid ?: "выкл"}",
                                    httpCode = httpCode
                                )
                                stopTryingOtherAgents = true
                                return@use
                            }

                            if (httpCode != 200) {
                                val snippet = body.take(200).trim()
                                lastFailure = SubscriptionFetchException(
                                    message = "HTTP $httpCode при загрузке подписки" +
                                        if (snippet.isNotEmpty()) ": $snippet" else "",
                                    finalUrl = finalUrl,
                                    responsePreview = body.take(300),
                                    httpCode = httpCode
                                )
                                // 401/404/410/429 are definitive server responses, not User-Agent mismatches
                                if (httpCode in setOf(401, 404, 410, 429)) {
                                    stopTryingOtherAgents = true
                                }
                                return@use
                            }

                            if (body.contains("<html", ignoreCase = true) ||
                                body.contains("<!DOCTYPE", ignoreCase = true)
                            ) {
                                android.util.Log.w(SUBPARSE_TAG, "HTML response for ua=$userAgent from $finalUrl")
                                lastFailure = SubscriptionFetchException(
                                    message = "Ссылка вернула HTML-страницу. Это не подписка, а лендинг/редирект. Проверь URL в браузере.",
                                    finalUrl = finalUrl,
                                    responsePreview = body.take(300),
                                    httpCode = httpCode
                                )
                                return@use
                            }

                            val parseResult = try {
                                parser.parseWithDiagnostics(
                                    rawContent = body,
                                    subscriptionId = base.id,
                                    contentType = contentType
                                )
                            } catch (htmlEx: com.wavevpn.app.domain.parser.SubscriptionHtmlException) {
                                lastFailure = SubscriptionFetchException(
                                    message = htmlEx.message
                                        ?: "Ссылка вернула HTML-страницу. Это не подписка, а лендинг/редирект. Проверь URL в браузере.",
                                    finalUrl = finalUrl,
                                    responsePreview = htmlEx.preview.ifBlank { body.take(300) },
                                    httpCode = httpCode
                                )
                                return@use
                            }

                            val realNodes = filterOutPlaceholders(parseResult.servers)
                            android.util.Log.d(
                                SUBPARSE_TAG,
                                "ua=$userAgent viaVpn=$viaVpnTunnel format=${parseResult.formatDetected} lines=${parseResult.lineCount} total=${parseResult.servers.size} real=${realNodes.size}"
                            )

                            if (realNodes.isNotEmpty()) {
                                winningPayload = AttemptPayload(
                                    nodes = realNodes,
                                    userInfoHeader = response.header("Subscription-Userinfo"),
                                    profileTitleHeader = response.header("Profile-Title"),
                                    finalUrl = finalUrl,
                                    formatDetected = parseResult.formatDetected,
                                    lineCount = parseResult.lineCount
                                )
                            } else {
                                // Panel returned only dummy 0.0.0.0:1 warning entries -> try next client User-Agent profile
                                placeholderOnlySummary = parseResult.servers.joinToString(" ") { it.name }
                                android.util.Log.w(
                                    SUBPARSE_TAG,
                                    "ua=$userAgent returned only placeholder nodes (0.0.0.0:1): $placeholderOnlySummary"
                                )
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        android.util.Log.w(SUBPARSE_TAG, "ua=$userAgent viaVpn=$viaVpnTunnel attempt failed: ${e.message}")
                        lastFailure = e
                        if (isTransportFailure(e)) {
                            // Don't waste 4x timeout trying 3 more User-Agents on a blocked/offline transport
                            hadTransportFailure = true
                            break
                        }
                    }

                    if (winningPayload != null) break@clientLoop
                    if (stopTryingOtherAgents) break@clientLoop
                }
                // Only fall back to VPN SOCKS5h tunnel if the direct request hit a transport/DPI/DNS block
                if (!hadTransportFailure) break@clientLoop
            }

            val payload = winningPayload
            if (payload == null) {
                val failure = if (placeholderOnlySummary != null) {
                    val hint = if (!settings.sendHwid) {
                        "Включите «Передачу HWID» в Настройках и повторите обновление."
                    } else {
                        "Панель вернула служебное сообщение вместо серверов (проверьте лимит устройств HWID в личном кабинете): $placeholderOnlySummary"
                    }
                    SubscriptionFetchException(
                        message = hint,
                        finalUrl = lastFinalUrl,
                        responsePreview = placeholderOnlySummary,
                        httpCode = 200
                    )
                } else {
                    lastFailure ?: IOException("Не удалось загрузить подписку")
                }
                val errText = failure.localizedMessage ?: "Ошибка загрузки подписки"
                if (subscriptionDao.getById(base.id) != null) {
                    subscriptionDao.upsert(base.copy(lastError = errText).toEntity())
                }
                return Result.failure(failure)
            }

            val parsedNodes = payload.nodes
            val userInfo = parser.parseUserInfoHeader(payload.userInfoHeader)
            val headerTitle = parser.parseProfileTitleHeader(payload.profileTitleHeader)
            val previousNodes = serverDao.getBySubscription(base.id).map { it.toDomain() }
            val previousById = previousNodes.associateBy { it.id }
            val previousByName = previousNodes
                .filter { normalizeServerName(it.name).isNotBlank() }
                .associateBy { normalizeServerName(it.name) }
            val previousByEndpoint = previousNodes
                .filter { it.favoriteEndpointKey.isNotBlank() }
                .associateBy { it.favoriteEndpointKey }

            // Preserve favorites across BOTH endpoint rotations AND minor server name edits (added/changed 1-2 chars/emojis/tags)
            val previousFavNodes = previousNodes.filter { it.isFavorite }
            val previousFavNames = previousFavNodes
                .map { normalizeServerName(it.name) }
                .filter { it.isNotBlank() }
                .toSet()
            val previousFavEndpoints = previousFavNodes
                .map { it.favoriteEndpointKey }
                .filter { it.isNotBlank() }
                .toSet()
            if (previousFavNames.isNotEmpty() || previousFavEndpoints.isNotEmpty()) {
                settingsDataStore.mergeFavoriteServerKeys(previousFavNames, previousFavEndpoints)
            }
            val allFavoriteNames = settingsDataStore.getFavoriteServerNames() + previousFavNames
            val allFavoriteEndpoints = settingsDataStore.getFavoriteServerEndpoints() + previousFavEndpoints

            val healedFavoriteNames = mutableSetOf<String>()
            val healedFavoriteEndpoints = mutableSetOf<String>()

            val mergedNodes = parsedNodes.map { node ->
                val normName = normalizeServerName(node.name)
                val endpointKey = node.favoriteEndpointKey
                val prev = previousById[node.id]
                    ?: previousByEndpoint[endpointKey]
                    ?: previousByName[normName]
                    ?: previousNodes.firstOrNull { ServerNode.isFuzzyFavoriteNameMatch(it.name, node.name) }

                val matchedByExactName = normName.isNotBlank() && normName in allFavoriteNames
                val matchedByEndpoint = endpointKey.isNotBlank() && endpointKey in allFavoriteEndpoints
                val matchedByFuzzyName = !matchedByExactName && !matchedByEndpoint &&
                    normName.isNotBlank() &&
                    allFavoriteNames.any { saved -> ServerNode.isFuzzyFavoriteNameMatch(saved, normName) }

                val isFavorite = matchedByExactName ||
                    matchedByEndpoint ||
                    matchedByFuzzyName ||
                    (prev?.isFavorite == true)

                if (isFavorite) {
                    if (normName.isNotBlank() && normName !in allFavoriteNames) {
                        healedFavoriteNames.add(normName)
                    }
                    if (endpointKey.isNotBlank() && endpointKey !in allFavoriteEndpoints) {
                        healedFavoriteEndpoints.add(endpointKey)
                    }
                }

                node.copy(
                    latencyMs = prev?.latencyMs ?: node.latencyMs,
                    lastTestedAt = prev?.lastTestedAt ?: node.lastTestedAt,
                    isFavorite = isFavorite
                )
            }

            // Self-heal renamed/rotated favorite keys so future refreshes match immediately too
            if (healedFavoriteNames.isNotEmpty() || healedFavoriteEndpoints.isNotEmpty()) {
                settingsDataStore.mergeFavoriteServerKeys(healedFavoriteNames, healedFavoriteEndpoints)
            }

            // Preserve & heal Favorites 2 strictly 1-to-1 across subscription refreshes.
            // Entries are NEVER deleted when a server is temporarily missing (e.g., flaky network/panel),
            // so servers never disappear from Favorite 2 and automatically re-bind when they return.
            val savedFav2Entries = settingsDataStore.getFavorite2Entries()
            val savedFav2Ids = settingsDataStore.getFavorite2ServerIds()
            val savedFav2Names = settingsDataStore.getFavorite2ServerNames()
            val savedFav2Endpoints = settingsDataStore.getFavorite2ServerEndpoints()
            if (savedFav2Entries.isNotEmpty() || savedFav2Ids.isNotEmpty() || savedFav2Names.isNotEmpty() || savedFav2Endpoints.isNotEmpty()) {
                val mergedById = mergedNodes.associateBy { it.id }
                val claimedNewIds = HashSet<String>()
                val endpointCounts = mergedNodes
                    .mapNotNull { it.favoriteEndpointKey.takeIf { key -> key.isNotBlank() } }
                    .groupingBy { it }
                    .eachCount()

                // First claim any existing Favorite2Entry whose ID is still present in mergedNodes
                val updatedEntries = savedFav2Entries.map { entry ->
                    val direct = mergedById[entry.id]
                    if (direct != null) {
                        claimedNewIds.add(direct.id)
                        entry.copy(
                            normalizedName = direct.normalizedName.ifBlank { entry.normalizedName },
                            endpointKey = direct.favoriteEndpointKey.ifBlank { entry.endpointKey }
                        )
                    } else {
                        entry
                    }
                }.toMutableList()

                // 1) Heal any Favorite2Entry from this subscription whose ID rotated on refresh (strictly 1-to-1)
                for (i in updatedEntries.indices) {
                    val entry = updatedEntries[i]
                    if (entry.id in mergedById) continue
                    val oldNode = previousById[entry.id]
                    val targetNorm = oldNode?.normalizedName?.takeIf { it.isNotBlank() } ?: entry.normalizedName
                    val targetEndpoint = oldNode?.favoriteEndpointKey?.takeIf { it.isNotBlank() } ?: entry.endpointKey
                    val remapped = mergedNodes.firstOrNull { candidate ->
                        candidate.id !in claimedNewIds && oldNode != null && candidate.rawUri == oldNode.rawUri
                    } ?: mergedNodes.firstOrNull { candidate ->
                        candidate.id !in claimedNewIds &&
                            targetNorm.isNotBlank() &&
                            candidate.normalizedName == targetNorm
                    } ?: mergedNodes.firstOrNull { candidate ->
                        candidate.id !in claimedNewIds &&
                            targetEndpoint.isNotBlank() &&
                            (endpointCounts[targetEndpoint] ?: 0) == 1 &&
                            candidate.favoriteEndpointKey == targetEndpoint
                    } ?: mergedNodes.firstOrNull { candidate ->
                        candidate.id !in claimedNewIds &&
                            targetNorm.isNotBlank() &&
                            ServerNode.isFuzzyFavoriteNameMatch(candidate.name, targetNorm)
                    }
                    if (remapped != null) {
                        claimedNewIds.add(remapped.id)
                        updatedEntries[i] = com.wavevpn.app.domain.model.Favorite2Entry(
                            id = remapped.id,
                            normalizedName = remapped.normalizedName,
                            endpointKey = remapped.favoriteEndpointKey
                        )
                    }
                    // If remapped == null, KEEP the existing entry intact so it never disappears on flaky refresh!
                }

                // 2) Migrate legacy savedFav2Ids into structured Favorite2Entry records
                val legacyIdsToRemove = mutableSetOf<String>()
                savedFav2Ids.forEach { legacyId ->
                    val direct = mergedById[legacyId]
                    val oldNode = previousById[legacyId]
                    val target = direct ?: oldNode?.let { old ->
                        mergedNodes.firstOrNull { c -> c.id !in claimedNewIds && c.rawUri == old.rawUri }
                            ?: mergedNodes.firstOrNull { c -> c.id !in claimedNewIds && c.normalizedName == old.normalizedName }
                    }
                    if (target != null && target.id !in claimedNewIds) {
                        claimedNewIds.add(target.id)
                        if (updatedEntries.none { it.id == target.id }) {
                            updatedEntries.add(
                                com.wavevpn.app.domain.model.Favorite2Entry(
                                    id = target.id,
                                    normalizedName = target.normalizedName,
                                    endpointKey = target.favoriteEndpointKey
                                )
                            )
                        }
                        legacyIdsToRemove.add(legacyId)
                    }
                }

                // 3) Migrate legacy savedFav2Names into structured Favorite2Entry records (at most 1 per name)
                val legacyNamesToRemove = mutableSetOf<String>()
                savedFav2Names.forEach { legacyName ->
                    val normLegacy = normalizeServerName(legacyName)
                    if (normLegacy.isNotBlank()) {
                        val match = mergedNodes.firstOrNull { candidate ->
                            candidate.id !in claimedNewIds && candidate.normalizedName == normLegacy
                        }
                        if (match != null) {
                            claimedNewIds.add(match.id)
                            if (updatedEntries.none { it.id == match.id }) {
                                updatedEntries.add(
                                    com.wavevpn.app.domain.model.Favorite2Entry(
                                        id = match.id,
                                        normalizedName = match.normalizedName,
                                        endpointKey = match.favoriteEndpointKey
                                    )
                                )
                            }
                            legacyNamesToRemove.add(legacyName)
                        }
                    }
                }

                if (updatedEntries != savedFav2Entries ||
                    legacyIdsToRemove.isNotEmpty() ||
                    legacyNamesToRemove.isNotEmpty() ||
                    savedFav2Endpoints.isNotEmpty()
                ) {
                    settingsDataStore.saveHealedFavorite2State(
                        entries = updatedEntries,
                        legacyIdsToRemove = legacyIdsToRemove,
                        legacyNamesToRemove = legacyNamesToRemove,
                        clearLegacyEndpoints = savedFav2Endpoints.isNotEmpty()
                    )
                }
            }

            // Also remap manually selected server ID by endpoint, normalized name, or fuzzy name if its config/ID rotated
            val selectedId = settings.selectedServerId
            if (selectedId != null && mergedNodes.none { it.id == selectedId }) {
                val oldSelected = previousById[selectedId]
                if (oldSelected != null) {
                    val normSelected = normalizeServerName(oldSelected.name)
                    val oldEndpoint = oldSelected.favoriteEndpointKey
                    val remapped = mergedNodes.firstOrNull {
                        oldEndpoint.isNotBlank() && it.favoriteEndpointKey == oldEndpoint
                    } ?: mergedNodes.firstOrNull {
                        normalizeServerName(it.name) == normSelected
                    } ?: mergedNodes.firstOrNull {
                        ServerNode.isFuzzyFavoriteNameMatch(it.name, oldSelected.name)
                    }
                    if (remapped != null) {
                        settingsDataStore.setSelectionMode(settings.selectionMode, remapped.id)
                    }
                }
            }

            val changed = previousNodes.map { it.id to it.rawUri } != mergedNodes.map { it.id to it.rawUri }
            val resolvedName = preferredName ?: headerTitle ?: base.name
            val updatedSub = base.copy(
                name = resolvedName,
                lastUpdated = System.currentTimeMillis(),
                uploadBytes = userInfo.uploadBytes,
                downloadBytes = userInfo.downloadBytes,
                totalBytes = userInfo.totalBytes,
                expireTimestamp = userInfo.expireTimestamp,
                serverCount = mergedNodes.size,
                lastError = if (userInfo.expireTimestamp > 0L && userInfo.expireTimestamp * 1000L < System.currentTimeMillis()) {
                    "Срок действия подписки истёк"
                } else null
            )

            subscriptionDao.upsert(updatedSub.toEntity())
            serverDao.replaceSubscriptionServersInPlace(base.id, mergedNodes.map { it.toEntity() })

            Timber.d("Synced subscription %s: %d real nodes (changed=%s)", resolvedName, mergedNodes.size, changed)
            Result.success(SubscriptionSyncResult(updatedSub, mergedNodes, changed))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.w(e, "Failed to sync subscription %s", base.url)
            android.util.Log.e(SUBPARSE_TAG, "Sync exception for ${base.url}: ${e.message}", e)
            val errMsg = e.localizedMessage ?: "Ошибка сети при обновлении подписки"
            if (subscriptionDao.getById(base.id) != null) {
                subscriptionDao.upsert(base.copy(lastError = errMsg).toEntity())
            }
            Result.failure(e)
        }
    }

    private fun buildVpnTunnelSubscriptionClient(socksPort: Int): OkHttpClient =
        okHttpClient.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .proxy(Proxy.NO_PROXY)
            .dns(Socks5hPlaceholderDns)
            .socketFactory(Socks5hSocketFactory(socksPort = socksPort))
            .build()

    private fun isTransportFailure(e: Throwable): Boolean =
        e is java.net.UnknownHostException ||
            e is java.net.ConnectException ||
            e is java.net.SocketTimeoutException ||
            e is javax.net.ssl.SSLException ||
            e is java.net.NoRouteToHostException ||
            e is java.net.SocketException

    private suspend fun executeCallCancellable(client: OkHttpClient, request: Request): okhttp3.Response =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: okhttp3.Response) {
                    if (cont.isActive) {
                        cont.resumeWith(Result.success(response))
                    } else {
                        runCatching { response.close() }
                    }
                }
            })
        }

    private fun filterOutPlaceholders(nodes: List<ServerNode>): List<ServerNode> =
        nodes.filterNot { node ->
            val host = node.address.trim().lowercase()
            host == "0.0.0.0" ||
                host == "127.0.0.1" ||
                host == "::" ||
                host == "::1" ||
                host == "localhost" ||
                (node.port <= 1 && (host.startsWith("0.") || host.startsWith("127.")))
        }
}

@Singleton
class IpCheckRepository @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val xrayCoreWrapper: XrayCoreWrapper
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    companion object {
        private const val IP_CHECK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }

    /**
     * Checks the current public IP reliably for all tunnel engines & auto-select profiles:
     * - When VPN is active (Xray-core, including composite `burstObservatory` auto-select profiles):
     *   routes requests via our RFC 1928 [Socks5hSocketFactory] (`ATYP=DOMAINNAME`) +
     *   [Socks5hPlaceholderDns] directly to `127.0.0.1:<activeSocksPort>`. ZERO local DNS queries
     *   occur outside the tunnel (preventing mobile carrier / whitelist DNS failures) and Android's
     *   buggy `SocksSocketImpl` is bypassed completely.
     * - Races VPN-friendly HTTPS GeoIP endpoints in 2 fast parallel waves (including literal
     *   `1.1.1.1/cdn-cgi/trace` fallback) and performs 1 warmup retry if a composite auto-select
     *   profile just finished connecting.
     * - When VPN is active (AmneziaWG) or disconnected: uses a fresh non-pooled direct client.
     */
    suspend fun fetchCurrentIp(isVpnActive: Boolean): Result<IpInfo> = withContext(Dispatchers.IO) {
        val attempts = if (isVpnActive) 2 else 1
        var lastError: Throwable? = null

        for (attempt in 1..attempts) {
            currentCoroutineContext().ensureActive()
            val client = buildClientForCheck(isVpnActive)
            val wave1 = raceIpProviders(
                listOf(
                    { fetchFromIpWhoIs(client, isVpnActive) },
                    { fetchFromIpSb(client, isVpnActive) },
                    { fetchFromIpInfo(client, isVpnActive) }
                )
            )
            if (wave1.isSuccess) return@withContext wave1

            currentCoroutineContext().ensureActive()
            val wave2 = raceIpProviders(
                listOf(
                    { fetchFromGeoJs(client, isVpnActive) },
                    { fetchFromIfconfigCo(client, isVpnActive) },
                    { fetchFromCloudflareTrace(client, isVpnActive) }
                )
            )
            if (wave2.isSuccess) return@withContext wave2

            lastError = wave2.exceptionOrNull() ?: wave1.exceptionOrNull()
            Timber.w(lastError, "IP check attempt %d/%d failed (vpn=%s)", attempt, attempts, isVpnActive)

            // Composite burstObservatory auto-select configs may still be picking their first healthy outbound
            if (attempt < attempts) {
                delay(1200L)
            }
        }

        if (isVpnActive) {
            Result.failure(
                IOException(
                    "Не удалось проверить IP через VPN-туннель. Проверьте, что сервер работает.",
                    lastError
                )
            )
        } else {
            Result.failure(
                lastError ?: IOException("Не удалось определить IP. Проверьте интернет-соединение.")
            )
        }
    }

    private suspend fun raceIpProviders(
        providers: List<suspend () -> Result<IpInfo>>
    ): Result<IpInfo> = coroutineScope {
        val winner = CompletableDeferred<Result<IpInfo>>()
        val remaining = AtomicInteger(providers.size)
        var lastFailure: Throwable? = null

        val jobs = providers.map { provider ->
            launch {
                val res = try {
                    provider()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                if (res.isSuccess) {
                    winner.complete(res)
                } else {
                    lastFailure = res.exceptionOrNull()
                    if (remaining.decrementAndGet() == 0 && !winner.isCompleted) {
                        winner.complete(Result.failure(lastFailure ?: IOException("All IP endpoints failed")))
                    }
                }
            }
        }

        try {
            winner.await()
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    private fun buildClientForCheck(isVpnActive: Boolean): OkHttpClient {
        val builder = okHttpClient.newBuilder()
            // Never reuse stale keep-alive sockets from before VPN toggled ON/OFF
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .writeTimeout(7, TimeUnit.SECONDS)
            .callTimeout(9, TimeUnit.SECONDS)
            .proxy(Proxy.NO_PROXY)

        val socksPort = xrayCoreWrapper.activeSocksPort
        if (isVpnActive && socksPort > 0) {
            // Route BOTH DNS resolution and TCP stream through Xray's active local SOCKS5h inbound
            builder
                .dns(Socks5hPlaceholderDns)
                .socketFactory(Socks5hSocketFactory(socksPort = socksPort))
        } else {
            // Direct or AmneziaWG TUN: bound DNS lookup so hung system DNS cannot stall OkHttp threads
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val all = com.wavevpn.app.vpn.NativeBlockingGuard.runSyncWithTimeout(3_500L) {
                        Dns.SYSTEM.lookup(hostname)
                    } ?: throw java.net.UnknownHostException("DNS lookup timed out for $hostname")
                    val v4 = all.filterIsInstance<Inet4Address>()
                    return if (v4.isNotEmpty()) v4 + all.filterNot { it is Inet4Address } else all
                }
            })
        }
        return builder.build()
    }

    private suspend fun executeGetBody(client: OkHttpClient, url: String): String =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json, text/plain, */*")
                .header("User-Agent", IP_CHECK_USER_AGENT)
                .header("Connection", "close")
                .build()
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: okhttp3.Response) {
                    response.use { resp ->
                        if (!resp.isSuccessful) {
                            if (cont.isActive) {
                                cont.resumeWith(Result.failure(IOException("$url HTTP ${resp.code}")))
                            }
                            return
                        }
                        val body = runCatching { resp.body?.string() }.getOrNull()
                        if (body.isNullOrBlank()) {
                            if (cont.isActive) {
                                cont.resumeWith(Result.failure(IOException("Пустой ответ от $url")))
                            }
                        } else if (cont.isActive) {
                            cont.resumeWith(Result.success(body))
                        }
                    }
                }
            })
        }

    private suspend fun fetchFromIpWhoIs(client: OkHttpClient, isVpnActive: Boolean): Result<IpInfo> = runCatching {
        val body = executeGetBody(client, "https://ipwho.is/")
        parseIpWhoIsJson(body, isVpnActive)
    }

    private suspend fun fetchFromIpSb(client: OkHttpClient, isVpnActive: Boolean): Result<IpInfo> = runCatching {
        val body = executeGetBody(client, "https://api.ip.sb/geoip")
        parseIpSbJson(body, isVpnActive)
    }

    private suspend fun fetchFromIpInfo(client: OkHttpClient, isVpnActive: Boolean): Result<IpInfo> = runCatching {
        val body = executeGetBody(client, "https://ipinfo.io/json")
        parseIpInfoJson(body, isVpnActive)
    }

    private suspend fun fetchFromIfconfigCo(client: OkHttpClient, isVpnActive: Boolean): Result<IpInfo> = runCatching {
        val body = executeGetBody(client, "https://ifconfig.co/json")
        parseIfconfigCoJson(body, isVpnActive)
    }

    private suspend fun fetchFromGeoJs(client: OkHttpClient, isVpnActive: Boolean): Result<IpInfo> = runCatching {
        val body = executeGetBody(client, "https://get.geojs.io/v1/ip/geo.json")
        parseGeoJsJson(body, isVpnActive)
    }

    private suspend fun fetchFromCloudflareTrace(client: OkHttpClient, isVpnActive: Boolean): Result<IpInfo> = runCatching {
        val body = executeGetBody(client, "https://1.1.1.1/cdn-cgi/trace")
        parseCloudflareTrace(body, isVpnActive)
    }

    internal fun parseIpWhoIsJson(body: String, isVpnActive: Boolean): IpInfo {
        val obj = json.parseToJsonElement(body) as JsonObject
        val ok = (obj["success"] as? JsonPrimitive)?.booleanOrNull ?: true
        if (!ok) throw IOException("ipwho.is returned success=false")
        val ip = obj.str("ip") ?: throw IOException("IP не найден в ответе ipwho.is")
        val countryCode = obj.str("country_code")?.uppercase() ?: "UN"
        val countryName = obj.str("country").orEmpty()
        val city = obj.str("city").orEmpty()
        val region = obj.str("region").orEmpty()
        val connObj = obj["connection"] as? JsonObject
        val asn = connObj?.str("asn")?.takeIf { it.isNotBlank() }?.let { "AS$it" }.orEmpty()
        val ispOrOrg = connObj?.str("org").orEmpty().ifBlank { connObj?.str("isp").orEmpty() }
        val org = listOf(asn, ispOrOrg).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Неизвестный провайдер" }
        val tzObj = obj["timezone"] as? JsonObject
        val timezone = tzObj?.str("id").orEmpty().ifBlank { "UTC" }
        val match = CountryDetector.detect(name = countryName, explicitCountry = countryCode)

        return IpInfo(
            ip = ip,
            country = match.displayName.ifBlank { countryName.ifBlank { countryCode } },
            countryCode = countryCode,
            flagEmoji = match.flag,
            city = city.ifBlank { "—" },
            region = region,
            org = org,
            timezone = timezone,
            connectionType = detectConnectionType(org, isVpnActive),
            isVpnActive = isVpnActive
        )
    }

    internal fun parseIpSbJson(body: String, isVpnActive: Boolean): IpInfo {
        val obj = json.parseToJsonElement(body) as JsonObject
        val ip = obj.str("ip") ?: throw IOException("IP не найден в ответе ip.sb")
        val countryCode = obj.str("country_code")?.uppercase() ?: "UN"
        val countryName = obj.str("country").orEmpty()
        val city = obj.str("city").orEmpty()
        val region = obj.str("region").orEmpty()
        val asn = obj.str("asn")?.takeIf { it.isNotBlank() }?.let { "AS$it" }.orEmpty()
        val orgName = obj.str("organization").orEmpty()
            .ifBlank { obj.str("asn_organization").orEmpty() }
            .ifBlank { obj.str("isp").orEmpty() }
        val org = listOf(asn, orgName).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Неизвестный провайдер" }
        val timezone = obj.str("timezone").orEmpty().ifBlank { "UTC" }
        val match = CountryDetector.detect(name = countryName, explicitCountry = countryCode)

        return IpInfo(
            ip = ip,
            country = match.displayName.ifBlank { countryName.ifBlank { countryCode } },
            countryCode = countryCode,
            flagEmoji = match.flag,
            city = city.ifBlank { "—" },
            region = region,
            org = org,
            timezone = timezone,
            connectionType = detectConnectionType(org, isVpnActive),
            isVpnActive = isVpnActive
        )
    }

    internal fun parseIpInfoJson(body: String, isVpnActive: Boolean): IpInfo {
        val obj = json.parseToJsonElement(body) as JsonObject
        val ip = obj.str("ip") ?: throw IOException("IP не найден в ответе")
        val countryCode = obj.str("country")?.uppercase() ?: "UN"
        val city = obj.str("city").orEmpty()
        val region = obj.str("region").orEmpty()
        val org = obj.str("org").orEmpty().ifBlank { "Неизвестный провайдер" }
        val timezone = obj.str("timezone").orEmpty().ifBlank { "UTC" }
        val match = CountryDetector.detect(name = "", explicitCountry = countryCode)

        return IpInfo(
            ip = ip,
            country = match.displayName,
            countryCode = countryCode,
            flagEmoji = match.flag,
            city = city.ifBlank { "—" },
            region = region,
            org = org,
            timezone = timezone,
            connectionType = detectConnectionType(org, isVpnActive),
            isVpnActive = isVpnActive
        )
    }

    internal fun parseIfconfigCoJson(body: String, isVpnActive: Boolean): IpInfo {
        val obj = json.parseToJsonElement(body) as JsonObject
        val ip = obj.str("ip") ?: throw IOException("IP не найден")
        val countryCode = obj.str("country_iso")?.uppercase() ?: "UN"
        val countryName = obj.str("country").orEmpty()
        val city = obj.str("city").orEmpty()
        val region = obj.str("region_name").orEmpty()
        val asn = obj.str("asn").orEmpty()
        val asnOrg = obj.str("asn_org").orEmpty()
        val org = listOf(asn, asnOrg).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Неизвестный провайдер" }
        val timezone = obj.str("time_zone").orEmpty().ifBlank { "UTC" }
        val match = CountryDetector.detect(name = countryName, explicitCountry = countryCode)

        return IpInfo(
            ip = ip,
            country = match.displayName.ifBlank { countryName.ifBlank { countryCode } },
            countryCode = countryCode,
            flagEmoji = match.flag,
            city = city.ifBlank { "—" },
            region = region,
            org = org,
            timezone = timezone,
            connectionType = detectConnectionType(org, isVpnActive),
            isVpnActive = isVpnActive
        )
    }

    internal fun parseGeoJsJson(body: String, isVpnActive: Boolean): IpInfo {
        val obj = json.parseToJsonElement(body) as JsonObject
        val ip = obj.str("ip") ?: throw IOException("IP не найден")
        val countryCode = obj.str("country_code")?.uppercase() ?: "UN"
        val countryName = obj.str("country").orEmpty()
        val city = obj.str("city").orEmpty()
        val region = obj.str("region").orEmpty()
        val org = obj.str("organization").orEmpty().ifBlank {
            obj.str("organization_name").orEmpty().ifBlank { "Неизвестный провайдер" }
        }
        val timezone = obj.str("timezone").orEmpty().ifBlank { "UTC" }
        val match = CountryDetector.detect(name = countryName, explicitCountry = countryCode)

        return IpInfo(
            ip = ip,
            country = match.displayName.ifBlank { countryName.ifBlank { countryCode } },
            countryCode = countryCode,
            flagEmoji = match.flag,
            city = city.ifBlank { "—" },
            region = region,
            org = org,
            timezone = timezone,
            connectionType = detectConnectionType(org, isVpnActive),
            isVpnActive = isVpnActive
        )
    }

    internal fun parseCloudflareTrace(body: String, isVpnActive: Boolean): IpInfo {
        val map = body.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx > 0) line.substring(0, idx).trim() to line.substring(idx + 1).trim() else null
            }
            .toMap()
        val ip = map["ip"]?.takeIf { it.isNotBlank() } ?: throw IOException("IP не найден в Cloudflare trace")
        val countryCode = map["loc"]?.uppercase()?.takeIf { it.length == 2 } ?: "UN"
        val match = CountryDetector.detect(name = "", explicitCountry = countryCode)

        return IpInfo(
            ip = ip,
            country = match.displayName,
            countryCode = countryCode,
            flagEmoji = match.flag,
            city = "—",
            region = "",
            org = "Cloudflare Trace",
            timezone = "UTC",
            connectionType = detectConnectionType("Cloudflare", isVpnActive),
            isVpnActive = isVpnActive
        )
    }

    private fun detectConnectionType(org: String, isVpnActive: Boolean): String {
        val lower = org.lowercase()
        val isDatacenter = listOf(
            "ovh", "hetzner", "digitalocean", "amazon", "aws", "google cloud",
            "cloudflare", "scaleway", "vultr", "linode", "akamai", "contabo",
            "hosting", "datacenter", "server", "vps", "leaseweb", "m247", "aeza"
        ).any { lower.contains(it) }

        return when {
            isVpnActive && isDatacenter -> "VPN-туннель (Дата-центр / Хостинг)"
            isVpnActive -> "VPN-туннель (Резидентный)"
            isDatacenter -> "Хостинг / Дата-центр"
            else -> "Прямое подключение (ISP / Мобильная сеть)"
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}

@Singleton
class InstalledAppsRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    suspend fun loadInstalledApps(includeSystemApps: Boolean = false): List<InstalledAppInfo> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }

            apps
                .filter { it.packageName != context.packageName }
                .mapNotNull { info ->
                    val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                        (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                    if (!includeSystemApps && isSystem) return@mapNotNull null
                    val label = runCatching { pm.getApplicationLabel(info).toString() }
                        .getOrDefault(info.packageName)
                    InstalledAppInfo(
                        packageName = info.packageName,
                        appName = label,
                        isSystemApp = isSystem
                    )
                }
                .sortedBy { it.appName.lowercase() }
        }
}
