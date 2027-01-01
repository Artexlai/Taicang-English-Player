package com.example.timedmusicplayer

import android.app.Application
import com.example.timedmusicplayer.util.DiagLog
import com.example.timedmusicplayer.util.InstallPing
import com.example.timedmusicplayer.util.LocaleHelper
import com.example.timedmusicplayer.util.PrefsStore
import com.example.timedmusicplayer.util.ScheduleAlarmManager

/** Application entry point: restores language and repairs scheduled alarms. */
class TimedMusicPlayerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val store = PrefsStore(this)
        LocaleHelper.apply(store.languageMode)
        DiagLog.add(this, "启动", "App 进程创建")
        ScheduleAlarmManager.rescheduleAll(this)
        ScheduleAlarmManager.ensurePeriodicJob(this)
        // Anonymous install/usage ping (no prompt, background thread, fails silently).
        InstallPing.reportAsync(this)
    }
}
