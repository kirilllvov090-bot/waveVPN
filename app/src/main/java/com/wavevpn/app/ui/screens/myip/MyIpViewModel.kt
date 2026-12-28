package com.wavevpn.app.ui.screens.myip

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.wavevpn.app.data.repository.IpCheckRepository
import com.wavevpn.app.domain.model.ConnectionState
import com.wavevpn.app.domain.model.IpInfo
import com.wavevpn.app.vpn.TunnelManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private var lastObservedVpnConnected: Boolean = tunnelManager.connectionState.value is ConnectionState.Connected

    init {
        viewModelScope.launch {
            tunnelManager.connectionState.collect { state ->
                val isConnected = state is ConnectionState.Connected
                _uiState.update { it.copy(isVpnConnected = isConnected) }
                if (isConnected != lastObservedVpnConnected) {
                    lastObservedVpnConnected = isConnected
                    if (state is ConnectionState.Connected || state is ConnectionState.Disconnected) {
                        checkIpNow()
                    }
                }
            }
        }
        checkIpNow()
    }

    fun checkIpNow() {
        checkJob?.cancel()
        checkJob = viewModelScope.launch {
            val vpnOn = tunnelManager.connectionState.value is ConnectionState.Connected
            _uiState.update { it.copy(isLoading = true, errorMessage = null, isVpnConnected = vpnOn) }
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
