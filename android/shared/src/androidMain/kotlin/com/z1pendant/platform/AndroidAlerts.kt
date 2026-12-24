package com.z1pendant.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import com.z1pendant.alert.Alert
import com.z1pendant.alert.AlertKind
import com.z1pendant.alert.Alerts
import com.z1pendant.shared.R

/**
 * Job alerts as Android notifications. Tool change, alarm and temperature go to a high-importance
 * channel (heads-up, sound, vibration); the job's end to a default one (sound, no heads-up). Each
 * kind has one notification id, so a newer alert of a kind replaces the older. Tapping one opens
 * the app (its launcher intent: MainActivity is singleTop, so the running one comes to the front).
 *
 * While a job runs, [JobService] keeps the app in the foreground: without it Android freezes a
 * backgrounded app (Android 14+) or lets the CPU sleep with the screen off, the status polling
 * stops, and no alert would ever come.
 */
class AndroidAlerts(ctx: Context) : Alerts {
    private val app = ctx.applicationContext
    private val nm = app.getSystemService(NotificationManager::class.java)

    init { createChannels(app) }

    override fun show(a: Alert) {
        val n = Notification.Builder(app, if (a.kind == AlertKind.JOB_DONE) CH_DONE else CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_z1)
            .setContentTitle(a.title)
            .setContentText(a.text)
            .setStyle(Notification.BigTextStyle().bigText(a.text))
            .setCategory(when (a.kind) {
                AlertKind.TOOL_CHANGE -> Notification.CATEGORY_REMINDER
                AlertKind.JOB_DONE -> Notification.CATEGORY_STATUS
                AlertKind.ALARM, AlertKind.TEMPERATURE -> Notification.CATEGORY_ERROR
            })
            .setAutoCancel(true)
            .setContentIntent(openApp(app))
            .build()
        // Without the notification permission (Android 13+, refused) this shows nothing; no exception.
        nm.notify(idOf(a.kind), n)
    }

    override fun clear(kind: AlertKind) = nm.cancel(idOf(kind))

    override fun ongoing(text: String?) {
        if (text == null) { app.stopService(Intent(app, JobService::class.java)); return }
        if (JobService.running) { nm.notify(ID_RUNNING, runningNotification(app, text)); return }
        try {
            app.startForegroundService(Intent(app, JobService::class.java).putExtra(JobService.EXTRA_TEXT, text))
        } catch (e: IllegalStateException) {
            // Android 12+ refuses to start a foreground service from the background (the job started
            // while the app wasn't showing). Tried again with the next progress update.
            PLog.w("Alerts", "job service not started: ${e.message}")
        }
    }

    companion object {
        const val CH_ALERT = "alerts"
        const val CH_DONE = "job_done"
        const val CH_RUNNING = "job_running"
        const val ID_RUNNING = 100

        private fun idOf(kind: AlertKind) = 101 + kind.ordinal

        fun createChannels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannels(listOf(
                NotificationChannel(CH_ALERT, "Tool change, alarm, temperature", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "During a job: the Z1 waits for a tool, went into Alarm, or is close to a temperature limit"
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 400, 200, 400)
                },
                NotificationChannel(CH_DONE, "Job over", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "The job finished or was stopped"
                    enableVibration(true)
                },
                NotificationChannel(CH_RUNNING, "Job running", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while a job runs, so the pendant keeps watching it with the screen off"
                },
            ))
        }

        /** The app's launcher intent: brings the running MainActivity to the front (no module dependency on :app). */
        fun openApp(ctx: Context): PendingIntent? {
            val i = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return null
            i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(ctx, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        fun runningNotification(ctx: Context, text: String): Notification =
            Notification.Builder(ctx, CH_RUNNING)
                .setSmallIcon(R.drawable.ic_stat_z1)
                .setContentTitle("Job running")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setContentIntent(openApp(ctx))
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
    }
}

/**
 * Keeps the app running while a job does, so the link keeps polling the Z1 and job alerts still come
 * with the app in the background or the screen off. A foreground service (type connectedDevice: the
 * Z1 over Wi-Fi) with the ongoing "Job running" notification, and a partial wake lock so the CPU
 * doesn't sleep between status polls. It owns nothing else: the link stays in the view model.
 * Stopped when the job ends, alerts are turned off, or the app is swiped away (stopWithTask).
 */
class JobService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AndroidAlerts.createChannels(this)
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Job running"
        try {
            startForeground(AndroidAlerts.ID_RUNNING, AndroidAlerts.runningNotification(this, text),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: RuntimeException) {
            // Not allowed now (background start, or the type's conditions on Android 14+): run without it.
            PLog.w("Alerts", "job service can't go to the foreground: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        if (wake == null) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "z1pendant:job")
            .apply { setReferenceCounted(false); acquire(WAKE_MAX_MS) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        wake?.release(); wake = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TEXT = "text"
        /** A safety net only: the lock goes with the job (onDestroy). */
        private const val WAKE_MAX_MS = 24 * 3600_000L
        @Volatile var running = false
            private set
    }
}
