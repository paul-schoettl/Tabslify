package com.tabslify.core.functions

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import com.tabslify.core.logging.Log

fun launchSafely(context: Context, intent: Intent, tag: String): Boolean {
    if (context !is Activity && intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK == 0) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val resolved = try {
        intent.resolveActivity(context.packageManager)
    } catch (_: Exception) {
        null
    }
    if (resolved == null) {
        Log.w(tag, "Kein Ziel für Intent ${describeIntent(intent)}")
        return false
    }
    return try {
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        Log.w(tag, "Kein Ziel für Intent ${describeIntent(intent)}: ${e.message}")
        false
    } catch (e: SecurityException) {
        Log.w(tag, "Intent nicht erlaubt (${describeIntent(intent)}): ${e.message}")
        false
    }
}

private fun describeIntent(intent: Intent): String =
    intent.action ?: intent.dataString ?: intent.component?.flattenToShortString() ?: "unbekannt"
