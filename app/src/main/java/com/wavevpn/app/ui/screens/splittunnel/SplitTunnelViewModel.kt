package com.wavevpn.app.ui.screens.splittunnel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.wavevpn.app.data.preferences.SettingsDataStore
import com.wavevpn.app.data.repository.InstalledAppsRepository
import com.wavevpn.app.domain.model.InstalledAppInfo
import com.wavevpn.app.domain.model.SplitTunnelMode
import com.wavevpn.app.vpn.TunnelManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SplitTunnelUiState(
    val mode: SplitTunnelMode = SplitTunnelMode.ALL_APPS,
    val selectedPackages: Set<String> = emptySet(),
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val filteredApps: List<InstalledAppInfo> = emptyList(),
    val searchQuery: String = "",
    val showSystemApps: Boolean = false,
    val isLoading: Boolean = true
)

@HiltViewModel
class SplitTunnelViewModel @Inject constructor(
    private val settingsDataStore: SettingsDataStore,
    private val installedAppsRepository: InstalledAppsRepository,
    private val tunnelManager: TunnelManager
) : ViewModel() {

    private data class FilterState(
        val apps: List<InstalledAppInfo> = emptyList(),
        val query: String = "",
        val showSystem: Boolean = false,
        val isLoading: Boolean = true
    )

    private val localState = MutableStateFlow(FilterState())

    val uiState: StateFlow<SplitTunnelUiState> = combine(
        settingsDataStore.settingsFlow,
        localState
    ) { settings, local ->
        val q = local.query.trim().lowercase()
        val selected = settings.splitTunnelPackages
        val filtered = local.apps.filter { app ->
            q.isEmpty() ||
                app.appName.lowercase().contains(q) ||
                app.packageName.lowercase().contains(q)
        }.sortedWith(
            compareByDescending<InstalledAppInfo> { it.packageName in selected }
                .thenBy { it.appName.lowercase() }
        )
        SplitTunnelUiState(
            mode = settings.splitTunnelMode,
            selectedPackages = selected,
            installedApps = local.apps,
            filteredApps = filtered,
            searchQuery = local.query,
            showSystemApps = local.showSystem,
            isLoading = local.isLoading
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = SplitTunnelUiState()
        )

    init {
        loadApps(includeSystem = false)
    }

    fun setMode(mode: SplitTunnelMode) {
        viewModelScope.launch {
            runCatching {
                settingsDataStore.setSplitTunnelMode(mode)
                tunnelManager.applySplitTunnelingIfConnected()
            }
        }
    }

    fun togglePackage(packageName: String) {
        viewModelScope.launch {
            runCatching {
                settingsDataStore.toggleSplitTunnelPackage(packageName)
                tunnelManager.applySplitTunnelingIfConnected()
            }
        }
    }

    fun updateSearchQuery(query: String) {
        localState.update { it.copy(query = query) }
    }

    fun toggleShowSystemApps(show: Boolean) {
        loadApps(includeSystem = show)
    }

    private fun loadApps(includeSystem: Boolean) {
        viewModelScope.launch {
            localState.update { it.copy(isLoading = true, showSystem = includeSystem) }
            val apps = runCatching {
                installedAppsRepository.loadInstalledApps(includeSystemApps = includeSystem)
            }.getOrDefault(emptyList())
            localState.update { it.copy(apps = apps, isLoading = false) }
        }
    }
}
