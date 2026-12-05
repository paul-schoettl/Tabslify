package com.tabslify.tabs.ridetracking.data

import android.content.Context
import com.tabslify.core.logging.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

object RideRecovery {

    private const val STALE_AFTER_MS = 5 * 60_000L
    private val recovered = AtomicBoolean(false)

    fun recover(context: Context) {
        val appContext = context.applicationContext
        if (!recovered.compareAndSet(false, true)) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                RideRepository(appContext).markStaleRecordings(
                    System.currentTimeMillis() - STALE_AFTER_MS
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e("RideRecovery", "Veraltete Fahrt konnte nicht wiederhergestellt werden: ${e.message}", e)
            }
        }
    }
}
