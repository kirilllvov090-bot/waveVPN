package com.wavevpn.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.example.R
import com.wavevpn.app.domain.model.ConnectionState
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.vpn.VpnToggleActivity
import com.wavevpn.app.vpn.WaveVpnService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

abstract class BaseWaveWidgetProvider(
    private val style: WaveWidgetStyle
) : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        receiverScope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    WaveWidgetUpdater.updateStyleNow(appContext, style)
                }
            } catch (err: Throwable) {
                Timber.w(err, "Widget onEnabled failed for %s", style.id)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        receiverScope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    WaveWidgetUpdater.updateStyleNow(appContext, style, appWidgetIds)
                }
            } catch (err: Throwable) {
                Timber.w(err, "Widget onUpdate failed for %s", style.id)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        receiverScope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    WaveWidgetUpdater.updateStyleNow(appContext, style, intArrayOf(appWidgetId))
                }
            } catch (err: Throwable) {
                Timber.w(err, "Widget resize update failed for %s", style.id)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/** Style 0 (1×1): Minimalist Material 3 single-tap VPN toggle with concentric waves */
class WaveMiniWidgetProvider : BaseWaveWidgetProvider(WaveWidgetStyle.MINI)

/** Style 1 (2×2): Compact Material 3 Wave Orb with sculpted waves around toggle */
class WaveOrbWidgetProvider : BaseWaveWidgetProvider(WaveWidgetStyle.ORB)

/** Style 2 (4×1): Sleek Material 3 Capsule Bar */
class WavePillWidgetProvider : BaseWaveWidgetProvider(WaveWidgetStyle.PILL)

/** Style 3 (4×2): Expressive Material 3 Status Card with server switch & wave orb */
class WaveCardWidgetProvider : BaseWaveWidgetProvider(WaveWidgetStyle.CARD)

/** Style 4 (4×2): Material 3 Quick Modes Dashboard (Fastest / FR / NL / DE + toggle) */
class WaveQuickModesWidgetProvider : BaseWaveWidgetProvider(WaveWidgetStyle.QUICK_MODES)

/** Style 5 (4×3): Material 3 Hero Wave Monitor with live download/upload speed & traffic */
class WaveMonitorWidgetProvider : BaseWaveWidgetProvider(WaveWidgetStyle.MONITOR)

/**
 * Handles widget toggle, server switch, and quick-mode actions silently in the background
 * WITHOUT opening the app UI.
 *
 * Uses synchronous ContextCompat.startForegroundService() inside onReceive() while Android 12–16's
 * AppWidget FGS-start exemption is active, so background auto-select & tunnel start always succeed.
 * Falls back to invisible VpnToggleActivity only if one-time Android VPN permission is required.
 */
class WaveWidgetActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext
        val entryPoint = runCatching {
            EntryPointAccessors.fromApplication(appContext, WaveWidgetEntryPoint::class.java)
        }.getOrNull() ?: return

        val tunnelManager = entryPoint.tunnelManager()

        when (action) {
            WaveWidgetUpdater.ACTION_TOGGLE_VPN -> {
                val pending = goAsync()
                when (tunnelManager.connectionState.value) {
                    is ConnectionState.Connected,
                    is ConnectionState.Connecting,
                    is ConnectionState.Disconnecting -> {
                        tunnelManager.disconnect()
                        refreshWidgetsAsync(appContext, pending)
                    }
                    is ConnectionState.Disconnected,
                    is ConnectionState.Error -> {
                        if (VpnService.prepare(appContext) == null) {
                            startSilentWidgetService(
                                context = appContext,
                                serviceAction = WaveVpnService.ACTION_WIDGET_CONNECT
                            ) {
                                tunnelManager.connect()
                            }
                            refreshWidgetsAsync(appContext, pending)
                        } else {
                            pending.finish()
                            launchTransparentConsent(appContext)
                        }
                    }
                }
            }

            WaveWidgetUpdater.ACTION_SWITCH_SERVER -> {
                val pending = goAsync()
                if (VpnService.prepare(appContext) == null) {
                    startSilentWidgetService(
                        context = appContext,
                        serviceAction = WaveVpnService.ACTION_WIDGET_SWITCH
                    ) {
                        tunnelManager.refreshOrSwitchServer()
                    }
                    refreshWidgetsAsync(appContext, pending)
                } else {
                    pending.finish()
                    launchTransparentConsent(appContext)
                }
            }

            WaveWidgetUpdater.ACTION_SELECT_MODE -> {
                val modeName = intent.getStringExtra(WaveWidgetUpdater.EXTRA_SELECTION_MODE) ?: return
                val mode = runCatching { SelectionMode.valueOf(modeName) }.getOrNull() ?: return
                val countryCode = intent.getStringExtra(WaveWidgetUpdater.EXTRA_COUNTRY_CODE)
                val pending = goAsync()

                if (VpnService.prepare(appContext) == null) {
                    startSilentWidgetService(
                        context = appContext,
                        serviceAction = WaveVpnService.ACTION_WIDGET_SELECT_MODE,
                        modeName = mode.name,
                        countryCode = countryCode
                    ) {
                        tunnelManager.connectWithMode(
                            mode = mode,
                            serverId = null,
                            autoCountryCode = countryCode
                        )
                    }
                    refreshWidgetsAsync(appContext, pending)
                } else {
                    actionScope.launch {
                        try {
                            entryPoint.settingsDataStore().setSelectionMode(
                                mode = mode,
                                serverId = null,
                                autoCountryCode = countryCode
                            )
                            WaveWidgetUpdater.updateAllNow(appContext)
                        } finally {
                            pending.finish()
                        }
                    }
                    launchTransparentConsent(appContext)
                }
            }
        }
    }

    private fun startSilentWidgetService(
        context: Context,
        serviceAction: String,
        modeName: String? = null,
        countryCode: String? = null,
        directFallback: () -> Unit
    ) {
        val serviceIntent = Intent(context, WaveVpnService::class.java).apply {
            action = serviceAction
            if (modeName != null) putExtra(WaveVpnService.EXTRA_SELECTION_MODE, modeName)
            if (!countryCode.isNullOrBlank()) putExtra(WaveVpnService.EXTRA_COUNTRY_CODE, countryCode)
        }
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }.onFailure { err ->
            Timber.w(err, "Foreground bootstrap from widget failed, trying direct fallback")
            runCatching { directFallback() }
                .onFailure { launchTransparentConsent(context) }
        }
    }

    private fun refreshWidgetsAsync(context: Context, pending: PendingResult) {
        actionScope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    WaveWidgetUpdater.updateAllNow(context)
                }
            } catch (err: Throwable) {
                Timber.w(err, "Immediate widget refresh after action failed")
            } finally {
                pending.finish()
            }
        }
    }

    private fun launchTransparentConsent(context: Context) {
        val consentIntent = Intent(context, VpnToggleActivity::class.java).apply {
            action = VpnToggleActivity.ACTION_TOGGLE_VPN
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching {
            context.startActivity(consentIntent)
        }.onFailure { err ->
            Timber.w(err, "Failed to launch VPN consent from widget")
            Toast.makeText(context, R.string.toast_vpn_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
