package com.example.timedmusicplayer.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.example.timedmusicplayer.MainActivity
import com.example.timedmusicplayer.model.ScheduleSlot
import com.example.timedmusicplayer.service.MusicService
import com.example.timedmusicplayer.service.ScheduleReceiver
import com.example.timedmusicplayer.service.ScheduleWatchdogReceiver
import java.util.Calendar

/**
 * Owns all alarm registrations for weekly playback windows plus a lightweight
 * watchdog that repairs alarms dropped by aggressive vendor power management.
 */
object ScheduleAlarmManager {
    private const val TAG = "ScheduleAlarmManager"
    private const val WATCHDOG_CODE = 9001
    private const val WATCHDOG_INTERVAL_MS = 30 * 60 * 1000L

    fun codeFor(slotId: Long, starting: Boolean): Int =
        slotId.toInt() * 2 + if (starting) 0 else 1

    /** Rebuilds every START/STOP alarm and the periodic watchdog from persisted settings. */
    fun rescheduleAll(context: Context) {
        val store = PrefsStore(context)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val now = System.currentTimeMillis()

        store.registeredAlarmCodes.forEach { code ->
            val slotId = Math.floorDiv(code, 2).toLong()
            am.cancel(slotIntent(context, slotId, code % 2 == 0))
        }
        val active = mutableSetOf<Int>()
        if (store.scheduleEnabled) {
            store.readSlots()
                .filter { it.enabled && it.isValid() }
                .forEach { slot ->
                    for (starting in listOf(true, false)) {
                        val trigger = nextOccurrence(slot, starting, now) ?: continue
                        val code = codeFor(slot.id, starting)
                        armExact(context, am, trigger, slotIntent(context, slot.id, starting))
                        active.add(code)
                    }
                }
        }
        store.registeredAlarmCodes = active
        armWatchdog(context, am, now)
        Log.d(TAG, "Alarms refreshed: ${active.size} window alarms + watchdog")
    }

    /** Called when a window alarm has fired; moves that same alarm to its next day. */
    fun rescheduleFired(context: Context, slotId: Long, starting: Boolean) {
        val store = PrefsStore(context)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val code = codeFor(slotId, starting)
        val slot = store.readSlots().firstOrNull { it.id == slotId }
        val next = if (store.scheduleEnabled && slot != null && slot.enabled && slot.isValid()) {
            nextOccurrence(slot, starting, System.currentTimeMillis() + 1000L)
        } else null

        if (next == null) {
            am.cancel(slotIntent(context, slotId, starting))
            store.registeredAlarmCodes = store.registeredAlarmCodes - code
            return
        }
        armExact(context, am, next, slotIntent(context, slotId, starting))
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to deliver schedule action $action", e)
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

    private fun slotIntent(context: Context, slotId: Long, starting: Boolean): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            codeFor(slotId, starting),
            Intent(context, ScheduleReceiver::class.java).apply {
                action = if (starting) ScheduleReceiver.ACTION_START else ScheduleReceiver.ACTION_STOP
                putExtra(ScheduleReceiver.EXTRA_SLOT, slotId)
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
                Log.w(TAG, "setAlarmClock denied, falling back", e)
            }
        }
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } catch (e: SecurityException) {
            Log.w(TAG, "Exact alarm denied, using inexact", e)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }
}
