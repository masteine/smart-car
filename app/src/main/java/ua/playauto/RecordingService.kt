package ua.playauto

import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.os.SystemClock

class CarWakeReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (BuildConfig.DEMO || intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
        (context.applicationContext as PlayApp).wake(device.address)
    }
}

class RecordingService : Service() {
    private val app get() = application as PlayApp
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val lock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PlayAuto:session")
            .apply { setReferenceCounted(false) }
    }
    private var renewedAt = 0L
    private var shown: Phase? = null
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == "stop") {
            if (shown == null) stopSelf() else app.start(action)
            return START_NOT_STICKY
        }
        if (action == null || action !in setOf("manual", "test", "auto") || BuildConfig.DEMO) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            notifications.createNotificationChannel(NotificationChannel("session", "Запис поїздки",
                NotificationManager.IMPORTANCE_LOW))
            startForeground(1, notification("Підготовка сеансу"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            shown = Phase.IDLE
            keepAwake()
            app.attach(this, action)
        } catch (_: SecurityException) {
            app.rejected("permission")
            stopSelf()
        } catch (_: IllegalStateException) {
            app.rejected("rejected")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // Bounded leases only during the visible foreground session, so elapsed-time deadlines
    // and reads keep running with the screen off. A stalled timer cannot hold this indefinitely.
    fun keepAwake() {
        val now = SystemClock.elapsedRealtime()
        if (!lock.isHeld || now - renewedAt >= 60_000) {
            lock.acquire(120_000)
            renewedAt = now
        }
    }

    @SuppressLint("MissingPermission") // Optional updates; foreground notification is always supplied above.
    fun display(phase: Phase) {
        if (shown == phase || !notifications.areNotificationsEnabled()) return
        shown = phase
        val text = when (phase) {
            Phase.WAITING -> "Очікуємо Android Auto"
            Phase.CONNECTING -> "Підключаємо ELM327"
            Phase.TESTING -> "Перевіряємо адаптер"
            Phase.RECORDING -> "Записуємо поїздку"
            Phase.GRACE -> "Очікуємо відновлення зв’язку"
            Phase.IDLE -> return
        }
        notifications.notify(1, notification(text))
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, RecordingService::class.java)
            .setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "session")
            .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle("PlayAuto").setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Зупинити", stop).build()).build()
    }

    override fun onDestroy() {
        if (lock.isHeld) lock.release()
        app.detached(this)
        super.onDestroy()
    }
}
