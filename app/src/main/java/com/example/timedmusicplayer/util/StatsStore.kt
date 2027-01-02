package com.example.timedmusicplayer.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class StatsRange { DAY, WEEK, MONTH }

data class FolderPlayStat(val key: String, val name: String, val plays: Int)

data class TrackPlayStat(
    val key: String,
    val folderKey: String,
    val name: String,
    val plays: Int,
    val durationMs: Long
)

data class StatsBar(val label: String, val durationMs: Long, val isCurrent: Boolean = false)

data class DayMark(val day: String, val durationMs: Long, val plays: Int)

data class StatsSummary(
    val totalMs: Long,
    val totalPlays: Int,
    val activeDays: Int,
    val folders: List<FolderPlayStat>,
    val tracks: List<TrackPlayStat>,
    val bars: List<StatsBar>,
    val dayMarks: List<DayMark>
)

/** Persisted head-of-track state so a file completed across schedule windows is counted once. */
data class ListenState(val trackKey: String = "", val startedFromHead: Boolean = false)

/**
 * Persistent listening statistics.
 *
 * One SharedPreferences entry per day (stats_day_YYYY-MM-DD) so history is kept
 * from the month the app was first installed without ever rewriting a growing blob.
 * Legacy stats_days_json records are migrated on first access.
 */
class StatsStore(context: Context) {

    private val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val shortFormat = SimpleDateFormat("MM/dd", Locale.US)

    private data class DayRecord(
        val day: String,
        var durationMs: Long = 0L,
        val folderCounts: MutableMap<String, Int> = mutableMapOf(),
        val folderNames: MutableMap<String, String> = mutableMapOf(),
        val trackCounts: MutableMap<String, Int> = mutableMapOf(),
        val trackNames: MutableMap<String, String> = mutableMapOf(),
        val trackFolders: MutableMap<String, String> = mutableMapOf(),
        val trackMs: MutableMap<String, Long> = mutableMapOf()
    )

    init {
        migrateLegacy()
    }

    /**
     * Flushes elapsed playback time and, when [countComplete] is true, adds one
     * complete-play count for [trackKey]. A play is only counted when the whole
     * file has been listened to, even if that spans several schedule windows.
     */
    fun record(
        deltaMs: Long,
        folderKey: String,
        folderName: String,
        trackKey: String = "",
        trackName: String = "",
        countComplete: Boolean = false
    ) {
        if (deltaMs <= 0L && !countComplete) return
        val key = folderKey.ifEmpty { DEFAULT_FOLDER_KEY }
        val name = folderName.ifEmpty { DEFAULT_FOLDER_NAME }
        val today = today()
        val rec = readDay(today) ?: DayRecord(today)
        if (deltaMs > 0L) rec.durationMs += deltaMs
        rec.folderNames[key] = name
        if (trackKey.isNotEmpty()) {
            if (deltaMs > 0L) rec.trackMs[trackKey] = (rec.trackMs[trackKey] ?: 0L) + deltaMs
            rec.trackNames[trackKey] = trackName.ifEmpty { trackKey.substringAfterLast('|') }
            rec.trackFolders[trackKey] = key
        }
        if (countComplete) {
            rec.folderCounts[key] = (rec.folderCounts[key] ?: 0) + 1
            if (trackKey.isNotEmpty()) {
                rec.trackCounts[trackKey] = (rec.trackCounts[trackKey] ?: 0) + 1
            }
        }
        writeDay(rec)
        ensureFirstMonth(today)
    }

    fun summary(range: StatsRange, anchorDay: String = today()): StatsSummary {
        val cal = calendarOf(anchorDay)
        val (from, to) = when (range) {
            StatsRange.DAY -> anchorDay to anchorDay
            StatsRange.WEEK -> {
                val start = cal.clone() as Calendar
                start.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
                dayFormat.format(start.time) to anchorDay
            }
            StatsRange.MONTH -> {
                val start = cal.clone() as Calendar
                start.set(Calendar.DAY_OF_MONTH, 1)
                val end = cal.clone() as Calendar
                end.set(Calendar.DAY_OF_MONTH, end.getActualMaximum(Calendar.DAY_OF_MONTH))
                dayFormat.format(start.time) to dayFormat.format(end.time)
            }
        }
        val all = readAllDays()
        val inRange = all.filter { it.day in from..to }

        val folderTotals = mutableMapOf<String, Int>()
        val folderLabels = mutableMapOf<String, String>()
        val trackTotals = mutableMapOf<String, Int>()
        val trackTime = mutableMapOf<String, Long>()
        val trackLabels = mutableMapOf<String, String>()
        val trackFolder = mutableMapOf<String, String>()
        inRange.forEach { rec ->
            rec.folderCounts.forEach { (k, v) ->
                folderTotals[k] = (folderTotals[k] ?: 0) + v
                folderLabels[k] = rec.folderNames[k] ?: DEFAULT_FOLDER_NAME
            }
            rec.trackCounts.forEach { (k, v) ->
                trackTotals[k] = (trackTotals[k] ?: 0) + v
                trackLabels[k] = rec.trackNames[k] ?: k.substringAfterLast('|')
                trackFolder[k] = rec.trackFolders[k] ?: DEFAULT_FOLDER_KEY
            }
            rec.trackMs.forEach { (k, v) ->
                trackTime[k] = (trackTime[k] ?: 0L) + v
                if (!trackLabels.containsKey(k)) {
                    trackLabels[k] = rec.trackNames[k] ?: k.substringAfterLast('|')
                    trackFolder[k] = rec.trackFolders[k] ?: DEFAULT_FOLDER_KEY
                }
            }
        }
        val folders = folderTotals.entries
            .map { FolderPlayStat(it.key, folderLabels[it.key] ?: DEFAULT_FOLDER_NAME, it.value) }
            .sortedWith(compareByDescending<FolderPlayStat> { it.plays }.thenBy { it.name })
        val tracks = (trackTotals.keys + trackTime.keys).distinct().map { k ->
            TrackPlayStat(
                key = k,
                folderKey = trackFolder[k] ?: DEFAULT_FOLDER_KEY,
                name = trackLabels[k] ?: k.substringAfterLast('|'),
                plays = trackTotals[k] ?: 0,
                durationMs = trackTime[k] ?: 0L
            )
        }.sortedWith(compareByDescending<TrackPlayStat> { it.plays }
            .thenByDescending { it.durationMs }.thenBy { it.name })

        val monthMarks = monthMarks(anchorDay)
        val bars = if (range == StatsRange.MONTH) {
            monthMarks.map { StatsBar(it.day.substring(5), it.durationMs, it.day == anchorDay) }
        } else {
            val today = today()
            (6 downTo 0).map { back ->
                val c = cal.clone() as Calendar
                c.add(Calendar.DAY_OF_YEAR, -back)
                val day = dayFormat.format(c.time)
                val ms = all.firstOrNull { it.day == day }?.durationMs ?: 0L
                StatsBar(shortFormat.format(c.time), ms, day == today)
            }
        }

        return StatsSummary(
            totalMs = inRange.sumOf { it.durationMs },
            totalPlays = folderTotals.values.sum(),
            activeDays = inRange.count { it.durationMs > 0L },
            folders = folders,
            tracks = tracks,
            bars = bars,
            dayMarks = monthMarks
        )
    }

    /** Every day of the month containing [anchorDay], including days with no playback. */
    fun monthMarks(anchorDay: String = today()): List<DayMark> {
        val cal = calendarOf(anchorDay)
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH)
        val daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        val byDay = readAllDays().associateBy { it.day }
        return (1..daysInMonth).map { d ->
            val day = String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, d)
            val rec = byDay[day]
            DayMark(day, rec?.durationMs ?: 0L, rec?.folderCounts?.values?.sum() ?: 0)
        }
    }

    /** Earliest month with data (or the install month), as YYYY-MM. */
    fun firstMonth(): String {
        val saved = sp.getString(KEY_FIRST_MONTH, "").orEmpty()
        val oldest = readAllDays().minOfOrNull { it.day }?.let { it.substring(0, 7) }.orEmpty()
        return listOf(saved, oldest).filter { it.isNotEmpty() }.minOrNull() ?: today().substring(0, 7)
    }

    fun listenState(): ListenState {
        val raw = sp.getString(KEY_LISTEN_STATE, null) ?: return ListenState()
        return try {
            val o = JSONObject(raw)
            ListenState(o.optString("k", ""), o.optBoolean("f", false))
        } catch (_: Exception) {
            ListenState()
        }
    }

    fun saveListenState(state: ListenState) {
        sp.edit().putString(
            KEY_LISTEN_STATE,
            JSONObject().put("k", state.trackKey).put("f", state.startedFromHead).toString()
        ).apply()
    }

    fun clear() {
        val editor = sp.edit()
        sp.all.keys.filter { it.startsWith(PREFIX_DAY) }.forEach { editor.remove(it) }
        editor.remove(KEY_DAYS)
        editor.remove(KEY_FIRST_MONTH)
        editor.remove(KEY_LISTEN_STATE)
        editor.apply()
    }

    fun today(): String = dayFormat.format(Date())

    private fun calendarOf(day: String): Calendar = Calendar.getInstance().apply {
        val parts = day.split("-")
        if (parts.size == 3) {
            set(parts[0].toInt(), parts[1].toInt() - 1, parts[2].toInt(), 0, 0, 0)
        }
        set(Calendar.MILLISECOND, 0)
    }

    private fun ensureFirstMonth(day: String) {
        if (!sp.contains(KEY_FIRST_MONTH)) {
            sp.edit().putString(KEY_FIRST_MONTH, day.substring(0, 7)).apply()
        }
    }

    private fun readDay(day: String): DayRecord? {
        val raw = sp.getString(PREFIX_DAY + day, null) ?: return null
        return parseDay(day, raw)
    }

    private fun readAllDays(): List<DayRecord> =
        sp.all.filterKeys { it.startsWith(PREFIX_DAY) }
            .mapNotNull { (k, v) -> (v as? String)?.let { parseDay(k.removePrefix(PREFIX_DAY), it) } }
            .sortedBy { it.day }

    private fun parseDay(day: String, raw: String): DayRecord? = try {
        val o = JSONObject(raw)
        val rec = DayRecord(day, o.optLong("ms", 0L))
        o.optJSONObject("f")?.let { m -> for (k in m.keys()) rec.folderCounts[k] = m.optInt(k) }
        o.optJSONObject("n")?.let { m -> for (k in m.keys()) rec.folderNames[k] = m.optString(k) }
        o.optJSONObject("t")?.let { m -> for (k in m.keys()) rec.trackCounts[k] = m.optInt(k) }
        o.optJSONObject("tn")?.let { m -> for (k in m.keys()) rec.trackNames[k] = m.optString(k) }
        o.optJSONObject("tf")?.let { m -> for (k in m.keys()) rec.trackFolders[k] = m.optString(k) }
        o.optJSONObject("tm")?.let { m -> for (k in m.keys()) rec.trackMs[k] = m.optLong(k) }
        rec
    } catch (_: Exception) {
        null
    }

    private fun writeDay(rec: DayRecord) {
        val o = JSONObject().put("d", rec.day).put("ms", rec.durationMs)
        o.put("f", JSONObject().apply { rec.folderCounts.forEach { (k, v) -> put(k, v) } })
        o.put("n", JSONObject().apply { rec.folderNames.forEach { (k, v) -> put(k, v) } })
        if (rec.trackCounts.isNotEmpty() || rec.trackMs.isNotEmpty()) {
            o.put("t", JSONObject().apply { rec.trackCounts.forEach { (k, v) -> put(k, v) } })
            o.put("tn", JSONObject().apply { rec.trackNames.forEach { (k, v) -> put(k, v) } })
            o.put("tf", JSONObject().apply { rec.trackFolders.forEach { (k, v) -> put(k, v) } })
            o.put("tm", JSONObject().apply { rec.trackMs.forEach { (k, v) -> put(k, v) } })
        }
        sp.edit().putString(PREFIX_DAY + rec.day, o.toString()).apply()
    }

    /** One-time migration from the old single-blob format, preserving all history. */
    private fun migrateLegacy() {
        if (sp.getBoolean(KEY_MIGRATED_V3, false)) return
        val raw = sp.getString(KEY_DAYS, null)
        try {
            if (!raw.isNullOrEmpty()) {
                val arr = JSONObject(raw).optJSONArray("days") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val day = o.optString("d", "")
                    if (day.isEmpty()) continue
                    val rec = DayRecord(day, o.optLong("ms", 0L))
                    o.optJSONObject("f")?.let { m -> for (k in m.keys()) rec.folderCounts[k] = m.optInt(k) }
                    o.optJSONObject("n")?.let { m -> for (k in m.keys()) rec.folderNames[k] = m.optString(k) }
                    writeDay(rec)
                    ensureFirstMonth(day)
                }
            }
        } finally {
            sp.edit().putBoolean(KEY_MIGRATED_V3, true).remove(KEY_DAYS).apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "play_stats_prefs"
        private const val KEY_DAYS = "stats_days_json"
        private const val PREFIX_DAY = "stats_day_"
        private const val KEY_FIRST_MONTH = "stats_first_month"
        private const val KEY_LISTEN_STATE = "stats_listen_state"
        private const val KEY_MIGRATED_V3 = "stats_migrated_v3"
        const val DEFAULT_FOLDER_KEY = "unknown"
        const val DEFAULT_FOLDER_NAME = "英语音频目录"
        fun monthOf(day: String): String = day.substring(0, 7)
    }
}
