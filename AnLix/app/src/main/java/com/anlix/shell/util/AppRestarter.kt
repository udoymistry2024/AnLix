package com.anlix.shell.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import com.anlix.shell.ui.MainActivity

/**
 * Relaunches AnLix after the current process exits. Android binds shared-storage
 * visibility to the process, so a fresh process is the only reliable way to pick
 * up all-files access on some OEM builds.
 */
object AppRestarter {

    fun restart(context: Context) {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        val flags = PendingIntent.FLAG_CANCEL_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pendingIntent = PendingIntent.getActivity(context, 0x5A17, launchIntent, flags)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (alarmManager != null) {
            alarmManager.set(AlarmManager.RTC, System.currentTimeMillis() + 500L, pendingIntent)
        } else {
            // No alarm service: relaunch directly while still foreground.
            runCatching { context.startActivity(launchIntent) }
        }
        // Flush pending SharedPreferences apply() writes before the kill,
        // or the grant/flag that prompted the restart can be lost.
        runCatching {
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
                .edit().commit()
        }
        Process.killProcess(Process.myPid())
    }
}
