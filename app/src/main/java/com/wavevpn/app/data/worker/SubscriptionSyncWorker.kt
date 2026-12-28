package com.wavevpn.app.data.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.wavevpn.app.data.repository.SubscriptionRepository
import com.wavevpn.app.vpn.TunnelManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import timber.log.Timber
import java.util.concurrent.TimeUnit

@HiltWorker
class SubscriptionSyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val subscriptionRepository: SubscriptionRepository,
    private val tunnelManager: TunnelManager
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            Timber.d("Running scheduled WaveVPN subscription sync")
            val results = subscriptionRepository.refreshAllSubscriptions()
            val anyChanged = results.any { it.getOrNull()?.changed == true }
            if (anyChanged) {
                tunnelManager.onSubscriptionsUpdated(changed = true)
            }
            Result.success()
        } catch (e: Exception) {
            Timber.w(e, "Scheduled subscription sync failed")
            Result.retry()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "wavevpn_subscription_auto_sync"

        fun schedule(context: Context, intervalHours: Int) {
            val safeHours = intervalHours.coerceIn(1, 72).toLong()
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<SubscriptionSyncWorker>(
                safeHours,
                TimeUnit.HOURS
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }
    }
}
