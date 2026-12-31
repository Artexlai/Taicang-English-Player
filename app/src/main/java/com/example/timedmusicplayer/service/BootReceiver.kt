package com.example.timedmusicplayer.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.timedmusicplayer.util.ScheduleAlarmManager

/** Rebuilds alarms after reboot, app replacement, clock/timezone change or user unlock. */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED) return
        ScheduleAlarmManager.rescheduleAll(context)
        if (action != Intent.ACTION_TIME_CHANGED && action != Intent.ACTION_TIMEZONE_CHANGED) {
            ScheduleAlarmManager.syncPlayback(context)
        }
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
