package com.tabslify.widget

import android.content.Context
import android.os.SystemClock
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
import java.util.concurrent.TimeUnit

class CommandCodeWidgetRefreshWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        if (!prvt()) return Result.success()
        val app = applicationContext
        val started = SystemClock.elapsedRealtime()
        Log.d(TAG, "Refresh-Worker start")

        try {
            try {
                HandyLampClient.refreshBestEffort(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Lampen-Abgleich fehlgeschlagen: ${e.message}")
            }

            try {
                HandyLampClient.refreshHosesBestEffort(app)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }

            try {
                HandyLampClient.refreshShuttersBestEffort(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Rollladen-Abgleich fehlgeschlagen: ${e.message}")
            }

            val accounts = try {
                CommandCodeUsageRepository.loadAccounts(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "CommandCode-Konten nicht ladbar: ${e.message}")
                errorInsert(
                    "CommandCodeWidget",
                    "CommandCode-Abruf fehlgeschlagen: ${e.message}",
                    Instant.now().toString(),
                    "ERROR"
                )
                emptyList()
            }
            if (accounts.any { it.error != null }) {
                Log.w(TAG, "Konten mit Fehler: ${accounts.filter { it.error != null }.joinToString { it.account }}")
            }

            val oneAndOne = try {
                PcUsageClient.fetchOneAndOne(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "1&1-Abruf fehlgeschlagen: ${e.message}")
                null
            }
            val previous = WidgetSnapshotStore.read(app)
            val snapshot = if (accounts.isEmpty() && oneAndOne == null && previous == null) {
                null
            } else {
                val built = UsageRingSnapshot.from(accounts, oneAndOne, previous)
                WidgetSnapshotStore.save(app, built)
                built
            }
            CommandCodeWidgetRenderer.push(app, CommandCodeWidgetRenderer.renderWithFooter(app, snapshot))
            val cached = snapshot != null
            CommandCodeWidgetRenderer.logRender(snapshot, cached)
            Log.d(TAG, "Refresh-Worker fertig in ${SystemClock.elapsedRealtime() - started} ms")
            return Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorInsert(
                "CommandCodeWidget",
                "Refresh-Worker abgebrochen: ${e.message}",
                Instant.now().toString(),
                "ERROR"
            )
            return Result.retry()
        }
    }

    companion object {
        private const val TAG = "CommandCodeWidget"
        private const val UNIQUE_NAME = "commandcode_widget_refresh"

        fun enqueue(context: Context, delayMs: Long = 0L) {
            val app = context.applicationContext
            val request = OneTimeWorkRequestBuilder<CommandCodeWidgetRefreshWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .build()
            val uniqueName = if (delayMs <= 0L) UNIQUE_NAME else "$UNIQUE_NAME.$delayMs"
            WorkManager.getInstance(app)
                .enqueueUniqueWork(uniqueName, ExistingWorkPolicy.REPLACE, request)
        }

        fun enqueueUnique(context: Context, delayMs: Long = 0L) {
            val app = context.applicationContext
            val request = OneTimeWorkRequestBuilder<CommandCodeWidgetRefreshWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(app)
                .enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}