package com.example

import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.wavevpn.app.data.preferences.SettingsDataStore
import com.wavevpn.app.data.repository.SubscriptionRepository
import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.ui.navigation.WaveVpnNavHost
import com.wavevpn.app.ui.theme.WaveVpnTheme
import com.wavevpn.app.ui.theme.isThemeModeDark
import com.wavevpn.app.ui.theme.resolveWindowSurfaceColorArgb
import com.wavevpn.app.vpn.TunnelManager
import com.wavevpn.app.widget.WaveWidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var settingsDataStore: SettingsDataStore
    @Inject lateinit var subscriptionRepository: SubscriptionRepository
    @Inject lateinit var tunnelManager: TunnelManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Apply cached theme synchronously BEFORE first frame so the app never flashes
        // white or gradually fades on cold launch.
        val initialThemeMode = settingsDataStore.getCachedThemeMode()
        val initialReducedAnimations = settingsDataStore.getCachedReducedAnimations()
        val initialDark = isThemeModeDark(this, initialThemeMode)
        window.setBackgroundDrawable(
            ColorDrawable(resolveWindowSurfaceColorArgb(this, initialThemeMode))
        )
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !initialDark
            isAppearanceLightNavigationBars = !initialDark
        }

        setContent {
            val initialSettings = remember(initialThemeMode, initialReducedAnimations) {
                AppSettings(
                    themeMode = initialThemeMode,
                    reducedAnimations = initialReducedAnimations
                )
            }
            val settings by settingsDataStore.settingsFlow.collectAsStateWithLifecycle(
                initialValue = initialSettings
            )
            WaveVpnTheme(
                themeMode = settings.themeMode,
                reducedAnimations = settings.reducedAnimations
            ) {
                WaveVpnNavHost(
                    serversUpdatedEvents = subscriptionRepository.serversUpdatedEvents
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        WaveWidgetUpdater.requestUpdateAll(this)
        lifecycleScope.launch {
            runCatching {
                val settings = settingsDataStore.getCurrentSettings()
                if (settings.autoRefreshOnLaunch && tunnelManager.isNetworkAvailable()) {
                    Timber.d("Triggering automatic subscription refresh on app open")
                    val results = subscriptionRepository.refreshOnAppOpenIfNeeded()
                    val anyChanged = results.any { it.getOrNull()?.changed == true }
                    if (anyChanged) {
                        tunnelManager.onSubscriptionsUpdated(changed = true)
                    }
                }
            }.onFailure { e ->
                Timber.w(e, "Auto-refresh on app launch failed")
            }
        }
    }

    override fun onStop() {
        super.onStop()
        WaveWidgetUpdater.requestUpdateAll(this)
    }
}
