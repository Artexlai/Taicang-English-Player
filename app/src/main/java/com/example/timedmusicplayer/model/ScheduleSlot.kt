package com.example.timedmusicplayer.model

import java.util.Calendar

/**
 * One scheduled playback window within a single day (no overnight crossing).
 * days uses java.util.Calendar weekday constants: SUNDAY=1, MONDAY=2 ... SATURDAY=7.
 */
data class ScheduleSlot(
    val id: Long = System.currentTimeMillis(),
    val days: Set<Int> = emptySet(),
    val startHour: Int = 8,
    val startMinute: Int = 0,
    val endHour: Int = 8,
    val endMinute: Int = 30,
    val enabled: Boolean = true
) {
    val startMinutes: Int get() = startHour * 60 + startMinute
    val endMinutes: Int get() = endHour * 60 + endMinute

    fun isValid(): Boolean = days.isNotEmpty() && endMinutes > startMinutes

    companion object {
        val WEEKDAYS_ORDERED: List<Int> = listOf(
            Calendar.MONDAY,
            Calendar.TUESDAY,
            Calendar.WEDNESDAY,
            Calendar.THURSDAY,
            Calendar.FRIDAY,
            Calendar.SATURDAY,
            Calendar.SUNDAY
        )
    }
}
