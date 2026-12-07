package com.miguelrochefort.eardrum

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Build
import android.preference.PreferenceManager
import androidx.core.app.NotificationCompat

/**
 * Resumes a previously enabled session after a reboot or an app update.
 *
 * This receiver deliberately does NOT start [AudioRecorderService]: on Android 14+
 * a `microphone` foreground service may not be launched from a `BOOT_COMPLETED`
 * receiver (`ForegroundServiceStartNotAllowedException`), and Android 15 extends
 * that ban to more service types.
 *
 * Instead it leaves a `resume_pending` marker plus a notification. The service is
 * started from a user-visible place (next app launch) or by the alarm fallback,
 * which is allowed.
 */
class BootReceiver : android.content.BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean(Constants.PREF_ENABLE_RECORDING, true)) return

        prefs.edit().putBoolean(Constants.PREF_RESUME_PENDING, true).apply()
        notifyResume(context)
    }

    private fun notifyResume(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "com.miguelrochefort.channel.resume"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "Eardrum reboot", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, channelId)
            .setContentTitle(context.getString(R.string.resume_title))
            .setContentText(context.getString(R.string.resume_text))
            .setSmallIcon(R.drawable.ic_stat)
            .setColor(Color.RED)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try {
            manager.notify(NOTIFICATION_ID_RESUME, notification)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS not granted on Android 13+; the marker is enough.
        }
    }

    companion object {
        private const val NOTIFICATION_ID_RESUME = 3
    }
}
