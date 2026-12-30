package com.wavevpn.app.data.preferences

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.CustomAutoSelectGroup
import com.wavevpn.app.domain.model.Favorite2Entry
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.SplitTunnelMode
import com.wavevpn.app.domain.model.ThemeMode
import com.wavevpn.app.domain.model.VpnProtocol
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val Context.waveSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "wave_vpn_settings"
)

@Singleton
class SettingsDataStore @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private object Keys {
        val SELECTION_MODE = stringPreferencesKey("selection_mode")
        val SELECTED_SERVER_ID = stringPreferencesKey("selected_server_id")
        val AUTO_COUNTRY_CODE = stringPreferencesKey("auto_country_code")
        val SPLIT_TUNNEL_MODE = stringPreferencesKey("split_tunnel_mode")
        val SPLIT_TUNNEL_PACKAGES = stringSetPreferencesKey("split_tunnel_packages")
        val AUTO_FAILOVER = booleanPreferencesKey("auto_failover")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val AUTO_REFRESH_HOURS = intPreferencesKey("auto_refresh_hours")
        val AUTO_REFRESH_ON_LAUNCH = booleanPreferencesKey("auto_refresh_on_launch")
        val SEND_HWID = booleanPreferencesKey("send_hwid")
        val DEVICE_HWID = stringPreferencesKey("device_hwid")
        val BOOT_AUTO_RECONNECT = booleanPreferencesKey("boot_auto_reconnect")
        val SHOW_SPEED_IN_NOTIFICATION = booleanPreferencesKey("show_speed_in_notification")
        val DNS_PRIMARY = stringPreferencesKey("dns_primary")
        val DNS_SECONDARY = stringPreferencesKey("dns_secondary")
        val LAST_WAS_CONNECTED = booleanPreferencesKey("last_was_connected")
        val IPV6_ENABLED = booleanPreferencesKey("ipv6_enabled_v2")
        val TLS_FRAGMENT_ENABLED = booleanPreferencesKey("tls_fragment_enabled")
        val REDUCED_ANIMATIONS = booleanPreferencesKey("reduced_animations")
        val FAVORITE_SERVER_NAMES = stringSetPreferencesKey("favorite_server_names")
        val FAVORITE_SERVER_ENDPOINTS = stringSetPreferencesKey("favorite_server_endpoints")
        val FAVORITE2_ENTRIES_JSON = stringPreferencesKey("favorite2_entries_json")
        val FAVORITE2_SERVER_IDS = stringSetPreferencesKey("favorite2_server_ids")
        val FAVORITE2_SERVER_NAMES = stringSetPreferencesKey("favorite2_server_names")
        val FAVORITE2_SERVER_ENDPOINTS = stringSetPreferencesKey("favorite2_server_endpoints")
        val SELECTED_CUSTOM_AUTO_ID = stringPreferencesKey("selected_custom_auto_id")
        val NON_MOSCOW_EXCLUDED_SERVER_NAMES = stringSetPreferencesKey("non_moscow_excluded_server_names")
        val CUSTOM_AUTO_SELECT_GROUPS = stringPreferencesKey("custom_auto_select_groups_json")
    }

    private val startupPrefs by lazy {
        context.getSharedPreferences("wave_ui_startup_cache", Context.MODE_PRIVATE)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var lastPreviewCacheKey: String? = null

    fun getCachedThemeMode(): ThemeMode {
        val raw = runCatching { startupPrefs.getString("theme_mode", null) }.getOrNull()
        return raw?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.DYNAMIC
    }

    fun getCachedReducedAnimations(): Boolean =
        runCatching { startupPrefs.getBoolean("reduced_animations", false) }.getOrDefault(false)

    private fun cacheThemeModeSync(mode: ThemeMode) {
        runCatching { startupPrefs.edit().putString("theme_mode", mode.name).apply() }
    }

    private fun cacheReducedAnimationsSync(enabled: Boolean) {
        runCatching { startupPrefs.edit().putBoolean("reduced_animations", enabled).apply() }
    }

    data class CachedActiveSession(
        val server: ServerNode,
        val mode: SelectionMode,
        val connectedSinceMs: Long,
        val coreEngineLabel: String
    )

    fun cacheActiveSessionSync(
        connected: Boolean,
        server: ServerNode? = null,
        mode: SelectionMode? = null,
        connectedSinceMs: Long = 0L,
        coreLabel: String? = null
    ) {
        runCatching {
            val editor = startupPrefs.edit().putBoolean("session_connected", connected)
            if (connected && server != null) {
                editor
                    .putString("session_server_id", server.id)
                    .putString("session_server_sub_id", server.subscriptionId)
                    .putString("session_server_name", server.name)
                    .putString("session_server_protocol", server.protocol.name)
                    .putString("session_server_address", server.address)
                    .putInt("session_server_port", server.port)
                    .putString("session_server_country", server.countryCode)
                    .putString("session_server_flag", server.flagEmoji)
                    .putString("session_server_security", server.security)
                    .putString("session_server_network", server.network)
                    .putLong("session_server_latency", server.latencyMs ?: -1L)
                    .putString("session_mode", (mode ?: SelectionMode.AUTO_FRANCE).name)
                    .putLong("session_since_ms", connectedSinceMs.takeIf { it > 0L } ?: System.currentTimeMillis())
                    .putString("session_core_label", coreLabel ?: "Xray-core")
                // Also mirror as last server preview
                writeServerPreviewToEditor(editor, server)
            }
            editor.apply()
        }
    }

    fun getCachedActiveSession(): CachedActiveSession? = runCatching {
        if (!startupPrefs.getBoolean("session_connected", false)) return@runCatching null
        val id = startupPrefs.getString("session_server_id", null)?.takeIf { it.isNotBlank() }
            ?: return@runCatching null
        val name = startupPrefs.getString("session_server_name", null)?.takeIf { it.isNotBlank() }
            ?: return@runCatching null
        val protocol = startupPrefs.getString("session_server_protocol", null)
            ?.let { runCatching { VpnProtocol.valueOf(it) }.getOrNull() }
            ?: VpnProtocol.VLESS
        val mode = startupPrefs.getString("session_mode", null)
            ?.let { runCatching { SelectionMode.valueOf(it) }.getOrNull() }
            ?: SelectionMode.AUTO_FRANCE
        val latency = startupPrefs.getLong("session_server_latency", -1L).takeIf { it > 0L }
        val server = ServerNode(
            id = id,
            subscriptionId = startupPrefs.getString("session_server_sub_id", "") ?: "",
            name = name,
            protocol = protocol,
            address = startupPrefs.getString("session_server_address", "") ?: "",
            port = startupPrefs.getInt("session_server_port", 443),
            countryCode = startupPrefs.getString("session_server_country", "UN") ?: "UN",
            flagEmoji = startupPrefs.getString("session_server_flag", "\uD83C\uDF10") ?: "\uD83C\uDF10",
            security = startupPrefs.getString("session_server_security", "") ?: "",
            network = startupPrefs.getString("session_server_network", "tcp") ?: "tcp",
            rawUri = "",
            latencyMs = latency
        )
        CachedActiveSession(
            server = server,
            mode = mode,
            connectedSinceMs = startupPrefs.getLong("session_since_ms", System.currentTimeMillis()),
            coreEngineLabel = startupPrefs.getString("session_core_label", "Xray-core") ?: "Xray-core"
        )
    }.getOrNull()

    private fun writeServerPreviewToEditor(
        editor: android.content.SharedPreferences.Editor,
        server: ServerNode
    ) {
        editor
            .putString("preview_server_id", server.id)
            .putString("preview_server_sub_id", server.subscriptionId)
            .putString("preview_server_name", server.name)
            .putString("preview_server_protocol", server.protocol.name)
            .putString("preview_server_address", server.address)
            .putInt("preview_server_port", server.port)
            .putString("preview_server_country", server.countryCode)
            .putString("preview_server_flag", server.flagEmoji)
            .putString("preview_server_security", server.security)
            .putString("preview_server_network", server.network)
            .putLong("preview_server_latency", server.latencyMs ?: -1L)
    }

    fun cacheSelectedServerPreviewSync(
        mode: SelectionMode,
        selectedServerId: String?,
        autoCountryCode: String?,
        server: ServerNode?,
        selectedCustomAutoId: String? = null
    ) {
        val cacheKey = buildString {
            append(mode.name).append('|')
            append(selectedServerId.orEmpty()).append('|')
            append(autoCountryCode.orEmpty()).append('|')
            append(selectedCustomAutoId.orEmpty()).append('|')
            append(server?.id.orEmpty()).append('|')
            append(server?.name.orEmpty()).append('|')
            append(server?.latencyMs ?: -1L)
        }
        if (lastPreviewCacheKey == cacheKey) return
        lastPreviewCacheKey = cacheKey

        runCatching {
            val editor = startupPrefs.edit()
                .putString("startup_selection_mode", mode.name)
                .putString("startup_selected_server_id", selectedServerId ?: "")
                .putString("startup_auto_country", autoCountryCode ?: "")
                .putString("startup_custom_auto_id", selectedCustomAutoId ?: "")
            if (server != null) {
                writeServerPreviewToEditor(editor, server)
            }
            editor.apply()
        }
    }

    fun getCachedStartupAppSettings(): AppSettings {
        val mode = runCatching {
            startupPrefs.getString("startup_selection_mode", null)
                ?.let { SelectionMode.valueOf(it) }
        }.getOrNull() ?: SelectionMode.AUTO_FRANCE
        val selectedId = runCatching {
            startupPrefs.getString("startup_selected_server_id", null)?.takeIf { it.isNotBlank() }
        }.getOrNull()
        val autoCountry = runCatching {
            startupPrefs.getString("startup_auto_country", null)?.takeIf { it.isNotBlank() }
        }.getOrNull()
        val customAutoId = runCatching {
            startupPrefs.getString("startup_custom_auto_id", null)?.takeIf { it.isNotBlank() }
        }.getOrNull()
        return AppSettings(
            selectionMode = mode,
            selectedServerId = selectedId,
            autoCountryCode = autoCountry,
            selectedCustomAutoId = customAutoId,
            themeMode = getCachedThemeMode(),
            reducedAnimations = getCachedReducedAnimations()
        )
    }

    fun getCachedServerPreview(): ServerNode? = runCatching {
        val id = startupPrefs.getString("preview_server_id", null)?.takeIf { it.isNotBlank() }
            ?: return@runCatching null
        val name = startupPrefs.getString("preview_server_name", null)?.takeIf { it.isNotBlank() }
            ?: return@runCatching null
        val protocol = startupPrefs.getString("preview_server_protocol", null)
            ?.let { runCatching { VpnProtocol.valueOf(it) }.getOrNull() }
            ?: VpnProtocol.VLESS
        val latency = startupPrefs.getLong("preview_server_latency", -1L).takeIf { it > 0L }
        ServerNode(
            id = id,
            subscriptionId = startupPrefs.getString("preview_server_sub_id", "") ?: "",
            name = name,
            protocol = protocol,
            address = startupPrefs.getString("preview_server_address", "") ?: "",
            port = startupPrefs.getInt("preview_server_port", 443),
            countryCode = startupPrefs.getString("preview_server_country", "UN") ?: "UN",
            flagEmoji = startupPrefs.getString("preview_server_flag", "\uD83C\uDF10") ?: "\uD83C\uDF10",
            security = startupPrefs.getString("preview_server_security", "") ?: "",
            network = startupPrefs.getString("preview_server_network", "tcp") ?: "tcp",
            rawUri = "",
            latencyMs = latency
        )
    }.getOrNull()

    private fun parseFavorite2Entries(raw: String?): List<Favorite2Entry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<Favorite2Entry>>(raw) }.getOrDefault(emptyList())
    }

    val settingsFlow: Flow<AppSettings> = context.waveSettingsDataStore.data.map { prefs ->
        val customGroups = prefs[Keys.CUSTOM_AUTO_SELECT_GROUPS]
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { json.decodeFromString<List<CustomAutoSelectGroup>>(raw) }.getOrNull() }
            ?: emptyList()
        val favorite2Entries = parseFavorite2Entries(prefs[Keys.FAVORITE2_ENTRIES_JSON])
        AppSettings(
            selectionMode = prefs[Keys.SELECTION_MODE]
                ?.let { runCatching { SelectionMode.valueOf(it) }.getOrNull() }
                ?: SelectionMode.AUTO_FRANCE,
            selectedServerId = prefs[Keys.SELECTED_SERVER_ID]?.takeIf { it.isNotBlank() },
            autoCountryCode = prefs[Keys.AUTO_COUNTRY_CODE]?.takeIf { it.isNotBlank() },
            selectedCustomAutoId = prefs[Keys.SELECTED_CUSTOM_AUTO_ID]?.takeIf { it.isNotBlank() },
            nonMoscowExcludedServerNames = prefs[Keys.NON_MOSCOW_EXCLUDED_SERVER_NAMES] ?: emptySet(),
            customAutoSelectGroups = customGroups,
            splitTunnelMode = prefs[Keys.SPLIT_TUNNEL_MODE]
                ?.let { runCatching { SplitTunnelMode.valueOf(it) }.getOrNull() }
                ?: SplitTunnelMode.ALL_APPS,
            splitTunnelPackages = prefs[Keys.SPLIT_TUNNEL_PACKAGES] ?: emptySet(),
            autoFailover = prefs[Keys.AUTO_FAILOVER] ?: true,
            themeMode = (prefs[Keys.THEME_MODE]
                ?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() }
                ?: ThemeMode.DYNAMIC).also { resolvedTheme ->
                if (startupPrefs.getString("theme_mode", null) != resolvedTheme.name) {
                    cacheThemeModeSync(resolvedTheme)
                }
            },
            autoRefreshHours = (prefs[Keys.AUTO_REFRESH_HOURS] ?: 12).coerceIn(1, 72),
            autoRefreshOnLaunch = prefs[Keys.AUTO_REFRESH_ON_LAUNCH] ?: true,
            sendHwid = prefs[Keys.SEND_HWID] ?: true,
            deviceHwid = prefs[Keys.DEVICE_HWID]?.takeIf { it.isNotBlank() } ?: deriveStableHardwareId(),
            bootAutoReconnect = prefs[Keys.BOOT_AUTO_RECONNECT] ?: false,
            showSpeedInNotification = prefs[Keys.SHOW_SPEED_IN_NOTIFICATION] ?: true,
            dnsPrimary = prefs[Keys.DNS_PRIMARY] ?: "1.1.1.1",
            dnsSecondary = prefs[Keys.DNS_SECONDARY] ?: "8.8.8.8",
            ipv6Enabled = prefs[Keys.IPV6_ENABLED] ?: false,
            tlsFragmentEnabled = prefs[Keys.TLS_FRAGMENT_ENABLED] ?: false,
            reducedAnimations = (prefs[Keys.REDUCED_ANIMATIONS] ?: false).also { resolvedReduced ->
                if (startupPrefs.getBoolean("reduced_animations", false) != resolvedReduced) {
                    cacheReducedAnimationsSync(resolvedReduced)
                }
            },
            favorite2Entries = favorite2Entries,
            favorite2ServerIds = prefs[Keys.FAVORITE2_SERVER_IDS] ?: emptySet(),
            favorite2ServerNames = prefs[Keys.FAVORITE2_SERVER_NAMES] ?: emptySet(),
            favorite2ServerEndpoints = prefs[Keys.FAVORITE2_SERVER_ENDPOINTS] ?: emptySet()
        )
    }

    suspend fun getCurrentSettings(): AppSettings = settingsFlow.first()

    /**
     * Returns a persistent 16-character hex HWID required by Remnawave / Happ / INCY / v2RayTun panels
     * for subscription device-binding (`x-hwid` header).
     */
    suspend fun getOrCreateDeviceHwid(): String {
        val existing = context.waveSettingsDataStore.data.map { it[Keys.DEVICE_HWID] }.first()
        if (!existing.isNullOrBlank()) return existing
        val generated = deriveStableHardwareId()
        context.waveSettingsDataStore.edit { it[Keys.DEVICE_HWID] = generated }
        return generated
    }

    suspend fun setSendHwid(enabled: Boolean) {
        context.waveSettingsDataStore.edit { it[Keys.SEND_HWID] = enabled }
    }

    suspend fun regenerateDeviceHwid(): String {
        val next = sha256Hex(UUID.randomUUID().toString()).take(16)
        context.waveSettingsDataStore.edit { it[Keys.DEVICE_HWID] = next }
        return next
    }

    suspend fun wasConnectedBeforeReboot(): Boolean =
        context.waveSettingsDataStore.data.map { it[Keys.LAST_WAS_CONNECTED] ?: false }.first()

    suspend fun setLastConnectedState(connected: Boolean) {
        context.waveSettingsDataStore.edit { it[Keys.LAST_WAS_CONNECTED] = connected }
    }

    suspend fun setSelectionMode(
        mode: SelectionMode,
        serverId: String? = null,
        autoCountryCode: String? = null,
        customAutoId: String? = null
    ) {
        context.waveSettingsDataStore.edit { prefs ->
            prefs[Keys.SELECTION_MODE] = mode.name
            if (serverId != null) {
                prefs[Keys.SELECTED_SERVER_ID] = serverId
            } else if (mode != SelectionMode.MANUAL) {
                prefs.remove(Keys.SELECTED_SERVER_ID)
            }
            if (mode == SelectionMode.AUTO_COUNTRY && !autoCountryCode.isNullOrBlank()) {
                prefs[Keys.AUTO_COUNTRY_CODE] = autoCountryCode.uppercase()
            } else if (mode == SelectionMode.AUTO_FRANCE) {
                prefs[Keys.AUTO_COUNTRY_CODE] = "FR"
            } else {
                prefs.remove(Keys.AUTO_COUNTRY_CODE)
            }
            if (mode == SelectionMode.AUTO_CUSTOM && !customAutoId.isNullOrBlank()) {
                prefs[Keys.SELECTED_CUSTOM_AUTO_ID] = customAutoId
            } else {
                prefs.remove(Keys.SELECTED_CUSTOM_AUTO_ID)
            }
        }
    }

    suspend fun setSplitTunnelMode(mode: SplitTunnelMode) {
        context.waveSettingsDataStore.edit { it[Keys.SPLIT_TUNNEL_MODE] = mode.name }
    }

    suspend fun toggleSplitTunnelPackage(packageName: String) {
        context.waveSettingsDataStore.edit { prefs ->
            val current = prefs[Keys.SPLIT_TUNNEL_PACKAGES]?.toMutableSet() ?: mutableSetOf()
            if (!current.add(packageName)) {
                current.remove(packageName)
            }
            prefs[Keys.SPLIT_TUNNEL_PACKAGES] = current
        }
    }

    suspend fun setSplitTunnelPackages(packages: Set<String>) {
        context.waveSettingsDataStore.edit { it[Keys.SPLIT_TUNNEL_PACKAGES] = packages }
    }

    suspend fun setAutoFailover(enabled: Boolean) {
        context.waveSettingsDataStore.edit { it[Keys.AUTO_FAILOVER] = enabled }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        cacheThemeModeSync(mode)
        context.waveSettingsDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setAutoRefreshHours(hours: Int) {
        context.waveSettingsDataStore.edit { it[Keys.AUTO_REFRESH_HOURS] = hours.coerceIn(1, 72) }
    }

    suspend fun setAutoRefreshOnLaunch(enabled: Boolean) {
        context.waveSettingsDataStore.edit { it[Keys.AUTO_REFRESH_ON_LAUNCH] = enabled }
    }

    suspend fun setBootAutoReconnect(enabled: Boolean) {
        context.waveSettingsDataStore.edit { it[Keys.BOOT_AUTO_RECONNECT] = enabled }
    }

    suspend fun setShowSpeedInNotification(enabled: Boolean) {
        context.waveSettingsDataStore.edit { it[Keys.SHOW_SPEED_IN_NOTIFICATION] = enabled }
    }

    suspend fun setIpv6Enabled(enabled: Boolean) {
        context.waveSettingsDataStore.edit { it[Keys.IPV6_ENABLED] = enabled }
    }

    suspend fun setTlsFragmentEnabled(enabled: Boolean) {
        context.waveSettingsDataStore.edit { it[Keys.TLS_FRAGMENT_ENABLED] = enabled }
    }

    suspend fun setReducedAnimations(enabled: Boolean) {
        cacheReducedAnimationsSync(enabled)
        context.waveSettingsDataStore.edit { it[Keys.REDUCED_ANIMATIONS] = enabled }
    }

    suspend fun getFavoriteServerNames(): Set<String> =
        context.waveSettingsDataStore.data.map { it[Keys.FAVORITE_SERVER_NAMES] ?: emptySet() }.first()

    suspend fun getFavoriteServerEndpoints(): Set<String> =
        context.waveSettingsDataStore.data.map { it[Keys.FAVORITE_SERVER_ENDPOINTS] ?: emptySet() }.first()

    suspend fun setFavoriteServer(
        normalizedName: String,
        endpointKey: String,
        isFavorite: Boolean
    ) {
        context.waveSettingsDataStore.edit { prefs ->
            val currentNames = prefs[Keys.FAVORITE_SERVER_NAMES]?.toMutableSet() ?: mutableSetOf()
            val currentEndpoints = prefs[Keys.FAVORITE_SERVER_ENDPOINTS]?.toMutableSet() ?: mutableSetOf()
            if (isFavorite) {
                if (normalizedName.isNotBlank()) currentNames.add(normalizedName)
                if (endpointKey.isNotBlank()) currentEndpoints.add(endpointKey)
            } else {
                if (normalizedName.isNotBlank()) {
                    currentNames.remove(normalizedName)
                    // Also remove stale slightly-renamed variants so an unfavorited server never resurrects
                    currentNames.removeAll { saved ->
                        com.wavevpn.app.domain.model.ServerNode.isFuzzyFavoriteNameMatch(saved, normalizedName)
                    }
                }
                if (endpointKey.isNotBlank()) {
                    currentEndpoints.remove(endpointKey)
                }
            }
            prefs[Keys.FAVORITE_SERVER_NAMES] = currentNames
            prefs[Keys.FAVORITE_SERVER_ENDPOINTS] = currentEndpoints
        }
    }

    suspend fun setFavoriteServerName(normalizedName: String, isFavorite: Boolean) {
        setFavoriteServer(normalizedName = normalizedName, endpointKey = "", isFavorite = isFavorite)
    }

    suspend fun mergeFavoriteServerNames(names: Set<String>) {
        mergeFavoriteServerKeys(names = names, endpoints = emptySet())
    }

    suspend fun mergeFavoriteServerKeys(names: Set<String>, endpoints: Set<String>) {
        val validNames = names.filter { it.isNotBlank() }
        val validEndpoints = endpoints.filter { it.isNotBlank() }
        if (validNames.isEmpty() && validEndpoints.isEmpty()) return
        context.waveSettingsDataStore.edit { prefs ->
            if (validNames.isNotEmpty()) {
                val current = prefs[Keys.FAVORITE_SERVER_NAMES]?.toMutableSet() ?: mutableSetOf()
                if (current.addAll(validNames)) {
                    prefs[Keys.FAVORITE_SERVER_NAMES] = current
                }
            }
            if (validEndpoints.isNotEmpty()) {
                val current = prefs[Keys.FAVORITE_SERVER_ENDPOINTS]?.toMutableSet() ?: mutableSetOf()
                if (current.addAll(validEndpoints)) {
                    prefs[Keys.FAVORITE_SERVER_ENDPOINTS] = current
                }
            }
        }
    }

    suspend fun getFavorite2Entries(): List<Favorite2Entry> =
        context.waveSettingsDataStore.data.map { parseFavorite2Entries(it[Keys.FAVORITE2_ENTRIES_JSON]) }.first()

    suspend fun getFavorite2ServerIds(): Set<String> =
        context.waveSettingsDataStore.data.map { it[Keys.FAVORITE2_SERVER_IDS] ?: emptySet() }.first()

    suspend fun getFavorite2ServerNames(): Set<String> =
        context.waveSettingsDataStore.data.map { it[Keys.FAVORITE2_SERVER_NAMES] ?: emptySet() }.first()

    suspend fun getFavorite2ServerEndpoints(): Set<String> =
        context.waveSettingsDataStore.data.map { it[Keys.FAVORITE2_SERVER_ENDPOINTS] ?: emptySet() }.first()

    private fun findMatchingEntryIndex(
        entries: List<Favorite2Entry>,
        server: ServerNode
    ): Int {
        val serverId = server.id.trim()
        val cleanName = server.normalizedName
        val cleanEp = server.favoriteEndpointKey.trim().lowercase()
        val byId = entries.indexOfFirst { serverId.isNotBlank() && it.id == serverId }
        if (byId >= 0) return byId
        val byName = entries.indexOfFirst { cleanName.isNotBlank() && it.normalizedName == cleanName }
        if (byName >= 0) return byName
        val byEp = entries.indexOfFirst { cleanEp.isNotBlank() && it.endpointKey == cleanEp }
        if (byEp >= 0) return byEp
        return entries.indexOfFirst {
            cleanName.isNotBlank() &&
                it.normalizedName.isNotBlank() &&
                ServerNode.isFuzzyFavoriteNameMatch(it.normalizedName, cleanName)
        }
    }

    suspend fun setFavorite2Server(
        server: ServerNode,
        isFavorite2: Boolean
    ) {
        val serverId = server.id.trim()
        val cleanName = server.normalizedName
        val cleanEndpoint = server.favoriteEndpointKey.trim().lowercase()
        context.waveSettingsDataStore.edit { prefs ->
            val currentEntries = parseFavorite2Entries(prefs[Keys.FAVORITE2_ENTRIES_JSON]).toMutableList()
            val currentIds = prefs[Keys.FAVORITE2_SERVER_IDS]?.toMutableSet() ?: mutableSetOf()
            val currentNames = prefs[Keys.FAVORITE2_SERVER_NAMES]?.toMutableSet() ?: mutableSetOf()
            val currentEndpoints = prefs[Keys.FAVORITE2_SERVER_ENDPOINTS]?.toMutableSet() ?: mutableSetOf()
            if (isFavorite2) {
                if (serverId.isNotBlank() && currentEntries.none { it.id == serverId }) {
                    currentEntries.add(
                        Favorite2Entry(
                            id = serverId,
                            normalizedName = cleanName,
                            endpointKey = cleanEndpoint
                        )
                    )
                }
            } else {
                // Remove strictly the matching entry (or exact ID) without affecting other Favorite 2 servers
                val exactIdx = currentEntries.indexOfFirst { serverId.isNotBlank() && it.id == serverId }
                if (exactIdx >= 0) {
                    currentEntries.removeAt(exactIdx)
                } else {
                    val fallbackIdx = findMatchingEntryIndex(currentEntries, server)
                    if (fallbackIdx >= 0) currentEntries.removeAt(fallbackIdx)
                }
                if (serverId.isNotBlank()) currentIds.remove(serverId)
                removeLegacyFavorite2Keys(
                    cleanName = cleanName,
                    cleanEndpoint = cleanEndpoint,
                    currentNames = currentNames,
                    currentEndpoints = currentEndpoints
                )
            }
            prefs[Keys.FAVORITE2_ENTRIES_JSON] = json.encodeToString(currentEntries)
            prefs[Keys.FAVORITE2_SERVER_IDS] = currentIds
            prefs[Keys.FAVORITE2_SERVER_NAMES] = currentNames
            prefs[Keys.FAVORITE2_SERVER_ENDPOINTS] = currentEndpoints
        }
    }

    /**
     * Atomically checks and toggles membership in "Избранное 2" strictly 1-to-1 for this single server.
     * Adding stores ONE [Favorite2Entry] with (id, normalizedName, endpointKey):
     * - Guaranteed NEVER to match 2, 5, or 10 sibling servers (strict 1-to-1 resolution).
     * - Guaranteed NEVER to disappear when subscription refreshes rotate IDs or internet drops.
     */
    suspend fun toggleFavorite2Server(
        server: ServerNode
    ): Boolean {
        val serverId = server.id.trim()
        val cleanName = server.normalizedName
        val cleanEndpoint = server.favoriteEndpointKey.trim().lowercase()
        var nextState = false
        context.waveSettingsDataStore.edit { prefs ->
            val currentEntries = parseFavorite2Entries(prefs[Keys.FAVORITE2_ENTRIES_JSON]).toMutableList()
            val currentIds = prefs[Keys.FAVORITE2_SERVER_IDS]?.toMutableSet() ?: mutableSetOf()
            val currentNames = prefs[Keys.FAVORITE2_SERVER_NAMES]?.toMutableSet() ?: mutableSetOf()
            val currentEndpoints = prefs[Keys.FAVORITE2_SERVER_ENDPOINTS]?.toMutableSet() ?: mutableSetOf()

            val exactEntryIdx = currentEntries.indexOfFirst { serverId.isNotBlank() && it.id == serverId }
            val matchedInLegacy = server.isInFavorite2(currentIds, currentNames, currentEndpoints)
            val fallbackEntryIdx = if (exactEntryIdx < 0 && !matchedInLegacy) {
                // Only treat as already present via fallback if entry's ID is not pointing to another live node
                // (when removing from a rotated node before refresh healed its ID)
                currentEntries.indexOfFirst {
                    it.id.isBlank() && cleanName.isNotBlank() && it.normalizedName == cleanName
                }
            } else -1

            val wasFavorite2 = exactEntryIdx >= 0 || matchedInLegacy || fallbackEntryIdx >= 0
            nextState = !wasFavorite2
            if (nextState) {
                if (serverId.isNotBlank()) {
                    currentEntries.add(
                        Favorite2Entry(
                            id = serverId,
                            normalizedName = cleanName,
                            endpointKey = cleanEndpoint
                        )
                    )
                }
            } else {
                if (exactEntryIdx >= 0) {
                    currentEntries.removeAt(exactEntryIdx)
                } else if (fallbackEntryIdx >= 0) {
                    currentEntries.removeAt(fallbackEntryIdx)
                }
                if (serverId.isNotBlank()) currentIds.remove(serverId)
                removeLegacyFavorite2Keys(
                    cleanName = cleanName,
                    cleanEndpoint = cleanEndpoint,
                    currentNames = currentNames,
                    currentEndpoints = currentEndpoints
                )
            }
            prefs[Keys.FAVORITE2_ENTRIES_JSON] = json.encodeToString(currentEntries)
            prefs[Keys.FAVORITE2_SERVER_IDS] = currentIds
            prefs[Keys.FAVORITE2_SERVER_NAMES] = currentNames
            prefs[Keys.FAVORITE2_SERVER_ENDPOINTS] = currentEndpoints
        }
        return nextState
    }

    private fun removeLegacyFavorite2Keys(
        cleanName: String,
        cleanEndpoint: String,
        currentNames: MutableSet<String>,
        currentEndpoints: MutableSet<String>
    ) {
        if (cleanName.isNotBlank()) {
            currentNames.remove(cleanName)
            currentNames.removeAll { saved ->
                ServerNode.normalizeName(saved) == cleanName
            }
        }
        if (cleanEndpoint.isNotBlank()) {
            currentEndpoints.remove(cleanEndpoint)
            currentEndpoints.removeAll { it.trim().equals(cleanEndpoint, ignoreCase = true) }
        }
    }

    /**
     * Atomically updates/heals [Favorite2Entry] records after a subscription refresh (1-to-1)
     * without EVER deleting entries whose servers are temporarily absent (e.g., flaky network/panel).
     */
    suspend fun saveHealedFavorite2State(
        entries: List<Favorite2Entry>,
        legacyIdsToRemove: Set<String> = emptySet(),
        legacyNamesToRemove: Set<String> = emptySet(),
        clearLegacyEndpoints: Boolean = false
    ) {
        context.waveSettingsDataStore.edit { prefs ->
            prefs[Keys.FAVORITE2_ENTRIES_JSON] = json.encodeToString(entries.distinctBy { it.id })
            if (legacyIdsToRemove.isNotEmpty()) {
                val cur = prefs[Keys.FAVORITE2_SERVER_IDS]?.toMutableSet() ?: mutableSetOf()
                if (cur.removeAll(legacyIdsToRemove)) {
                    prefs[Keys.FAVORITE2_SERVER_IDS] = cur
                }
            }
            if (legacyNamesToRemove.isNotEmpty()) {
                val cur = prefs[Keys.FAVORITE2_SERVER_NAMES]?.toMutableSet() ?: mutableSetOf()
                if (cur.removeAll(legacyNamesToRemove)) {
                    prefs[Keys.FAVORITE2_SERVER_NAMES] = cur
                }
            }
            if (clearLegacyEndpoints) {
                val cur = prefs[Keys.FAVORITE2_SERVER_ENDPOINTS]
                if (!cur.isNullOrEmpty()) {
                    prefs[Keys.FAVORITE2_SERVER_ENDPOINTS] = emptySet()
                }
            }
        }
    }

    suspend fun toggleNonMoscowExcludedServer(normalizedName: String) {
        if (normalizedName.isBlank()) return
        context.waveSettingsDataStore.edit { prefs ->
            val current = prefs[Keys.NON_MOSCOW_EXCLUDED_SERVER_NAMES]?.toMutableSet() ?: mutableSetOf()
            if (!current.add(normalizedName)) {
                current.remove(normalizedName)
            }
            prefs[Keys.NON_MOSCOW_EXCLUDED_SERVER_NAMES] = current
        }
    }

    suspend fun setNonMoscowExcludedServers(normalizedNames: Set<String>) {
        context.waveSettingsDataStore.edit { prefs ->
            prefs[Keys.NON_MOSCOW_EXCLUDED_SERVER_NAMES] = normalizedNames.filter { it.isNotBlank() }.toSet()
        }
    }

    suspend fun saveCustomAutoSelectGroup(group: CustomAutoSelectGroup) {
        context.waveSettingsDataStore.edit { prefs ->
            val existing = prefs[Keys.CUSTOM_AUTO_SELECT_GROUPS]
                ?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatching { json.decodeFromString<List<CustomAutoSelectGroup>>(raw) }.getOrNull() }
                ?.toMutableList()
                ?: mutableListOf()
            val cleaned = group.copy(
                name = group.name.trim(),
                serverNames = group.serverNames.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            )
            val idx = existing.indexOfFirst { it.id == cleaned.id }
            if (idx >= 0) {
                existing[idx] = cleaned
            } else {
                existing.add(cleaned)
            }
            prefs[Keys.CUSTOM_AUTO_SELECT_GROUPS] = json.encodeToString(existing)
        }
    }

    suspend fun deleteCustomAutoSelectGroup(groupId: String) {
        context.waveSettingsDataStore.edit { prefs ->
            val existing = prefs[Keys.CUSTOM_AUTO_SELECT_GROUPS]
                ?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatching { json.decodeFromString<List<CustomAutoSelectGroup>>(raw) }.getOrNull() }
                ?.filterNot { it.id == groupId }
                ?: emptyList()
            prefs[Keys.CUSTOM_AUTO_SELECT_GROUPS] = json.encodeToString(existing)
            if (prefs[Keys.SELECTED_CUSTOM_AUTO_ID] == groupId) {
                prefs.remove(Keys.SELECTED_CUSTOM_AUTO_ID)
                if (prefs[Keys.SELECTION_MODE] == SelectionMode.AUTO_CUSTOM.name) {
                    prefs[Keys.SELECTION_MODE] = SelectionMode.AUTO_GLOBAL.name
                }
            }
        }
    }

    @SuppressLint("HardwareIds")
    private fun deriveStableHardwareId(): String {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.takeIf { it.isNotBlank() && it != "9774d56d682e549c" }
        val seed = androidId ?: UUID.randomUUID().toString()
        return sha256Hex("wavevpn-hwid:$seed").take(16)
    }

    private fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
