package com.aram.nexora

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** إقلاع الهاتف أو تحديث التطبيق: خدمة المراقبة تعود وحدها. */
class MonitorBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_USER_UNLOCKED) return
        if (PairingStore.load(context).isNullOrBlank()) return
        runCatching { MonitorService.start(context.applicationContext) }
    }
}
