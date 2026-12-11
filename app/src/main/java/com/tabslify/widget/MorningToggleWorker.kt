package com.tabslify.widget

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.tabslify.core.functions.errorInsert
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.prvt
import kotlinx.coroutines.CancellationException
import java.time.Instant

class MorningToggleWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        if (!prvt()) return Result.success()
        val app = applicationContext
        return try {
            val plan = MorningPlanStore.refresh(app) ?: MorningPlanStore.cached(app)
            if (plan == null || plan.date != MorningPlanStore.targetDate().toString()) {
                Log.w(TAG, "Kein passender Plan fuer den Zieltag, Abbruch")
                return Result.success()
            }
            val next = !plan.skip
            if (!MorningPlanStore.setSkip(app, plan.date, next)) {
                MorningPlanStore.clearOptimistic(app)
                CommandCodeWidgetRenderer.pushCurrent(app)
                return Result.retry()
            }
            MorningPlanStore.refresh(app)
            CommandCodeWidgetRenderer.pushCurrent(app)
            Log.i(TAG, "skip=${next} fuer ${plan.date}")
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MorningPlanStore.clearOptimistic(app)
            CommandCodeWidgetRenderer.pushCurrent(app)
            errorInsert(
                "MorningWidget",
                "Morgenroutine-Schalter fehlgeschlagen: ${e.message}",
                Instant.now().toString(),
                "ERROR"
            )
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "MorningWidget"
        private const val UNIQUE_NAME = "morning_widget_toggle"

        fun enqueue(context: Context) {
            val app = context.applicationContext
            val request = OneTimeWorkRequestBuilder<MorningToggleWorker>().build()
            WorkManager.getInstance(app)
                .enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
