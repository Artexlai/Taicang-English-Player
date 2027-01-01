package com.example.timedmusicplayer.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.timedmusicplayer.util.DiagLog
import com.example.timedmusicplayer.util.ScheduleAlarmManager

/**
 * Periodic low-power safety net: repairs alarms that vendor battery optimizers
 * may have dropped, resumes or pauses playback according to the active window,
 * and makes sure the guard service is still alive.
 */
class ScheduleWatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        Log.d(TAG, "Schedule watchdog tick")
        DiagLog.add(context, "巡检", "看门狗巡检")
        ScheduleAlarmManager.rescheduleAll(context)
        ScheduleAlarmManager.syncPlayback(context, allowPause = true)
        ScheduleAlarmManager.syncGuard(context)
    }

    companion object {
        private const val TAG = "ScheduleWatchdog"
    }
}
