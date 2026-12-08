package ua.playauto

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal class ReminderNotifications(private val context: Context) {
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    fun allowed(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        if (!manager.areNotificationsEnabled()) return false
        return manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    @SuppressLint("MissingPermission") // checked immediately before posting, revocation handled below
    fun post(plan: ReminderPlan, status: ReminderStatus): Boolean {
        if (!allowed()) return false
        return try {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Нагадування про ТО", NotificationManager.IMPORTANCE_DEFAULT))
            if (!allowed()) return false
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val notification = Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("ТО: ${status.label}")
                .setContentText(plan.title)
                .setStyle(Notification.BigTextStyle().bigText(plan.title))
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build()
            manager.notify(tag(plan.id), NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    fun cancel(id: Long) = manager.cancel(tag(id), NOTIFICATION_ID)

    fun cancelMaintenance() {
        for (active in manager.activeNotifications) {
            if (active.id == NOTIFICATION_ID && active.tag?.startsWith("maintenance-reminder-") == true) {
                manager.cancel(active.tag, active.id)
            }
        }
    }

    companion object {
        const val CHANNEL = "maintenance_reminder"
        const val NOTIFICATION_ID = 2 // recording uses untagged ID 1.
        fun tag(id: Long) = "maintenance-reminder-$id"
    }
}

internal object ReminderScheduler {
    const val JOB_ID = 43105
    private const val DAY_MILLIS = 86_400_000L

    /** Persist a single daily job only while there is a calendar reminder. No network, exact
     * alarm, foreground service or idle polling. Android may batch this work in Doze/standby. */
    fun update(context: Context, needed: Boolean) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val existing = scheduler.getPendingJob(JOB_ID)
        if (!needed) {
            if (existing != null) scheduler.cancel(JOB_ID)
        } else if (existing == null) {
            scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, ReminderJobService::class.java))
                .setPeriodic(DAY_MILLIS)
                .setPersisted(true)
                .build())
        }
    }
}

class ReminderJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = scope.launch {
            val retry = try {
                (application as PlayApp).evaluateReminders()
                false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                true
            }
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        running = null
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
