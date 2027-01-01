package com.example.timedmusicplayer.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.timedmusicplayer.util.DiagLog
import com.example.timedmusicplayer.util.ScheduleAlarmManager

/** Rebuilds alarms after reboot, app replacement, clock/timezone change or user unlock. */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED) return
        DiagLog.add(context, "系统", "收到 ${action.substringAfterLast('.')}，重建闹钟")
        ScheduleAlarmManager.rescheduleAll(context)
        ScheduleAlarmManager.ensurePeriodicJob(context)
        if (action != Intent.ACTION_TIME_CHANGED && action != Intent.ACTION_TIMEZONE_CHANGED) {
            ScheduleAlarmManager.syncPlayback(context)
        }
        ScheduleAlarmManager.syncGuard(context)
        Log.d(TAG, "Schedule restored after $action")
    }

    companion object {
        private const val TAG = "BootReceiver"
        private val HANDLED = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            "android.intent.action.TIME_SET",
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_LOCALE_CHANGED,
            Intent.ACTION_USER_UNLOCKED
        )
    }
}
