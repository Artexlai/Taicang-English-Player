package com.example.timedmusicplayer.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.timedmusicplayer.util.ScheduleAlarmManager

/**
 * Periodic low-power safety net: repairs alarms that vendor battery optimizers
 * may have dropped, and resumes or pauses playback according to the active window.
 */
class ScheduleWatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        Log.d(TAG, "Schedule watchdog tick")
        ScheduleAlarmManager.rescheduleAll(context)
        ScheduleAlarmManager.syncPlayback(context, allowPause = true)
    }

    companion object {
        private const val TAG = "ScheduleWatchdog"
    }
}
