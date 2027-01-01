package com.example.timedmusicplayer.service

import android.app.job.JobParameters
import android.app.job.JobService
import com.example.timedmusicplayer.util.DiagLog
import com.example.timedmusicplayer.util.ScheduleAlarmManager

/**
 * Persisted 15-minute sweep: repairs dropped alarms, resumes or pauses playback
 * according to the active window, and makes sure the guard service is alive.
 * The exact alarms stay the primary trigger; this is only a safety net.
 */
class ScheduleJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        try {
            DiagLog.add(this, "巡检", "JobScheduler 定时巡检")
            ScheduleAlarmManager.rescheduleAll(this, keepWatchdog = false)
            ScheduleAlarmManager.syncPlayback(this, allowPause = true)
            ScheduleAlarmManager.syncGuard(this)
        } catch (_: Exception) {
        }
        jobFinished(params, false)
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
