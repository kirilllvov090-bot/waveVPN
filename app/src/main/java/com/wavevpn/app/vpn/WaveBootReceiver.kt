package com.wavevpn.app.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.wavevpn.app.data.preferences.SettingsDataStore
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class WaveBootReceiver : BroadcastReceiver() {

    @Inject lateinit var settingsDataStore: SettingsDataStore
    @Inject lateinit var tunnelManager: TunnelManager

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        bootScope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    val settings = settingsDataStore.getCurrentSettings()
                    val wasConnected = settingsDataStore.wasConnectedBeforeReboot()
                    val hasPermission = VpnService.prepare(appContext) == null
                    if (settings.bootAutoReconnect && wasConnected && hasPermission) {
                        // Android often delivers BOOT_COMPLETED 1-4s before Wi-Fi/LTE comes online
                        repeat(11) {
                            if (tunnelManager.isNetworkAvailable()) return@repeat
                            delay(500L)
                        }
                        if (tunnelManager.isNetworkAvailable()) {
                            Timber.d("Restoring WaveVPN tunnel after device boot")
                            tunnelManager.connect()
                        } else {
                            Timber.d("Skipping boot auto-reconnect: network still offline after 5.5s")
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to auto-reconnect WaveVPN on boot")
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val bootScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
