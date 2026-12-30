package com.wavevpn.app.vpn

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.example.R
import com.wavevpn.app.domain.model.ConnectionState
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Android Quick Settings (notification shade / status bar) tile for WaveVPN.
 * Lights up natively like a system toggle when VPN is active and toggles VPN ON/OFF
 * directly without launching the app UI.
 */
@AndroidEntryPoint
class WaveVpnTileService : TileService() {

    @Inject
    lateinit var tunnelManager: TunnelManager

    private var tileScope: CoroutineScope? = null
    private var stateCollectJob: Job? = null

    override fun onTileAdded() {
        super.onTileAdded()
        renderTileState(tunnelManager.connectionState.value)
    }

    override fun onStartListening() {
        super.onStartListening()
        renderTileState(tunnelManager.connectionState.value)

        stateCollectJob?.cancel()
        val scope = tileScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also {
            tileScope = it
        }
        stateCollectJob = scope.launch {
            tunnelManager.connectionState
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
                .collect { state ->
                    renderTileState(state)
                }
        }
    }

    override fun onStopListening() {
        stateCollectJob?.cancel()
        stateCollectJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        stateCollectJob?.cancel()
        stateCollectJob = null
        tileScope?.cancel()
        tileScope = null
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val currentState = tunnelManager.connectionState.value
        when (currentState) {
            is ConnectionState.Connected,
            is ConnectionState.Connecting,
            is ConnectionState.Disconnecting -> {
                // Silent disconnect without opening the app
                renderTileState(ConnectionState.Disconnecting)
                tunnelManager.disconnect()
            }
            is ConnectionState.Disconnected,
            is ConnectionState.Error -> {
                val prepareIntent = VpnService.prepare(this)
                if (prepareIntent == null) {
                    // System VPN consent already granted — connect silently without launching app UI
                    renderTileState(ConnectionState.Connecting(statusHint = getString(R.string.status_connecting)))
                    tunnelManager.connect()
                } else {
                    // One-time Android VPN permission dialog via transparent no-UI activity
                    val consentAction = Runnable {
                        launchTransparentConsentActivity()
                    }
                    if (isLocked) {
                        unlockAndRun(consentAction)
                    } else {
                        consentAction.run()
                    }
                }
            }
        }
    }

    private fun launchTransparentConsentActivity() {
        val intent = Intent(this, VpnToggleActivity::class.java).apply {
            action = VpnToggleActivity.ACTION_TOGGLE_VPN
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    REQUEST_CODE_TILE_CONSENT,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }.onFailure { err ->
            Timber.e(err, "Failed to launch VPN consent from Quick Settings tile")
        }
    }

    private fun renderTileState(state: ConnectionState) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.qs_tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_wave_notification)

        when (state) {
            is ConnectionState.Connected -> {
                tile.state = Tile.STATE_ACTIVE
                val serverSubtitle = state.server.name.trim().ifBlank { getString(R.string.qs_tile_on) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = serverSubtitle.take(24)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    tile.stateDescription = "${getString(R.string.status_connected)}: $serverSubtitle"
                }
            }
            is ConnectionState.Connecting -> {
                tile.state = Tile.STATE_ACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.status_connecting)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    tile.stateDescription = getString(R.string.status_connecting)
                }
            }
            is ConnectionState.Disconnecting -> {
                tile.state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.status_disconnecting)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    tile.stateDescription = getString(R.string.status_disconnecting)
                }
            }
            is ConnectionState.Disconnected -> {
                tile.state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.qs_tile_off)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    tile.stateDescription = getString(R.string.status_disconnected)
                }
            }
            is ConnectionState.Error -> {
                tile.state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = getString(R.string.qs_tile_error)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    tile.stateDescription = state.message
                }
            }
        }

        runCatching { tile.updateTile() }
            .onFailure { err -> Timber.w(err, "Quick Settings tile update failed") }
    }

    companion object {
        private const val REQUEST_CODE_TILE_CONSENT = 4102

        fun requestTileUpdate(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, WaveVpnTileService::class.java)
                )
            }.onFailure { err ->
                Timber.d("Quick Settings tile refresh skipped: %s", err.message)
            }
        }
    }
}
