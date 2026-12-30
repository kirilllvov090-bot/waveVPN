package com.wavevpn.app.ui.screens.myip

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.wavevpn.app.data.repository.IpCheckRepository
import com.wavevpn.app.domain.model.ConnectionState
import com.wavevpn.app.domain.model.IpInfo
import com.wavevpn.app.vpn.TunnelManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class MyIpUiState(
    val isLoading: Boolean = false,
    val ipInfo: IpInfo? = null,
    val errorMessage: String? = null,
    val isVpnConnected: Boolean = false
)

@HiltViewModel
class MyIpViewModel @Inject constructor(
    private val ipCheckRepository: IpCheckRepository,
    private val tunnelManager: TunnelManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        MyIpUiState(isVpnConnected = tunnelManager.connectionState.value is ConnectionState.Connected)
    )
    val uiState: StateFlow<MyIpUiState> = _uiState.asStateFlow()

    private var checkJob: kotlinx.coroutines.Job? = null
    private var lastObservedKey: Pair<Boolean, String?> = stateKey(tunnelManager.connectionState.value)

    private fun stateKey(state: ConnectionState): Pair<Boolean, String?> = when (state) {
        is ConnectionState.Connected -> true to state.server.id
        else -> false to null
    }

    init {
        viewModelScope.launch {
            tunnelManager.connectionState
                .map { state ->
                    val isConnected = state is ConnectionState.Connected
                    val activeServerId = (state as? ConnectionState.Connected)?.server?.id
                    val isDisconnected = state is ConnectionState.Disconnected
                    Triple(isConnected, activeServerId, isDisconnected)
                }
                .distinctUntilChanged()
                .collect { (isConnected, activeServerId, isDisconnected) ->
                    _uiState.update { it.copy(isVpnConnected = isConnected) }
                    val key = isConnected to activeServerId
                    if (key != lastObservedKey) {
                        lastObservedKey = key
                        if (isConnected) {
                            checkIpNow(settleDelayMs = 350L)
                        } else if (isDisconnected) {
                            checkIpNow(settleDelayMs = 200L)
                        }
                    }
                }
        }
        checkIpNow()
    }

    fun checkIpNow(settleDelayMs: Long = 0L) {
        checkJob?.cancel()
        checkJob = viewModelScope.launch {
            val initialVpnOn = tunnelManager.connectionState.value is ConnectionState.Connected
            _uiState.update { it.copy(isLoading = true, errorMessage = null, isVpnConnected = initialVpnOn) }
            if (settleDelayMs > 0L) {
                delay(settleDelayMs)
            }
            val vpnOn = tunnelManager.connectionState.value is ConnectionState.Connected
            val result = ipCheckRepository.fetchCurrentIp(isVpnActive = vpnOn)
            result.fold(
                onSuccess = { info ->
                    _uiState.update {
                        it.copy(isLoading = false, ipInfo = info, errorMessage = null, isVpnConnected = vpnOn)
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = err.localizedMessage ?: "Не удалось определить IP. Проверьте интернет-соединение."
                        )
                    }
                }
            )
        }
    }
}
