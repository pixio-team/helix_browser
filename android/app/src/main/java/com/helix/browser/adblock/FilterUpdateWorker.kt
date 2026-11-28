package com.helix.browser.adblock

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Keeps the community filter lists fresh in the background. */
class FilterUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val result = FilterRepository.update(applicationContext)
        // Retry (with WorkManager's backoff) only when nothing could be fetched.
        if (result.updated == 0 && result.failed > 0 && runAttemptCount < 3) Result.retry() else Result.success()
    }

    companion object {
        private const val PERIODIC = "helix-filter-update"
        private const val ONE_SHOT = "helix-filter-update-now"
        // EasyList declares "Expires: 4 days"; refresh a little sooner.
        private const val INTERVAL_DAYS = 3L

        private val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /** Call once per process start; cheap when already scheduled. */
        fun schedule(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.enqueueUniquePeriodicWork(
                PERIODIC,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<FilterUpdateWorker>(INTERVAL_DAYS, TimeUnit.DAYS)
                    .setConstraints(constraints)
                    .setInitialDelay(INTERVAL_DAYS, TimeUnit.DAYS)
                    .build()
            )
            // First launch (or a list set that changed): fetch right away
            // instead of waiting for the first periodic run.
            if (FilterRepository.lastUpdate(context) == 0L) updateNow(context)
        }

        fun updateNow(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                ONE_SHOT,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<FilterUpdateWorker>().setConstraints(constraints).build()
            )
        }
    }
}
