package com.wavevpn.app.vpn

import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.example.R
import timber.log.Timber

enum class TileAddResult {
    ADDED,
    ALREADY_ADDED,
    DISMISSED,
    MANUAL_REQUIRED,
    ERROR
}

/**
 * Helper utilities for Quick Settings tile registration, Honor hardware-button silent toggle,
 * App Shortcuts, and Battery Optimization status/settings.
 */
object QuickControlsHelper {

    fun supportsDirectTileAdd(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    fun isHonorDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        return manufacturer.equals("HONOR", ignoreCase = true) ||
            brand.equals("HONOR", ignoreCase = true)
    }

    fun requestAddQuickSettingsTile(
        context: Context,
        onResult: (TileAddResult) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            onResult(TileAddResult.MANUAL_REQUIRED)
            return
        }

        val statusBarManager = context.getSystemService(StatusBarManager::class.java)
        if (statusBarManager == null) {
            onResult(TileAddResult.MANUAL_REQUIRED)
            return
        }

        runCatching {
            statusBarManager.requestAddTileService(
                ComponentName(context, WaveVpnTileService::class.java),
                context.getString(R.string.qs_tile_label),
                Icon.createWithResource(context, R.drawable.ic_wave_notification),
                ContextCompat.getMainExecutor(context)
            ) { resultCode ->
                val mapped = when (resultCode) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> TileAddResult.ADDED
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> TileAddResult.ALREADY_ADDED
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> TileAddResult.DISMISSED
                    else -> TileAddResult.ERROR
                }
                onResult(mapped)
            }
        }.onFailure { err ->
            Timber.e(err, "requestAddTileService failed")
            onResult(TileAddResult.MANUAL_REQUIRED)
        }
    }

    fun isHonorButtonAliasEnabled(context: Context): Boolean {
        return runCatching {
            val component = ComponentName(context.applicationContext, VpnToggleActivity.LAUNCHER_ALIAS_CLASS)
            context.packageManager.getComponentEnabledSetting(component) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }.getOrDefault(false)
    }

    fun setHonorButtonAliasEnabled(context: Context, enabled: Boolean): Boolean {
        return runCatching {
            val appCtx = context.applicationContext
            val component = ComponentName(appCtx, VpnToggleActivity.LAUNCHER_ALIAS_CLASS)
            val newState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            appCtx.packageManager.setComponentEnabledSetting(
                component,
                newState,
                PackageManager.DONT_KILL_APP
            )
            ensureDynamicToggleShortcut(appCtx)
            true
        }.onFailure { err ->
            Timber.e(err, "Failed to update Honor toggle alias state")
        }.getOrDefault(false)
    }

    fun ensureDynamicToggleShortcut(context: Context) {
        runCatching {
            val shortcut = buildToggleShortcut(context)
            ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
        }.onFailure { err ->
            Timber.w(err, "Failed to push dynamic toggle shortcut")
        }
    }

    fun requestPinToggleShortcut(context: Context): Boolean {
        ensureDynamicToggleShortcut(context)
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            return false
        }
        return runCatching {
            ShortcutManagerCompat.requestPinShortcut(context, buildToggleShortcut(context), null)
        }.onFailure { err ->
            Timber.w(err, "Failed to request pinned toggle shortcut")
        }.getOrDefault(false)
    }

    private fun buildToggleShortcut(context: Context): ShortcutInfoCompat {
        val intent = Intent(context.applicationContext, VpnToggleActivity::class.java).apply {
            action = VpnToggleActivity.ACTION_TOGGLE_VPN
        }
        return ShortcutInfoCompat.Builder(context.applicationContext, VpnToggleActivity.SHORTCUT_ID_TOGGLE)
            .setShortLabel(context.getString(R.string.shortcut_toggle_short))
            .setLongLabel(context.getString(R.string.shortcut_toggle_long))
            .setIcon(IconCompat.createWithResource(context.applicationContext, R.mipmap.ic_launcher))
            .setIntent(intent)
            .build()
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(true)
    }

    @SuppressLint("BatteryLife")
    fun openBatteryOptimizationSettings(context: Context): Boolean {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val candidates = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        )
        for (candidate in candidates) {
            candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = runCatching {
                context.startActivity(candidate)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        return false
    }
}
