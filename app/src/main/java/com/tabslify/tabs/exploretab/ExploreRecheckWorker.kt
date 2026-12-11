package com.tabslify.tabs.exploretab

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.tabslify.core.logging.LogThrottle
import com.tabslify.core.ui.FeatureToggle
import com.tabslify.core.ui.isFeatureEnabled
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

class ExploreRecheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val appCtx = applicationContext
        if (!isFeatureEnabled(appCtx, FeatureToggle.EXPLORE)) return Result.success()
        ExploreLocationTracker.recheck(appCtx)
        return Result.success()
    }

    companion object {
        private const val TAG = "explore_night_pause"
        private const val MIN_DELAY_MS = 60_000L

        fun scheduleNightPause(context: Context) {
            val appCtx = context.applicationContext
            val now = LocalDateTime.now()
            var next = now.withHour(0).withMinute(0).withSecond(0).withNano(0)
            if (!now.isBefore(next)) {
                next = next.plusDays(1)
            }
            val delay = kotlin.math.max(
                next.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() - System.currentTimeMillis(),
                MIN_DELAY_MS
            )
            val req = OneTimeWorkRequestBuilder<ExploreRecheckWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(appCtx)
                    .enqueueUniqueWork(TAG, ExistingWorkPolicy.KEEP, req)
            }.onFailure { e ->
                LogThrottle.warn(TAG, "night-pause-schedule", "Night-Pause nicht planbar: ${e.message}")
            }
        }

        fun cancelNightPause(context: Context) {
            runCatching {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(TAG)
            }
        }
    }
}
