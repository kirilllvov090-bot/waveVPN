package com.wavevpn.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.example.BuildConfig
import com.wavevpn.app.data.preferences.SettingsDataStore
import com.wavevpn.app.data.worker.SubscriptionSyncWorker
import com.wavevpn.app.vpn.TunnelManager
import com.wavevpn.app.widget.WaveWidgetUpdater
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class WaveVpnApplication : Application(), Configuration.Provider {

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var settingsDataStore: SettingsDataStore
    @Inject lateinit var tunnelManagerLazy: Lazy<TunnelManager>

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        if (isIsolatedAwgProcess()) {
            return
        }
        // Eagerly boot TunnelManager collectors so home screen widgets & Quick Settings tile stay in sync
        tunnelManagerLazy.get()
        WaveWidgetUpdater.requestUpdateAll(this)
        appScope.launch {
            runCatching {
                val hours = settingsDataStore.getCurrentSettings().autoRefreshHours
                SubscriptionSyncWorker.schedule(this@WaveVpnApplication, hours)
            }
        }
    }

    private fun isIsolatedAwgProcess(): Boolean {
        val processName = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            runCatching {
                java.io.File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n')
            }.getOrDefault("")
        }
        return processName.endsWith(":awg")
    }
}
