package com.wavevpn.app.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.wavevpn.app.data.preferences.SettingsDataStore
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val settings = settingsDataStore.getCurrentSettings()
                val wasConnected = settingsDataStore.wasConnectedBeforeReboot()
                val hasPermission = VpnService.prepare(context) == null
                if (settings.bootAutoReconnect && wasConnected && hasPermission) {
                    Timber.d("Restoring WaveVPN tunnel after device boot")
                    tunnelManager.connect()
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to auto-reconnect WaveVPN on boot")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
