package com.tabslify.widget

import android.content.Context
import android.os.SystemClock
import androidx.core.content.edit
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.tabslify.core.functions.errorInsert
import com.tabslify.core.functions.isNetworkFailure
import com.tabslify.core.logging.Log
import com.tabslify.core.logging.LogThrottle
import com.tabslify.core.objects.prvt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

class CommandCodeWidgetRefreshWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        if (!prvt()) return Result.success()
        val app = applicationContext
        val forced = inputData.getBoolean(KEY_FORCE, false)
        if (!forced && !RefreshGate.allow(app)) {
            Log.d(TAG, "Refresh uebersprungen (Mindestabstand)")
            return Result.success()
        }
        val outcome = withTimeoutOrNull(HARD_TIMEOUT) { refresh(app, forced) }
        if (outcome == null) {
            Log.w(
                TAG,
                "Refresh abgebrochen: Zeitbudget von ${HARD_TIMEOUT.inWholeSeconds} s überschritten"
            )
            RefreshGate.mark(app)
            return Result.success()
        }
        return outcome
    }

    private suspend fun refresh(app: Context, forced: Boolean): Result {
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

            try {
                PhoneActivityWatcher.sync(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Unlock-Abgleich fehlgeschlagen: ${e.message}")
            }

            val morningPlan = try {
                MorningPlanStore.refresh(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Morgenplan-Abruf fehlgeschlagen: ${e.message}")
                null
            }

            val accounts = try {
                CommandCodeUsageRepository.loadAccounts(app, force = forced)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isNetworkFailure(e)) {
                    LogThrottle.warn(
                        TAG,
                        "accounts-network",
                        "CommandCode-Konten nicht ladbar: ${e.message}"
                    )
                } else {
                    Log.w(TAG, "CommandCode-Konten nicht ladbar: ${e.message}")
                    errorInsert(
                        "CommandCodeWidget",
                        "CommandCode-Abruf fehlgeschlagen: ${e.message}",
                        Instant.now().toString(),
                        "ERROR"
                    )
                }
                emptyList()
            }
            if (accounts.any { it.error != null }) {
                LogThrottle.warn(
                    TAG,
                    "accounts-error",
                    "Konten mit Fehler: ${accounts.filter { it.error != null }.joinToString { it.account }}",
                    10 * 60_000L
                )
            }

            val oneAndOne = try {
                PcUsageClient.fetchOneAndOne(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogThrottle.warn(TAG, "oneandone-fetch", "1&1-Abruf fehlgeschlagen: ${e.message}")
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
            CommandCodeWidgetRenderer.pushIfChanged(
                app,
                CommandCodeWidgetRenderer.renderWithFooter(app, snapshot),
                snapshot
            )
            MorningPlanStore.scheduleNextBoundary(app, morningPlan ?: MorningPlanStore.cached(app))
            MorningPlanStore.scheduleWakeEvidence(app, morningPlan ?: MorningPlanStore.cached(app))
            val cached = snapshot != null
            CommandCodeWidgetRenderer.logRender(snapshot, cached)
            RefreshGate.mark(app)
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
        private const val KEY_FORCE = "force"
        private val HARD_TIMEOUT = 75.seconds

        fun enqueue(context: Context, delayMs: Long = 0L, force: Boolean = false) {
            val app = context.applicationContext
            if (!force && delayMs <= 0L && !RefreshGate.allow(app)) {
                Log.d(TAG, "Refresh verworfen (Mindestabstand), kein neuer Job")
                return
            }
            val request = OneTimeWorkRequestBuilder<CommandCodeWidgetRefreshWorker>()
                .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(KEY_FORCE to force))
                .build()
            val uniqueName = if (delayMs <= 0L) UNIQUE_NAME else "$UNIQUE_NAME.$delayMs"
            val policy = if (delayMs <= 0L) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
            WorkManager.getInstance(app)
                .enqueueUniqueWork(uniqueName, policy, request)
        }

        fun enqueueUnique(context: Context, delayMs: Long = 0L) = enqueue(context, delayMs)
    }
}

internal object RefreshGate {

    private const val PREFS = "commandcode_usage"
    private const val KEY_LAST = "last_refresh_at"
    internal const val MIN_INTERVAL_MS = 10 * 60_000L

    fun allow(context: Context): Boolean {
        val last = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST, 0L)
        return System.currentTimeMillis() - last >= MIN_INTERVAL_MS
    }

    fun mark(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit { putLong(KEY_LAST, System.currentTimeMillis()) }
    }
}
