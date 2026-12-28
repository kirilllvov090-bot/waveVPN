package com.wavevpn.app.ui.screens.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.wavevpn.app.data.preferences.SettingsDataStore
import com.wavevpn.app.data.repository.SubscriptionRepository
import com.wavevpn.app.data.worker.SubscriptionSyncWorker
import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.CustomAutoSelectGroup
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.ThemeMode
import com.wavevpn.app.vpn.AmneziaWgCoreWrapper
import com.wavevpn.app.vpn.TunnelManager
import com.wavevpn.app.vpn.XrayCoreWrapper
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class SettingsUiState(
    val settings: AppSettings = AppSettings(),
    val servers: List<ServerNode> = emptyList(),
    val availableNormalizedServerNames: Set<String> = emptySet(),
    val subscriptionCount: Int = 0,
    val serverCount: Int = 0,
    val coreVersion: String = "Xray-core 26.6.27",
    val amneziaVersion: String = "AmneziaWG 2.3.7",
    val isNativeLibXray: Boolean = true,
    val isRefreshingSubscriptions: Boolean = false,
    val refreshFeedback: String? = null
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsDataStore: SettingsDataStore,
    private val subscriptionRepository: SubscriptionRepository,
    private val tunnelManager: TunnelManager,
    private val xrayCoreWrapper: XrayCoreWrapper,
    private val amneziaWgCoreWrapper: AmneziaWgCoreWrapper
) : ViewModel() {

    private data class RefreshUi(
        val isRefreshing: Boolean = false,
        val feedback: String? = null,
        val coreVersion: String = "Xray-core 26.6.27",
        val amneziaVersion: String = "AmneziaWG 2.3.7",
        val isNativeLibXray: Boolean = true
    )

    private val refreshUi = MutableStateFlow(RefreshUi())

    init {
        // Perform HWID init and Xray version query off the Main Thread so opening Settings never blocks or crashes
        viewModelScope.launch {
            runCatching { settingsDataStore.getOrCreateDeviceHwid() }
            val (xrayVer, xrayNative, awgVer) = withContext(Dispatchers.IO) {
                Triple(
                    runCatching { xrayCoreWrapper.coreVersion }.getOrDefault("Xray-core 26.6.27"),
                    runCatching { xrayCoreWrapper.isNativeLibXrayAvailable }.getOrDefault(true),
                    runCatching { amneziaWgCoreWrapper.coreVersion }.getOrDefault("AmneziaWG 2.3.7")
                )
            }
            refreshUi.update {
                it.copy(
                    coreVersion = xrayVer,
                    isNativeLibXray = xrayNative,
                    amneziaVersion = awgVer
                )
            }
        }
    }

    /**
     * Ignore latency-only Room ticks when recomposing SettingsScreen so background ping sweeps
     * never trigger useless recompositions of the Settings screen.
     */
    private val stableServersFlow = subscriptionRepository.serversFlow
        .distinctUntilChanged { old, new ->
            old.size == new.size && old.indices.all { i ->
                old[i].id == new[i].id && old[i].name == new[i].name && old[i].countryCode == new[i].countryCode
            }
        }

    val uiState: StateFlow<SettingsUiState> = combine(
        settingsDataStore.settingsFlow,
        subscriptionRepository.subscriptionsFlow.map { it.size }.distinctUntilChanged(),
        stableServersFlow,
        refreshUi,
        subscriptionRepository.isSyncingFlow
    ) { settings, subCount, servers, refresh, repoSyncing ->
        val normalizedNames = servers.mapTo(HashSet(servers.size)) { it.normalizedName }
        SettingsUiState(
            settings = settings,
            servers = servers,
            availableNormalizedServerNames = normalizedNames,
            subscriptionCount = subCount,
            serverCount = servers.size,
            coreVersion = refresh.coreVersion,
            amneziaVersion = refresh.amneziaVersion,
            isNativeLibXray = refresh.isNativeLibXray,
            isRefreshingSubscriptions = refresh.isRefreshing || repoSyncing,
            refreshFeedback = refresh.feedback
        )
    }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = SettingsUiState(
                settings = settingsDataStore.getCachedStartupAppSettings()
            )
        )

    fun refreshAllSubscriptionsNow() {
        if (refreshUi.value.isRefreshing) return
        viewModelScope.launch {
            refreshUi.update { it.copy(isRefreshing = true, feedback = null) }
            val results = runCatching { subscriptionRepository.refreshAllSubscriptions() }
                .getOrDefault(emptyList())
            val anyChanged = results.any { it.getOrNull()?.changed == true }
            if (anyChanged) {
                tunnelManager.onSubscriptionsUpdated(changed = true)
            }
            val ok = results.count { it.isSuccess }
            val fail = results.count { it.isFailure }
            val message = when {
                results.isEmpty() -> "Добавьте URL-подписку на вкладке «Серверы»"
                fail == 0 -> "Обновлено подписок: $ok"
                else -> "Обновлено: $ok, с ошибкой: $fail"
            }
            refreshUi.update { it.copy(isRefreshing = false, feedback = message) }
        }
    }

    fun setSendHwid(enabled: Boolean) {
        viewModelScope.launch { runCatching { settingsDataStore.setSendHwid(enabled) } }
    }

    fun regenerateDeviceHwid() {
        viewModelScope.launch {
            runCatching {
                val next = settingsDataStore.regenerateDeviceHwid()
                refreshUi.update { it.copy(feedback = "Новый HWID: $next. Обновите подписки.") }
            }
        }
    }

    fun setAutoFailover(enabled: Boolean) {
        viewModelScope.launch { runCatching { settingsDataStore.setAutoFailover(enabled) } }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { runCatching { settingsDataStore.setThemeMode(mode) } }
    }

    fun setAutoRefreshHours(hours: Int) {
        viewModelScope.launch {
            runCatching {
                settingsDataStore.setAutoRefreshHours(hours)
                SubscriptionSyncWorker.schedule(context, hours)
            }
        }
    }

    fun setAutoRefreshOnLaunch(enabled: Boolean) {
        viewModelScope.launch {
            runCatching { settingsDataStore.setAutoRefreshOnLaunch(enabled) }
        }
    }

    fun setBootAutoReconnect(enabled: Boolean) {
        viewModelScope.launch { runCatching { settingsDataStore.setBootAutoReconnect(enabled) } }
    }

    fun setShowSpeedInNotification(enabled: Boolean) {
        viewModelScope.launch { runCatching { settingsDataStore.setShowSpeedInNotification(enabled) } }
    }

    fun setIpv6Enabled(enabled: Boolean) {
        viewModelScope.launch {
            runCatching {
                settingsDataStore.setIpv6Enabled(enabled)
                tunnelManager.applyTunnelSettingsIfConnected()
            }
        }
    }

    fun setTlsFragmentEnabled(enabled: Boolean) {
        viewModelScope.launch {
            runCatching {
                settingsDataStore.setTlsFragmentEnabled(enabled)
                tunnelManager.applyTunnelSettingsIfConnected()
            }
        }
    }

    fun setReducedAnimations(enabled: Boolean) {
        viewModelScope.launch {
            runCatching { settingsDataStore.setReducedAnimations(enabled) }
        }
    }

    fun toggleNonMoscowExcludedServer(normalizedName: String) {
        viewModelScope.launch {
            runCatching { settingsDataStore.toggleNonMoscowExcludedServer(normalizedName) }
        }
    }

    fun clearNonMoscowExcludedServers() {
        viewModelScope.launch {
            runCatching { settingsDataStore.setNonMoscowExcludedServers(emptySet()) }
        }
    }

    fun saveCustomAutoGroup(
        id: String?,
        name: String,
        normalizedServerNames: Set<String>
    ) {
        val trimmedName = name.trim()
        val cleanServers = normalizedServerNames.map { ServerNode.normalizeName(it) }.filter { it.isNotBlank() }.distinct()
        if (trimmedName.isEmpty() || cleanServers.isEmpty()) return
        viewModelScope.launch {
            runCatching {
                settingsDataStore.saveCustomAutoSelectGroup(
                    CustomAutoSelectGroup(
                        id = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                        name = trimmedName,
                        serverNames = cleanServers
                    )
                )
            }
        }
    }

    fun deleteCustomAutoGroup(groupId: String) {
        viewModelScope.launch {
            runCatching { settingsDataStore.deleteCustomAutoSelectGroup(groupId) }
        }
    }
}
