package com.tabslify.tabs.exploretab

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

class ExploreWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val appCtx = applicationContext
        ExploreConfig.init(appCtx)

        if (!ExploreLocationTracker.trackingActive) {
            return Result.success()
        }

        val repo = ExploreRepository(appCtx)

        try {
            runExploreMaintenance(appCtx, repo)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportExploreMaintenanceError("watchdogMaintenance", e)
        }

        val latest = try {
            repo.latestPointTimestamp()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (latest == null) {
            logExploreStallEvent(repo, EXPLORE_STALE_AFTER_MS)
            ExploreLocationTracker.selfHealStall(appCtx)
            return Result.success()
        }
        val staleMs = System.currentTimeMillis() - latest
        if (staleMs < EXPLORE_STALE_AFTER_MS) {
            return Result.success()
        }

        logExploreStallEvent(repo, staleMs)
        if (!ExploreLocationTracker.selfHealStall(appCtx)) {
            notifyTrackingStalled(appCtx, staleMs)
        }
        return Result.success()
    }

    companion object {
        private const val TAG = "explore_periodic"

        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<ExploreWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(true)
                        .build()
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(TAG, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(TAG)
        }
    }
}