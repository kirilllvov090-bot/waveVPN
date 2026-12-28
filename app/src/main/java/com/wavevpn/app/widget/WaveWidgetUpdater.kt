package com.wavevpn.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Build
import android.widget.RemoteViews
import com.example.MainActivity
import com.example.R
import com.wavevpn.app.data.preferences.SettingsDataStore
import com.wavevpn.app.data.repository.SubscriptionRepository
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ThemeMode
import com.wavevpn.app.vpn.TunnelManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WaveWidgetEntryPoint {
    fun tunnelManager(): TunnelManager
    fun settingsDataStore(): SettingsDataStore
    fun subscriptionRepository(): SubscriptionRepository
}

object WaveWidgetUpdater {

    const val ACTION_TOGGLE_VPN = "com.wavevpn.app.widget.ACTION_TOGGLE_VPN"
    const val ACTION_SWITCH_SERVER = "com.wavevpn.app.widget.ACTION_SWITCH_SERVER"
    const val ACTION_SELECT_MODE = "com.wavevpn.app.widget.ACTION_SELECT_MODE"
    const val EXTRA_SELECTION_MODE = "extra_selection_mode"
    const val EXTRA_COUNTRY_CODE = "extra_country_code"

    private val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updateMutex = Mutex()
    private val coalesceLock = Any()
    private var pendingAllUpdateJob: Job? = null

    fun providerClassFor(style: WaveWidgetStyle): Class<out BaseWaveWidgetProvider> = when (style) {
        WaveWidgetStyle.MINI -> WaveMiniWidgetProvider::class.java
        WaveWidgetStyle.ORB -> WaveOrbWidgetProvider::class.java
        WaveWidgetStyle.PILL -> WavePillWidgetProvider::class.java
        WaveWidgetStyle.CARD -> WaveCardWidgetProvider::class.java
        WaveWidgetStyle.QUICK_MODES -> WaveQuickModesWidgetProvider::class.java
        WaveWidgetStyle.MONITOR -> WaveMonitorWidgetProvider::class.java
    }

    fun hasAnyActiveWidgets(context: Context): Boolean {
        val manager = AppWidgetManager.getInstance(context.applicationContext) ?: return false
        return WaveWidgetStyle.entries.any { style ->
            manager.getAppWidgetIds(ComponentName(context.applicationContext, providerClassFor(style))).isNotEmpty()
        }
    }

    fun hasActiveMonitorWidgets(context: Context): Boolean {
        val manager = AppWidgetManager.getInstance(context.applicationContext) ?: return false
        return manager.getAppWidgetIds(
            ComponentName(context.applicationContext, WaveMonitorWidgetProvider::class.java)
        ).isNotEmpty()
    }

    fun requestUpdateAll(context: Context) {
        val appContext = context.applicationContext
        if (!hasAnyActiveWidgets(appContext)) return
        synchronized(coalesceLock) {
            pendingAllUpdateJob?.cancel()
            pendingAllUpdateJob = updateScope.launch {
                delay(90L)
                runCatching { updateAllNow(appContext) }
                    .onFailure { err -> Timber.w(err, "Widget updateAll failed") }
            }
        }
    }

    fun requestUpdateStyle(context: Context, style: WaveWidgetStyle, appWidgetIds: IntArray? = null) {
        val appContext = context.applicationContext
        updateScope.launch {
            runCatching { updateStyleNow(appContext, style, appWidgetIds) }
                .onFailure { err -> Timber.w(err, "Widget updateStyle(%s) failed", style.id) }
        }
    }

    suspend fun updateAllNow(context: Context) = updateMutex.withLock {
        val appContext = context.applicationContext
        val manager = AppWidgetManager.getInstance(appContext) ?: return@withLock
        val activeByStyle = WaveWidgetStyle.entries.mapNotNull { style ->
            val ids = manager.getAppWidgetIds(ComponentName(appContext, providerClassFor(style)))
            if (ids.isNotEmpty()) style to ids else null
        }
        if (activeByStyle.isEmpty()) return@withLock

        val snapshot = loadSnapshot(appContext)
        val palette = WaveWidgetArtwork.resolvePalette(appContext, snapshot.themeMode)
        val forceSurfaceTint = isThemeOverriddenFromSystem(appContext, snapshot.themeMode)
        activeByStyle.forEach { (style, ids) ->
            runCatching {
                val views = buildRemoteViews(appContext, style, snapshot, palette, forceSurfaceTint)
                ids.forEach { id ->
                    runCatching { manager.updateAppWidget(id, views) }
                        .onFailure { err -> Timber.w(err, "Failed to push widget %s (#%d)", style.id, id) }
                }
            }.onFailure { err ->
                Timber.w(err, "Failed to build RemoteViews for %s", style.id)
            }
        }
    }

    suspend fun updateStyleNow(
        context: Context,
        style: WaveWidgetStyle,
        explicitIds: IntArray? = null
    ) = updateMutex.withLock {
        val appContext = context.applicationContext
        val manager = AppWidgetManager.getInstance(appContext) ?: return@withLock
        val ids = explicitIds?.takeIf { it.isNotEmpty() }
            ?: manager.getAppWidgetIds(ComponentName(appContext, providerClassFor(style)))
        if (ids.isEmpty()) return@withLock

        val snapshot = loadSnapshot(appContext)
        val palette = WaveWidgetArtwork.resolvePalette(appContext, snapshot.themeMode)
        val forceSurfaceTint = isThemeOverriddenFromSystem(appContext, snapshot.themeMode)
        val views = buildRemoteViews(appContext, style, snapshot, palette, forceSurfaceTint)
        ids.forEach { id ->
            runCatching { manager.updateAppWidget(id, views) }
                .onFailure { err -> Timber.w(err, "Failed to push widget %s (#%d)", style.id, id) }
        }
    }

    /**
     * Requests Android 8+ launcher to pin the selected WaveVPN Material 3 widget onto the home screen.
     */
    fun requestPinWidget(context: Context, style: WaveWidgetStyle): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return runCatching {
            val manager = AppWidgetManager.getInstance(context) ?: return false
            if (!manager.isRequestPinAppWidgetSupported) return false
            val provider = ComponentName(context, providerClassFor(style))
            manager.requestPinAppWidget(provider, null, null)
        }.getOrDefault(false)
    }

    private suspend fun loadSnapshot(context: Context): WaveWidgetSnapshot {
        val entryPoint = EntryPointAccessors.fromApplication(context, WaveWidgetEntryPoint::class.java)
        val connectionState = entryPoint.tunnelManager().connectionState.value
        val settings = entryPoint.settingsDataStore().getCurrentSettings()
        val servers = entryPoint.subscriptionRepository().getAllServers()
        return WaveWidgetStateResolver.resolve(connectionState, settings, servers)
    }

    private fun isThemeOverriddenFromSystem(context: Context, themeMode: ThemeMode): Boolean {
        val systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return themeMode == ThemeMode.WARM_BEIGE ||
            themeMode == ThemeMode.WARM_DARK ||
            (themeMode == ThemeMode.LIGHT && systemDark) ||
            (themeMode == ThemeMode.DARK && !systemDark)
    }

    private fun buildRemoteViews(
        context: Context,
        style: WaveWidgetStyle,
        snapshot: WaveWidgetSnapshot,
        palette: WaveWidgetPalette,
        forceSurfaceTint: Boolean
    ): RemoteViews = when (style) {
        WaveWidgetStyle.MINI -> buildMiniWidget(context, snapshot, palette, forceSurfaceTint)
        WaveWidgetStyle.ORB -> buildOrbWidget(context, snapshot, palette, forceSurfaceTint)
        WaveWidgetStyle.PILL -> buildPillWidget(context, snapshot, palette, forceSurfaceTint)
        WaveWidgetStyle.CARD -> buildCardWidget(context, snapshot, palette, forceSurfaceTint)
        WaveWidgetStyle.QUICK_MODES -> buildQuickModesWidget(context, snapshot, palette, forceSurfaceTint)
        WaveWidgetStyle.MONITOR -> buildMonitorWidget(context, snapshot, palette, forceSurfaceTint)
    }

    private fun buildMiniWidget(
        context: Context,
        snapshot: WaveWidgetSnapshot,
        palette: WaveWidgetPalette,
        forceSurfaceTint: Boolean
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_wave_mini)
        applyCardSurface(views, R.id.widget_mini_root, snapshot, palette, isPill = false, forceSurfaceTint = forceSurfaceTint)

        val orb = WaveWidgetArtwork.renderWaveToggleOrb(
            sizePx = 152,
            palette = palette,
            statusKind = snapshot.statusKind,
            phaseOffset = 0.25f
        )
        views.setImageViewBitmap(R.id.widget_mini_toggle, orb)

        // Entire 1x1 widget is a single silent VPN toggle button (ON <-> OFF)
        val togglePi = createActionPendingIntent(context, ACTION_TOGGLE_VPN, 5000)
        views.setOnClickPendingIntent(R.id.widget_mini_root, togglePi)
        views.setOnClickPendingIntent(R.id.widget_mini_toggle, togglePi)
        return views
    }

    private fun buildOrbWidget(
        context: Context,
        snapshot: WaveWidgetSnapshot,
        palette: WaveWidgetPalette,
        forceSurfaceTint: Boolean
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_wave_orb)
        applyCardSurface(views, R.id.widget_orb_root, snapshot, palette, isPill = false, forceSurfaceTint = forceSurfaceTint)

        val wave = WaveWidgetArtwork.renderBottomWaveRibbon(
            widthPx = 220,
            heightPx = 64,
            bottomCornerRadiusPx = 32f,
            palette = palette,
            statusKind = snapshot.statusKind,
            waveSeed = 0.6f
        )
        val orb = WaveWidgetArtwork.renderWaveToggleOrb(
            sizePx = 148,
            palette = palette,
            statusKind = snapshot.statusKind,
            phaseOffset = 0.45f
        )
        views.setImageViewBitmap(R.id.widget_orb_wave, wave)
        views.setImageViewBitmap(R.id.widget_orb_toggle, orb)

        views.setTextViewText(R.id.widget_orb_server_name, "${snapshot.serverFlag} ${snapshot.serverName}")
        views.setTextColor(R.id.widget_orb_server_name, palette.onSurface)

        val pingBit = snapshot.pingText
            .takeIf { it.isNotBlank() && snapshot.statusKind == WaveWidgetStatusKind.CONNECTED }
            ?.let { " • $it" }
            .orEmpty()
        views.setTextViewText(R.id.widget_orb_status, "${statusDotFor(snapshot.statusKind)} ${snapshot.statusLabel}$pingBit")
        views.setTextColor(R.id.widget_orb_status, statusTextColor(snapshot.statusKind, palette))

        // Tap anywhere on the card -> open WaveVPN; tap the Wave Orb -> silent VPN toggle
        views.setOnClickPendingIntent(R.id.widget_orb_root, createOpenAppPendingIntent(context, 5101))
        views.setOnClickPendingIntent(R.id.widget_orb_toggle, createActionPendingIntent(context, ACTION_TOGGLE_VPN, 5001))
        return views
    }

    private fun buildPillWidget(
        context: Context,
        snapshot: WaveWidgetSnapshot,
        palette: WaveWidgetPalette,
        forceSurfaceTint: Boolean
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_wave_pill)
        applyCardSurface(views, R.id.widget_pill_root, snapshot, palette, isPill = true, forceSurfaceTint = forceSurfaceTint)
        applyTonalContainerTint(views, R.id.widget_pill_flag, palette.surfaceContainer, forceSurfaceTint)

        val wave = WaveWidgetArtwork.renderBottomWaveRibbon(
            widthPx = 300,
            heightPx = 56,
            bottomCornerRadiusPx = 28f,
            palette = palette,
            statusKind = snapshot.statusKind,
            waveSeed = 1.4f
        )
        val orb = WaveWidgetArtwork.renderWaveToggleOrb(
            sizePx = 128,
            palette = palette,
            statusKind = snapshot.statusKind,
            phaseOffset = 1.0f
        )
        views.setImageViewBitmap(R.id.widget_pill_wave, wave)
        views.setImageViewBitmap(R.id.widget_pill_toggle, orb)

        views.setTextViewText(R.id.widget_pill_flag, snapshot.serverFlag)
        views.setTextViewText(R.id.widget_pill_server, snapshot.serverName)
        views.setTextColor(R.id.widget_pill_server, palette.onSurface)

        val statusLine = buildString {
            append(statusDotFor(snapshot.statusKind))
            append(' ')
            append(snapshot.statusLabel)
            if (snapshot.subtitle.isNotBlank()) {
                append(" • ")
                append(snapshot.subtitle)
            }
        }
        views.setTextViewText(R.id.widget_pill_status, statusLine)
        views.setTextColor(R.id.widget_pill_status, statusTextColor(snapshot.statusKind, palette))

        // Tap card -> open WaveVPN; tap Wave Orb -> silent VPN toggle
        views.setOnClickPendingIntent(R.id.widget_pill_root, createOpenAppPendingIntent(context, 5102))
        views.setOnClickPendingIntent(R.id.widget_pill_toggle, createActionPendingIntent(context, ACTION_TOGGLE_VPN, 5002))
        return views
    }

    private fun buildCardWidget(
        context: Context,
        snapshot: WaveWidgetSnapshot,
        palette: WaveWidgetPalette,
        forceSurfaceTint: Boolean
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_wave_card)
        applyCardSurface(views, R.id.widget_card_root, snapshot, palette, isPill = false, forceSurfaceTint = forceSurfaceTint)
        applyStatusPill(views, R.id.widget_card_status_pill, snapshot, palette, forceSurfaceTint)
        applyTonalContainerTint(views, R.id.widget_card_switch_btn, palette.surfaceContainer, forceSurfaceTint)

        val wave = WaveWidgetArtwork.renderBottomWaveRibbon(
            widthPx = 300,
            heightPx = 72,
            bottomCornerRadiusPx = 34f,
            palette = palette,
            statusKind = snapshot.statusKind,
            waveSeed = 2.1f
        )
        val orb = WaveWidgetArtwork.renderWaveToggleOrb(
            sizePx = 156,
            palette = palette,
            statusKind = snapshot.statusKind,
            phaseOffset = 0.25f
        )

        views.setImageViewBitmap(R.id.widget_card_wave, wave)
        views.setImageViewBitmap(R.id.widget_card_toggle, orb)
        views.setInt(R.id.widget_card_switch_btn, "setColorFilter", palette.primary)

        views.setTextViewText(R.id.widget_card_flag, snapshot.serverFlag)
        views.setTextViewText(R.id.widget_card_server, snapshot.serverName)
        views.setTextColor(R.id.widget_card_server, palette.onSurface)

        views.setTextViewText(R.id.widget_card_subtitle, snapshot.subtitle)
        views.setTextColor(R.id.widget_card_subtitle, palette.onSurfaceVariant)

        // Tap card -> open WaveVPN; tap Wave Orb -> silent toggle; tap Refresh -> silent switch server
        views.setOnClickPendingIntent(R.id.widget_card_root, createOpenAppPendingIntent(context, 5103))
        views.setOnClickPendingIntent(R.id.widget_card_toggle, createActionPendingIntent(context, ACTION_TOGGLE_VPN, 5003))
        views.setOnClickPendingIntent(R.id.widget_card_switch_btn, createActionPendingIntent(context, ACTION_SWITCH_SERVER, 5013))
        return views
    }

    private fun buildQuickModesWidget(
        context: Context,
        snapshot: WaveWidgetSnapshot,
        palette: WaveWidgetPalette,
        forceSurfaceTint: Boolean
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_wave_quick_modes)
        applyCardSurface(views, R.id.widget_modes_root, snapshot, palette, isPill = false, forceSurfaceTint = forceSurfaceTint)
        applyTonalContainerTint(views, R.id.widget_modes_flag, palette.surfaceContainer, forceSurfaceTint)

        val wave = WaveWidgetArtwork.renderBottomWaveRibbon(
            widthPx = 300,
            heightPx = 68,
            bottomCornerRadiusPx = 34f,
            palette = palette,
            statusKind = snapshot.statusKind,
            waveSeed = 2.9f
        )
        val orb = WaveWidgetArtwork.renderWaveToggleOrb(
            sizePx = 136,
            palette = palette,
            statusKind = snapshot.statusKind,
            phaseOffset = 1.55f
        )

        views.setImageViewBitmap(R.id.widget_modes_wave, wave)
        views.setImageViewBitmap(R.id.widget_modes_toggle, orb)
        views.setTextViewText(R.id.widget_modes_flag, snapshot.serverFlag)
        views.setTextViewText(R.id.widget_modes_server, snapshot.serverName)
        views.setTextColor(R.id.widget_modes_server, palette.onSurface)

        val statusSummary = "${statusDotFor(snapshot.statusKind)} ${snapshot.statusLabel} • ${snapshot.subtitle}"
        views.setTextViewText(R.id.widget_modes_status, statusSummary)
        views.setTextColor(R.id.widget_modes_status, statusTextColor(snapshot.statusKind, palette))

        val isFast = snapshot.selectionMode == SelectionMode.AUTO_EXCEPT_MOSCOW ||
            snapshot.selectionMode == SelectionMode.AUTO_GLOBAL
        val isFr = snapshot.selectionMode == SelectionMode.AUTO_FRANCE ||
            (snapshot.selectionMode == SelectionMode.AUTO_COUNTRY && snapshot.autoCountryCode.equals("FR", ignoreCase = true))
        val isNl = snapshot.selectionMode == SelectionMode.AUTO_COUNTRY &&
            snapshot.autoCountryCode.equals("NL", ignoreCase = true)
        val isDe = snapshot.selectionMode == SelectionMode.AUTO_COUNTRY &&
            snapshot.autoCountryCode.equals("DE", ignoreCase = true)

        bindModeChip(views, context, R.id.widget_chip_fast, isFast, palette, forceSurfaceTint, SelectionMode.AUTO_EXCEPT_MOSCOW, null, 5201)
        bindModeChip(views, context, R.id.widget_chip_fr, isFr, palette, forceSurfaceTint, SelectionMode.AUTO_FRANCE, "FR", 5202)
        bindModeChip(views, context, R.id.widget_chip_nl, isNl, palette, forceSurfaceTint, SelectionMode.AUTO_COUNTRY, "NL", 5203)
        bindModeChip(views, context, R.id.widget_chip_de, isDe, palette, forceSurfaceTint, SelectionMode.AUTO_COUNTRY, "DE", 5204)

        // Tap card -> open WaveVPN; tap Wave Orb -> silent VPN toggle; tap chips -> silent mode connect
        views.setOnClickPendingIntent(R.id.widget_modes_root, createOpenAppPendingIntent(context, 5104))
        views.setOnClickPendingIntent(R.id.widget_modes_toggle, createActionPendingIntent(context, ACTION_TOGGLE_VPN, 5004))
        return views
    }

    private fun buildMonitorWidget(
        context: Context,
        snapshot: WaveWidgetSnapshot,
        palette: WaveWidgetPalette,
        forceSurfaceTint: Boolean
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_wave_monitor)
        applyCardSurface(views, R.id.widget_monitor_root, snapshot, palette, isPill = false, forceSurfaceTint = forceSurfaceTint)
        applyStatusPill(views, R.id.widget_monitor_status, snapshot, palette, forceSurfaceTint)
        applyTonalContainerTint(views, R.id.widget_monitor_switch_btn, palette.surfaceContainer, forceSurfaceTint)
        applyTonalContainerTint(views, R.id.widget_monitor_stat1, palette.surfaceContainer, forceSurfaceTint)
        applyTonalContainerTint(views, R.id.widget_monitor_stat2, palette.surfaceContainer, forceSurfaceTint)

        val wave = WaveWidgetArtwork.renderBottomWaveRibbon(
            widthPx = 300,
            heightPx = 76,
            bottomCornerRadiusPx = 34f,
            palette = palette,
            statusKind = snapshot.statusKind,
            waveSeed = 3.6f
        )
        val orb = WaveWidgetArtwork.renderWaveToggleOrb(
            sizePx = 156,
            palette = palette,
            statusKind = snapshot.statusKind,
            phaseOffset = 0.85f
        )

        views.setImageViewBitmap(R.id.widget_monitor_wave, wave)
        views.setImageViewBitmap(R.id.widget_monitor_toggle, orb)
        views.setInt(R.id.widget_monitor_switch_btn, "setColorFilter", palette.primary)

        views.setTextColor(R.id.widget_monitor_brand, palette.onSurface)
        views.setTextViewText(R.id.widget_monitor_flag, snapshot.serverFlag)
        views.setTextViewText(R.id.widget_monitor_server, snapshot.serverName)
        views.setTextColor(R.id.widget_monitor_server, palette.onSurface)
        views.setTextViewText(R.id.widget_monitor_subtitle, snapshot.subtitle)
        views.setTextColor(R.id.widget_monitor_subtitle, palette.onSurfaceVariant)

        if (snapshot.statusKind == WaveWidgetStatusKind.CONNECTED) {
            views.setTextViewText(R.id.widget_monitor_stat1_label, "↓ Загрузка • ${snapshot.totalRxText}")
            views.setTextViewText(R.id.widget_monitor_stat1_value, snapshot.downloadSpeedText)
            views.setTextViewText(R.id.widget_monitor_stat2_label, "↑ Отдача • ${snapshot.totalTxText}")
            views.setTextViewText(R.id.widget_monitor_stat2_value, snapshot.uploadSpeedText)
        } else {
            views.setTextViewText(R.id.widget_monitor_stat1_label, "Режим выбора")
            views.setTextViewText(R.id.widget_monitor_stat1_value, snapshot.modeLabel)
            views.setTextViewText(R.id.widget_monitor_stat2_label, "Серверы • Избранное")
            views.setTextViewText(
                R.id.widget_monitor_stat2_value,
                "${snapshot.totalServers} • ★ ${snapshot.favoriteCount}"
            )
        }
        views.setTextColor(R.id.widget_monitor_stat1_label, palette.onSurfaceVariant)
        views.setTextColor(R.id.widget_monitor_stat1_value, palette.onSurface)
        views.setTextColor(R.id.widget_monitor_stat2_label, palette.onSurfaceVariant)
        views.setTextColor(R.id.widget_monitor_stat2_value, palette.onSurface)

        // Tap card -> open WaveVPN; tap Wave Orb -> silent toggle; tap Refresh -> silent switch server
        views.setOnClickPendingIntent(R.id.widget_monitor_root, createOpenAppPendingIntent(context, 5105))
        views.setOnClickPendingIntent(R.id.widget_monitor_toggle, createActionPendingIntent(context, ACTION_TOGGLE_VPN, 5005))
        views.setOnClickPendingIntent(R.id.widget_monitor_switch_btn, createActionPendingIntent(context, ACTION_SWITCH_SERVER, 5015))
        return views
    }

    private fun applyCardSurface(
        views: RemoteViews,
        rootId: Int,
        snapshot: WaveWidgetSnapshot,
        palette: WaveWidgetPalette,
        isPill: Boolean,
        forceSurfaceTint: Boolean
    ) {
        val bgRes = when {
            isPill && snapshot.isActive -> R.drawable.widget_m3_pill_bg_connected
            isPill -> R.drawable.widget_m3_pill_bg
            snapshot.isActive -> R.drawable.widget_m3_card_bg_connected
            else -> R.drawable.widget_m3_card_bg
        }
        views.setInt(rootId, "setBackgroundResource", bgRes)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val tint = if (forceSurfaceTint) {
                ColorStateList.valueOf(if (snapshot.isActive) palette.surfaceConnected else palette.surface)
            } else {
                null
            }
            views.setColorStateList(rootId, "setBackgroundTintList", tint)
        }
    }

    private fun applyTonalContainerTint(
        views: RemoteViews,
        viewId: Int,
        containerColor: Int,
        forceSurfaceTint: Boolean
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val tint = if (forceSurfaceTint) ColorStateList.valueOf(containerColor) else null
            views.setColorStateList(viewId, "setBackgroundTintList", tint)
        }
    }

    private fun applyStatusPill(
        views: RemoteViews,
        pillId: Int,
        snapshot: WaveWidgetSnapshot,
        palette: WaveWidgetPalette,
        forceSurfaceTint: Boolean
    ) {
        val bgRes = when (snapshot.statusKind) {
            WaveWidgetStatusKind.CONNECTED -> R.drawable.widget_m3_status_pill_on
            WaveWidgetStatusKind.ERROR -> R.drawable.widget_m3_status_pill_error
            else -> R.drawable.widget_m3_status_pill_off
        }
        views.setInt(pillId, "setBackgroundResource", bgRes)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val tint = if (forceSurfaceTint) {
                val color = when (snapshot.statusKind) {
                    WaveWidgetStatusKind.CONNECTED -> palette.primaryContainer
                    WaveWidgetStatusKind.ERROR -> palette.errorContainer
                    else -> palette.surfaceContainer
                }
                ColorStateList.valueOf(color)
            } else {
                null
            }
            views.setColorStateList(pillId, "setBackgroundTintList", tint)
        }
        views.setTextViewText(pillId, "${statusDotFor(snapshot.statusKind)} ${snapshot.statusLabel}")
        views.setTextColor(
            pillId,
            when (snapshot.statusKind) {
                WaveWidgetStatusKind.CONNECTED -> palette.onPrimaryContainer
                WaveWidgetStatusKind.ERROR -> palette.error
                WaveWidgetStatusKind.CONNECTING -> palette.tertiary
                else -> palette.onSurfaceVariant
            }
        )
    }

    private fun bindModeChip(
        views: RemoteViews,
        context: Context,
        chipId: Int,
        selected: Boolean,
        palette: WaveWidgetPalette,
        forceSurfaceTint: Boolean,
        mode: SelectionMode,
        countryCode: String?,
        requestCode: Int
    ) {
        views.setInt(
            chipId,
            "setBackgroundResource",
            if (selected) R.drawable.widget_m3_chip_selected else R.drawable.widget_m3_chip_unselected
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val tint = if (forceSurfaceTint) {
                ColorStateList.valueOf(if (selected) palette.primary else palette.surfaceContainer)
            } else {
                null
            }
            views.setColorStateList(chipId, "setBackgroundTintList", tint)
        }
        views.setTextColor(chipId, if (selected) palette.onPrimary else palette.onSurface)

        val intent = Intent(context, WaveWidgetActionReceiver::class.java).apply {
            action = ACTION_SELECT_MODE
            putExtra(EXTRA_SELECTION_MODE, mode.name)
            if (!countryCode.isNullOrBlank()) {
                putExtra(EXTRA_COUNTRY_CODE, countryCode)
            }
        }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(chipId, pi)
    }

    private fun createActionPendingIntent(
        context: Context,
        action: String,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, WaveWidgetActionReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createOpenAppPendingIntent(context: Context, requestCode: Int): PendingIntent {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun statusDotFor(kind: WaveWidgetStatusKind): String = when (kind) {
        WaveWidgetStatusKind.CONNECTED -> "●"
        WaveWidgetStatusKind.CONNECTING -> "◌"
        WaveWidgetStatusKind.DISCONNECTING -> "◌"
        WaveWidgetStatusKind.ERROR -> "▲"
        WaveWidgetStatusKind.DISCONNECTED -> "○"
    }

    private fun statusTextColor(kind: WaveWidgetStatusKind, palette: WaveWidgetPalette): Int = when (kind) {
        WaveWidgetStatusKind.CONNECTED -> palette.primary
        WaveWidgetStatusKind.CONNECTING -> palette.tertiary
        WaveWidgetStatusKind.ERROR -> palette.error
        WaveWidgetStatusKind.DISCONNECTING,
        WaveWidgetStatusKind.DISCONNECTED -> palette.onSurfaceVariant
    }
}
