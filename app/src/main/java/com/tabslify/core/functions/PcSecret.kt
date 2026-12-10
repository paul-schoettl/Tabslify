package com.tabslify.core.functions

import android.content.Context
import com.tabslify.quiethoursnotificationhelper.laptopName
import com.tabslify.quiethoursnotificationhelper.resolveSyncSecret

fun resolvePcSecret(context: Context): String {
    val secrets = context.getSharedPreferences("pc_secrets", Context.MODE_PRIVATE)
    val registered = context.getSharedPreferences("registered_pcs", Context.MODE_PRIVATE)
    val names = linkedSetOf<String>()
    if (laptopName.isNotBlank()) names.add(laptopName)
    names.addAll(registered.all.keys)
    names.addAll(secrets.all.keys)
    for (name in names) {
        resolveSyncSecret(context, name)?.let { if (it.isNotBlank()) return it }
    }
    return ""
}
