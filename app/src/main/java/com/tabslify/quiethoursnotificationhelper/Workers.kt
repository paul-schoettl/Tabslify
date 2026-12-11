package com.tabslify.quiethoursnotificationhelper

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.tabslify.core.functions.errorInsert
import com.tabslify.core.objects.CloudBackup
import kotlinx.coroutines.CancellationException
import java.time.Instant

class DailyDigestWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val appCtx = applicationContext
        try {
            runDailyMusicSummary(appCtx)
            CloudBackup.backupNow(appCtx)
            postSchoolDaySummary(appCtx)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorInsert(
                "DailyDigestWorker",
                e.stackTraceToString().take(8000),
                Instant.now().toString(),
                "ERROR"
            )
        } finally {
            DailyDigestScheduler.scheduleNext(appCtx)
        }
        return Result.success()
    }
}
