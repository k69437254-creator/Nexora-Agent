package com.aram.nexora

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * خدمة أمامية خفيفة: تبقي اتصال المراقبة حياً بالخلفية وتطلق
 * إشعاراً لكل رسالة واردة حقيقية لإيرين. لا أذن بوت هنا أبداً.
 * الإغلاق القسري من إعدادات الهاتف يقتلها حتى يفتح التطبيق.
 */
class MonitorService : Service(), MonitorConnection.Listener {
    private val seenKey = "notified_ids"
    private var seeded = false

    override fun onCreate() {
        super.onCreate()
        createChannels()
        startForegroundCompat()
        MonitorConnection.addListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = PairingStore.load(this)
        if (code.isNullOrBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }
        MonitorConnection.start(applicationContext, code)
        return START_STICKY
    }

    override fun onDestroy() {
        MonitorConnection.removeListener(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onEvents(
        events: List<MonitorEvent>,
        fresh: List<MonitorEvent>,
        fromSnapshot: Boolean,
    ) {
        val prefs = getSharedPreferences("eren_monitor", Context.MODE_PRIVATE)
        val seen = prefs.getStringSet(seenKey, emptySet())!!.toMutableSet()
        if (!seeded) {
            // أول snapshot تاريخي: يُزرع صامتاً حتى لا تنهال إشعارات قديمة.
            seen.addAll(events.filter { it.kind == "incoming" }.map { it.id })
            seeded = true
            saveSeen(prefs, seen)
            return
        }
        if (fromSnapshot) {
            // snapshot لاحق قد يحمل وارداً فات البث الحي: يُشعَر مرة واحدة.
            fresh.filter { NotificationGate.shouldNotify(it, seen) }
                .forEach { notifyIncoming(it); seen.add(it.id) }
            saveSeen(prefs, seen)
            return
        }
        fresh.filter { NotificationGate.shouldNotify(it, seen) }
            .forEach { notifyIncoming(it); seen.add(it.id) }
        saveSeen(prefs, seen)
    }

    override fun onState(connected: Boolean, status: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(FOREGROUND_ID, foregroundNotification(connected))
    }

    private fun saveSeen(
        prefs: android.content.SharedPreferences,
        seen: MutableSet<String>,
    ) {
        val trimmed = seen.toList().takeLast(300).toSet()
        prefs.edit().putStringSet(seenKey, trimmed).apply()
    }

    private fun notifyIncoming(event: MonitorEvent) {
        val open = PendingIntent.getActivity(
            this, event.id.hashCode(),
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_MESSAGES)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(event.who.ifBlank { "رسالة لإيرين" })
            .setContentText(event.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(event.text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching {
            NotificationManagerCompat.from(this)
                .notify(event.id.hashCode(), notification)
        }
    }

    private fun foregroundNotification(connected: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("EREN AGENT")
            .setContentText(
                if (connected) "غرفة المراقبة متصلة — البث حي"
                else "غرفة المراقبة تعيد الاتصال…"
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    private fun startForegroundCompat() {
        val notification = foregroundNotification(MonitorConnection.connected)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                FOREGROUND_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(FOREGROUND_ID, notification)
        }
    }

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_MESSAGES, "رسائل إيرين",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { description = "إشعار عند كل رسالة واردة لإيرين" }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SERVICE, "اتصال المراقبة",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "يبقي بث المراقبة حياً بالخلفية" }
        )
    }

    companion object {
        private const val CHANNEL_MESSAGES = "eren_messages"
        private const val CHANNEL_SERVICE = "eren_monitor_service"
        private const val FOREGROUND_ID = 2901

        fun start(context: Context) {
            val intent = Intent(context, MonitorService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }
}
