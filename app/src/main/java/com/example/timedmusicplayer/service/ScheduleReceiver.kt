package com.example.timedmusicplayer.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.example.timedmusicplayer.util.DiagLog
import com.example.timedmusicplayer.util.ScheduleAlarmManager

/** Handles the exact START/STOP alarms for a configured playback window. */
class ScheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != ACTION_START && action != ACTION_STOP) return
        val slotId = intent.getLongExtra(EXTRA_SLOT, -1L)
        val starting = action == ACTION_START
        val backup = intent.getBooleanExtra(EXTRA_BACKUP, false)
        Log.d(TAG, "Window alarm fired: ${if (starting) "START" else "STOP"} slot=$slotId backup=$backup")
        DiagLog.add(
            context, "闹钟",
            "${if (starting) "开始" else "暂停"}广播到达（${if (backup) "备用" else "主"}闹钟）"
        )

        ScheduleAlarmManager.rescheduleFired(context, slotId, starting)

        val serviceIntent = Intent(context, MusicService::class.java).apply {
            this.action = if (starting) MusicService.ACTION_WINDOW_START
            else MusicService.ACTION_WINDOW_PAUSE
        }
        dispatch(context, serviceIntent)
    }

    companion object {
        private const val TAG = "ScheduleReceiver"
        const val ACTION_START = "com.example.timedmusicplayer.action.SLOT_START"
        const val ACTION_STOP = "com.example.timedmusicplayer.action.SLOT_STOP"
        const val EXTRA_SLOT = "extra_slot_id"
        const val EXTRA_BACKUP = "extra_backup_alarm"

        fun dispatch(context: Context, serviceIntent: Intent) {
            try {
                if (MusicService.isRunning) {
                    // Already alive (guard or playback): startService is allowed from the
                    // background and sidesteps the Android 12+ FGS launch restriction.
                    try {
                        context.startService(serviceIntent)
                        return
                    } catch (_: Exception) {
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            } catch (e: Exception) {
                DiagLog.add(context, "闹钟", "系统拒绝启动服务：${e.javaClass.simpleName}")
                Log.w(TAG, "Foreground start rejected, retrying with startService", e)
                try {
                    context.startService(serviceIntent)
                } catch (e2: Exception) {
                    DiagLog.add(context, "闹钟", "启动服务失败：${e2.javaClass.simpleName}")
                    Log.e(TAG, "Unable to start playback service", e2)
                }
            }
        }
    }
}
