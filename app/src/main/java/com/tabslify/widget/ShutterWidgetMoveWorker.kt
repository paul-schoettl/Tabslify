package com.tabslify.widget

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.tabslify.core.functions.errorInsert
import com.tabslify.core.logging.Log
import kotlinx.coroutines.CancellationException
import java.time.Instant

class ShutterWidgetMoveWorker(
    ctx: Context,
    params: WorkerParameters
) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext
        val move = when (inputData.getString(KEY_DIRECTION)) {
            MOVE_DOWN -> HandyLampClient.ShutterMove.DOWN
            else -> HandyLampClient.ShutterMove.UP
        }
        return try {
            val result = HandyLampClient.moveShuttersBestEffort(app, move, SOURCE)
            HandyLampClient.clearShutterMove(app)
            CommandCodeWidgetRenderer.pushCurrent(app)
            if (result == HandyLampClient.MoveResult.DONE) {
                CommandCodeWidgetRefreshWorker.enqueue(app, 20_000L, force = true)
                CommandCodeWidgetRefreshWorker.enqueue(app, 65_000L, force = true)
            }
            Log.i(TAG, "Rollladen-Worker: $move -> $result")
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HandyLampClient.clearShutterMove(app)
            CommandCodeWidgetRenderer.pushCurrent(app)
            errorInsert(
                "ShutterWidgetMove",
                "Rollladen-Befehl fehlgeschlagen: ${e.message}",
                Instant.now().toString(),
                "ERROR"
            )
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "ShutterWidgetMove"
        private const val SOURCE = "widget_rollladen"
        private const val UNIQUE_NAME = "shutter_widget_move"
        private const val KEY_DIRECTION = "direction"
        private const val MOVE_DOWN = "down"

        fun enqueue(context: Context, move: HandyLampClient.ShutterMove) {
            val app = context.applicationContext
            val data = Data.Builder()
                .putString(KEY_DIRECTION, if (move == HandyLampClient.ShutterMove.DOWN) MOVE_DOWN else "up")
                .build()
            val request = OneTimeWorkRequestBuilder<ShutterWidgetMoveWorker>()
                .setInputData(data)
                .build()
            WorkManager.getInstance(app)
                .enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
