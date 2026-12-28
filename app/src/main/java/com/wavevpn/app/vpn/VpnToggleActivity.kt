package com.wavevpn.app.vpn

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.example.R
import com.wavevpn.app.domain.model.ConnectionState
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Invisible, no-history trampoline activity for toggling WaveVPN silently without opening the app UI.
 * Used by:
 * - Honor physical action/AI button (via App Shortcut or optional launcher alias)
 * - Static & pinned Android App Shortcuts
 * - One-time Android VPN permission confirmation when triggered from the Quick Settings tile
 */
@AndroidEntryPoint
class VpnToggleActivity : ComponentActivity() {

    @Inject
    lateinit var tunnelManager: TunnelManager

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            tunnelManager.connect()
            showBriefToast(getString(R.string.toast_vpn_connecting))
        } else {
            showBriefToast(getString(R.string.toast_vpn_permission_denied))
        }
        finishSilently()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent?.action == Intent.ACTION_CREATE_SHORTCUT) {
            returnLegacyShortcut()
            finishSilently()
            return
        }

        handleSilentToggle()
    }

    private fun handleSilentToggle() {
        when (tunnelManager.connectionState.value) {
            is ConnectionState.Connected,
            is ConnectionState.Connecting -> {
                tunnelManager.disconnect()
                showBriefToast(getString(R.string.toast_vpn_disconnected))
                finishSilently()
            }
            is ConnectionState.Disconnected,
            is ConnectionState.Disconnecting,
            is ConnectionState.Error -> {
                val prepareIntent = tunnelManager.prepareVpnIntent()
                if (prepareIntent == null) {
                    tunnelManager.connect()
                    showBriefToast(getString(R.string.toast_vpn_connecting))
                    finishSilently()
                } else {
                    vpnPermissionLauncher.launch(prepareIntent)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun returnLegacyShortcut() {
        val shortcutIntent = Intent(this, VpnToggleActivity::class.java).apply {
            action = ACTION_TOGGLE_VPN
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        val iconResource = Intent.ShortcutIconResource.fromContext(this, R.mipmap.ic_launcher)
        val resultIntent = Intent().apply {
            putExtra(Intent.EXTRA_SHORTCUT_INTENT, shortcutIntent)
            putExtra(Intent.EXTRA_SHORTCUT_NAME, getString(R.string.shortcut_toggle_short))
            putExtra(Intent.EXTRA_SHORTCUT_ICON_RESOURCE, iconResource)
        }
        setResult(RESULT_OK, resultIntent)
    }

    private fun showBriefToast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    private fun finishSilently() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val ACTION_TOGGLE_VPN = "com.wavevpn.app.ACTION_TOGGLE_VPN"
        const val SHORTCUT_ID_TOGGLE = "wavevpn_toggle_vpn"
        const val LAUNCHER_ALIAS_CLASS = "com.wavevpn.app.vpn.VpnToggleLauncherAlias"
    }
}
