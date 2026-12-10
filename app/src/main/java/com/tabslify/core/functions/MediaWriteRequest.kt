package com.tabslify.core.functions

import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

object MediaWriteRequest {

    private const val MAX_URIS = 1000

    fun mediaUris(uris: List<Uri>): List<Uri> =
        uris.filter { it.scheme == "content" && it.authority == MediaStore.AUTHORITY }
            .distinct()
            .take(MAX_URIS)

    fun needsRequest(context: Context, uris: List<Uri>): Boolean {
        val probe = uris.firstOrNull() ?: return false
        val stream = runCatching {
            context.contentResolver.openOutputStream(probe, "rw")
        }.getOrNull() ?: return true
        try {
            stream.close()
        } catch (_: Exception) {
        }
        return false
    }

    fun pendingIntent(context: Context, uris: List<Uri>): PendingIntent? {
        if (uris.isEmpty()) return null
        return runCatching {
            MediaStore.createWriteRequest(context.contentResolver, uris)
        }.getOrNull()
    }
}
