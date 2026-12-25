package jp.nuits.echomuse.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import jp.nuits.echomuse.R
import jp.nuits.echomuse.ui.MainActivity

/**
 * Background-resident helpers: keeping wake-word listening alive with the
 * screen off, surviving task removal, and recovering after a reboot.
 *
 * Android limits that shape this code:
 * - A microphone foreground service cannot always be started from the
 *   background (Android 12+ restrictions, tightened further for
 *   BOOT_COMPLETED on Android 15). When a direct start is refused we post a
 *   notification instead; tapping it opens the app, which starts the service
 *   from the foreground.
 * - After a force-stop nothing runs until the user opens the app again.
 *   No code can change that.
 */
internal object BackgroundMath {
    /** Hold a partial wake lock only while standby wake-word listening needs the CPU. */
    fun shouldHoldWakeLock(
        keepAwakeEnabled: Boolean,
        isPaired: Boolean,
        wakeWordEnabled: Boolean,
        inCall: Boolean,
    ): Boolean = keepAwakeEnabled && isPaired && wakeWordEnabled && !inCall

    enum class ResidentStatus { LISTENING, STANDBY, IN_CALL }

    fun residentStatus(inCall: Boolean, wakeListeningActive: Boolean): ResidentStatus = when {
        inCall -> ResidentStatus.IN_CALL
        wakeListeningActive -> ResidentStatus.LISTENING
        else -> ResidentStatus.STANDBY
    }

    /** Delay before the restart alarm fires after the task is swiped away. */
    const val TASK_REMOVED_RESTART_DELAY_MS = 3_000L

    /**
     * Foreground-service type for the resident service at startup.
     *
     * The manifest also declares mediaProjection (needed for screen
     * capture), but Android 14 refuses to start a mediaProjection-typed
     * foreground service before the user grants capture consent, throwing
     * SecurityException from startForeground(). Calling the two-argument
     * startForeground() defaults to every type in the manifest, so the
     * resident service must ask for the microphone type explicitly and
     * only add mediaProjection after consent (see
     * EchoMuseService.promoteForMediaProjection).
     */
    const val RESIDENT_FOREGROUND_SERVICE_TYPE =
        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
}

internal object BackgroundStatus {
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun notificationsEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false
        return nm.areNotificationsEnabled()
    }

    /** Direct exemption dialog; falls back to the battery-optimization list. */
    fun batteryOptimizationRequestIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:${context.packageName}"))

    fun batteryOptimizationListIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    fun notificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
}

/**
 * Tries to (re)start the resident service from the background. Returns false
 * when Android refuses the foreground-service start, in which case a
 * tap-to-resume notification is posted instead.
 */
internal object ServiceRestarter {
    private const val TAG = "EchoMuse"
    const val RESUME_CHANNEL_ID = "echomuse_resume"
    const val RESUME_NOTIFICATION_ID = 1002
    const val ACTION_RESTART_SERVICE = "jp.nuits.echomuse.ACTION_RESTART_SERVICE"
    private const val RESTART_REQUEST_CODE = 2001

    fun tryStartOrNotify(context: Context, reason: String): Boolean {
        return try {
            EchoMuseService.start(context)
            Log.i(TAG, "Resident service start requested ($reason)")
            true
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException (API 31+) and friends.
            Log.w(TAG, "Background service start refused ($reason): ${e.message}")
            postResumeNotification(context)
            false
        }
    }

    /** Backup restart after task removal, in case the process is killed too. */
    fun scheduleRestart(context: Context) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = PendingIntent.getBroadcast(
            context,
            RESTART_REQUEST_CODE,
            Intent(context, RestartReceiver::class.java).setAction(ACTION_RESTART_SERVICE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        try {
            alarm.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + BackgroundMath.TASK_REMOVED_RESTART_DELAY_MS,
                pending,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not schedule restart alarm: ${e.message}")
        }
    }

    fun postResumeNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val channel = NotificationChannel(
            RESUME_CHANNEL_ID,
            context.getString(R.string.notif_resume_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notif_resume_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
        val openApp = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, RESUME_CHANNEL_ID)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.notif_resume_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(RESUME_NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }

    fun cancelResumeNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        nm.cancel(RESUME_NOTIFICATION_ID)
    }
}

/** Receives the restart alarm scheduled when the task is swiped away. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == ServiceRestarter.ACTION_RESTART_SERVICE) {
            ServiceRestarter.tryStartOrNotify(context, "task_removed_alarm")
        }
    }
}
