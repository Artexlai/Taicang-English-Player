package com.example.timedmusicplayer.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.example.timedmusicplayer.MainActivity
import com.example.timedmusicplayer.model.ScheduleSlot
import com.example.timedmusicplayer.service.MusicService
import com.example.timedmusicplayer.service.ScheduleJobService
import com.example.timedmusicplayer.service.ScheduleReceiver
import com.example.timedmusicplayer.service.ScheduleWatchdogReceiver
import java.util.Calendar

/**
 * Owns all alarm registrations for weekly playback windows plus a lightweight
 * watchdog that repairs alarms dropped by aggressive vendor power management.
 *
 * Every window boundary is armed twice (primary setAlarmClock + a backup
 * setExactAndAllowWhileIdle a few seconds later), and a persisted periodic
 * JobScheduler sweep runs as a third, independent safety net.
 */
object ScheduleAlarmManager {
    private const val TAG = "ScheduleAlarmManager"
    private const val WATCHDOG_CODE = 9001
    private const val BACKUP_OFFSET = 100000
    private const val BACKUP_DELAY_MS = 5 * 1000L
    private const val WATCHDOG_INTERVAL_MS = 30 * 60 * 1000L
    private const val JOB_ID = 1901

    fun codeFor(slotId: Long, starting: Boolean): Int =
        slotId.toInt() * 2 + if (starting) 0 else 1

    /** Rebuilds every START/STOP alarm pair, the periodic job sweep and the watchdog. */
    fun rescheduleAll(context: Context, keepWatchdog: Boolean = true) {
        val store = PrefsStore(context)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val now = System.currentTimeMillis()

        store.registeredAlarmCodes.forEach { code ->
            val slotId = Math.floorDiv(code, 2).toLong()
            val starting = code % 2 == 0
            am.cancel(slotIntent(context, slotId, starting, backup = false))
            am.cancel(slotIntent(context, slotId, starting, backup = true))
        }
        val active = mutableSetOf<Int>()
        if (store.scheduleEnabled) {
            store.readSlots()
                .filter { it.enabled && it.isValid() }
                .forEach { slot ->
                    for (starting in listOf(true, false)) {
                        val trigger = nextOccurrence(slot, starting, now) ?: continue
                        val code = codeFor(slot.id, starting)
                        armExact(context, am, trigger, slotIntent(context, slot.id, starting, false))
                        armBackup(am, trigger + BACKUP_DELAY_MS, slotIntent(context, slot.id, starting, true))
                        active.add(code)
                    }
                }
        }
        store.registeredAlarmCodes = active
        if (keepWatchdog) armWatchdog(context, am, now)
        ensurePeriodicJob(context)
        if (keepWatchdog) {
            val next = nextStartAt(context, now)
            DiagLog.add(
                context, "闹钟",
                if (next == null) "已重排闹钟：暂无启用的定时时段"
                else "已重排闹钟：${active.size / 2} 个时段，下次开始 ${formatNextStart(context, next)}（主+备双闹钟）"
            )
        }
        Log.d(TAG, "Alarms refreshed: ${active.size} window alarms + watchdog")
    }

    /** Called when a window alarm has fired; moves that alarm pair to its next day. */
    fun rescheduleFired(context: Context, slotId: Long, starting: Boolean) {
        val store = PrefsStore(context)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val code = codeFor(slotId, starting)
        val slot = store.readSlots().firstOrNull { it.id == slotId }
        val next = if (store.scheduleEnabled && slot != null && slot.enabled && slot.isValid()) {
            nextOccurrence(slot, starting, System.currentTimeMillis() + 1000L)
        } else null

        if (next == null) {
            am.cancel(slotIntent(context, slotId, starting, false))
            am.cancel(slotIntent(context, slotId, starting, true))
            store.registeredAlarmCodes = store.registeredAlarmCodes - code
            return
        }
        armExact(context, am, next, slotIntent(context, slotId, starting, false))
        armBackup(am, next + BACKUP_DELAY_MS, slotIntent(context, slotId, starting, true))
        store.registeredAlarmCodes = store.registeredAlarmCodes + code
    }

    /** First occurrence strictly later than [afterMillis] whose weekday is enabled. */
    fun nextOccurrence(slot: ScheduleSlot, starting: Boolean, afterMillis: Long): Long? {
        val target = if (starting) slot.startMinutes else slot.endMinutes
        val hour = target / 60
        val minute = target % 60
        for (dayOffset in 0..7) {
            val c = Calendar.getInstance().apply {
                timeInMillis = afterMillis
                add(Calendar.DAY_OF_YEAR, dayOffset)
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (c.timeInMillis > afterMillis && slot.days.contains(c.get(Calendar.DAY_OF_WEEK))) {
                return c.timeInMillis
            }
        }
        return null
    }

    /** True when the current wall-clock moment lies inside an enabled window. */
    fun inActiveWindow(context: Context, atMillis: Long = System.currentTimeMillis()): Boolean {
        val store = PrefsStore(context)
        if (!store.scheduleEnabled) return false
        val c = Calendar.getInstance().apply { timeInMillis = atMillis }
        val minuteOfDay = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        val weekday = c.get(Calendar.DAY_OF_WEEK)
        return store.readSlots().any { slot ->
            slot.enabled && slot.isValid() &&
                slot.days.contains(weekday) &&
                slot.startMinutes <= minuteOfDay && minuteOfDay < slot.endMinutes
        }
    }

    /**
     * Latest end time (epoch millis) among enabled windows active at [atMillis],
     * or null when no enabled window is active at that moment.
     */
    fun activeWindowEndAt(context: Context, atMillis: Long = System.currentTimeMillis()): Long? {
        val store = PrefsStore(context)
        if (!store.scheduleEnabled) return null
        val c = Calendar.getInstance().apply { timeInMillis = atMillis }
        val minuteOfDay = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        val weekday = c.get(Calendar.DAY_OF_WEEK)
        var latest: Long? = null
        store.readSlots().forEach { slot ->
            if (slot.enabled && slot.isValid() && slot.days.contains(weekday) &&
                slot.startMinutes <= minuteOfDay && minuteOfDay < slot.endMinutes
            ) {
                val end = Calendar.getInstance().apply {
                    timeInMillis = atMillis
                    set(Calendar.HOUR_OF_DAY, slot.endMinutes / 60)
                    set(Calendar.MINUTE, slot.endMinutes % 60)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                if (latest == null || end > latest!!) latest = end
            }
        }
        return latest
    }

    /** Epoch millis of the next window start among enabled slots, or null. */
    fun nextStartAt(context: Context, atMillis: Long = System.currentTimeMillis()): Long? {
        val store = PrefsStore(context)
        if (!store.scheduleEnabled) return null
        return store.readSlots()
            .filter { it.enabled && it.isValid() }
            .mapNotNull { nextOccurrence(it, true, atMillis) }
            .minOrNull()
    }

    /** Human label such as "明天 07:00" / "周三 19:00". */
    fun formatNextStart(context: Context, atMillis: Long): String {
        val t = Calendar.getInstance().apply { timeInMillis = atMillis }
        val today = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val targetDay = Calendar.getInstance().apply {
            timeInMillis = atMillis
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val days = ((targetDay.timeInMillis - today.timeInMillis) / 86400000L).toInt()
        val day = when (days) {
            0 -> "今天"
            1 -> "明天"
            else -> arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")[t.get(Calendar.DAY_OF_WEEK) - 1]
        }
        return "%s %02d:%02d".format(day, t.get(Calendar.HOUR_OF_DAY), t.get(Calendar.MINUTE))
    }

    /**
     * Compensates for missed alarms: if we are inside an enabled window and the
     * player is not active, start it; otherwise pause only if the service is alive.
     * A window in which the user manually paused or stopped is left untouched.
     */
    fun syncPlayback(context: Context, allowPause: Boolean = true) {
        val shouldPlay = inActiveWindow(context)
        if (!shouldPlay && (!allowPause || !MusicService.isRunning)) return
        if (shouldPlay && PrefsStore(context).manualPauseUntilMs > System.currentTimeMillis()) {
            Log.d(TAG, "Skip auto-start: user paused playback in this window")
            return
        }
        val action = if (shouldPlay) MusicService.ACTION_WINDOW_START else MusicService.ACTION_WINDOW_PAUSE
        val intent = Intent(context, MusicService::class.java).apply { this.action = action }
        try {
            if (MusicService.isRunning) {
                context.startService(intent)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            DiagLog.add(context, "调度", "同步播放失败（$action）：${e.javaClass.simpleName}")
            Log.w(TAG, "Failed to deliver schedule action $action", e)
            if (!MusicService.isRunning) {
                try {
                    context.startForegroundService(intent)
                } catch (_: Exception) {
                }
            }
        }
    }

    /** Starts or refreshes the persistent guard service when guard mode should be on. */
    fun syncGuard(context: Context) {
        val intent = Intent(context, MusicService::class.java).apply {
            action = MusicService.ACTION_GUARD_SYNC
        }
        try {
            if (MusicService.isRunning) {
                context.startService(intent)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            DiagLog.add(context, "守护", "启动守护服务被系统拒绝：${e.javaClass.simpleName}")
            Log.w(TAG, "Guard start rejected", e)
        }
    }

    /** Registers the persisted 15-minute JobScheduler sweep once. */
    fun ensurePeriodicJob(context: Context) {
        try {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (js.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, ScheduleJobService::class.java))
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build()
            js.schedule(info)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to schedule periodic job", e)
        }
    }

    private fun armWatchdog(context: Context, am: AlarmManager, now: Long) {
        val pi = PendingIntent.getBroadcast(
            context,
            WATCHDOG_CODE,
            Intent(context, ScheduleWatchdogReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + WATCHDOG_INTERVAL_MS, pi)
        } catch (e: Exception) {
            Log.w(TAG, "Watchdog alarm failed", e)
        }
    }

    private fun slotIntent(
        context: Context,
        slotId: Long,
        starting: Boolean,
        backup: Boolean
    ): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            codeFor(slotId, starting) + if (backup) BACKUP_OFFSET else 0,
            Intent(context, ScheduleReceiver::class.java).apply {
                action = if (starting) ScheduleReceiver.ACTION_START else ScheduleReceiver.ACTION_STOP
                putExtra(ScheduleReceiver.EXTRA_SLOT, slotId)
                putExtra(ScheduleReceiver.EXTRA_BACKUP, backup)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun armExact(context: Context, am: AlarmManager, triggerAt: Long, pi: PendingIntent) {
        val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            am.canScheduleExactAlarms()
        if (exactAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val showApp = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            try {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, showApp), pi)
                return
            } catch (e: SecurityException) {
                DiagLog.add(context, "闹钟", "精确闹钟被系统拒绝，退回 setExactAndAllowWhileIdle")
                Log.w(TAG, "setAlarmClock denied, falling back", e)
            }
        }
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } catch (e: SecurityException) {
            DiagLog.add(context, "闹钟", "缺少精确闹钟权限「闹钟和提醒」，已退化为非精确闹钟（可能延迟）")
            Log.w(TAG, "Exact alarm denied, using inexact", e)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    private fun armBackup(am: AlarmManager, triggerAt: Long, pi: PendingIntent) {
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } catch (_: Exception) {
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } catch (_: Exception) {
            }
        }
    }
}
