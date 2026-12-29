package com.tabslify.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class WakeEvidenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        PhoneActivityWatcher.sync(context.applicationContext)
    }
}
