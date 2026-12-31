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

data class StatsBar(val label: String, val durationMs: Long, val isCurrent: Boolean = false)

data class StatsSummary(
    val totalMs: Long,
    val totalPlays: Int,
    val activeDays: Int,
    val folders: List<FolderPlayStat>,
    val bars: List<StatsBar>
)

/**
 * Persistent listening statistics: daily playback duration and per-folder play counts.
 * Stored independently of the legacy settings keys so overwriting an older build
 * never loses folders, schedules or resume position.
 */
class StatsStore(context: Context) {

    private val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val shortFormat = SimpleDateFormat("MM/dd", Locale.US)

    private data class DayRecord(
        val day: String,
        var durationMs: Long = 0L,
        val folderCounts: MutableMap<String, Int> = mutableMapOf(),
        val folderNames: MutableMap<String, String> = mutableMapOf()
    )

    fun record(deltaMs: Long, folderKey: String, folderName: String, countPlay: Boolean) {
        if (deltaMs <= 0L && !countPlay) return
        val key = folderKey.ifEmpty { DEFAULT_FOLDER_KEY }
        val name = folderName.ifEmpty { DEFAULT_FOLDER_NAME }
        val today = dayFormat.format(Date())
        val records = readRecords().toMutableMap()
        val rec = records[today] ?: DayRecord(today)
        if (deltaMs > 0L) rec.durationMs += deltaMs
        rec.folderNames[key] = name
        if (countPlay) rec.folderCounts[key] = (rec.folderCounts[key] ?: 0) + 1
        records[today] = rec

        val trimmed = records.values.sortedBy { it.day }.takeLast(MAX_DAYS)
        val arr = JSONArray()
        trimmed.forEach { r ->
            val counts = JSONObject()
            r.folderCounts.forEach { (k, v) -> counts.put(k, v) }
            val names = JSONObject()
            r.folderNames.forEach { (k, v) -> names.put(k, v) }
            arr.put(
                JSONObject()
                    .put("d", r.day)
                    .put("ms", r.durationMs)
                    .put("f", counts)
                    .put("n", names)
            )
        }
        sp.edit().putString(KEY_DAYS, JSONObject().put("days", arr).toString()).apply()
    }

    fun summary(range: StatsRange): StatsSummary {
        val all = readRecords().values.sortedBy { it.day }
        val calendar = Calendar.getInstance()
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        val startCal = calendar.clone() as Calendar
        when (range) {
            StatsRange.DAY -> Unit
            StatsRange.WEEK -> {
                startCal.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
            }
            StatsRange.MONTH -> startCal.set(Calendar.DAY_OF_MONTH, 1)
        }
        val startDay = dayFormat.format(startCal.time)
        val inRange = all.filter { it.day >= startDay }

        val totals = mutableMapOf<String, Int>()
        val labels = mutableMapOf<String, String>()
        inRange.forEach { rec ->
            rec.folderCounts.forEach { (key, count) ->
                totals[key] = (totals[key] ?: 0) + count
                labels[key] = rec.folderNames[key] ?: DEFAULT_FOLDER_NAME
            }
        }
        val folders = totals.entries
            .map { FolderPlayStat(it.key, labels[it.key] ?: DEFAULT_FOLDER_NAME, it.value) }
            .sortedWith(compareByDescending<FolderPlayStat> { it.plays }.thenBy { it.name })

        val bars = when (range) {
            StatsRange.MONTH -> {
                val buckets = mutableListOf<StatsBar>()
                for (w in 3 downTo 0) {
                    val end = (calendar.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -w * 7) }
                    val begin = (end.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -6) }
                    val from = dayFormat.format(begin.time)
                    val to = dayFormat.format(end.time)
                    val ms = all.filter { it.day in from..to }.sumOf { it.durationMs }
                    buckets.add(StatsBar(shortFormat.format(begin.time), ms, w == 0))
                }
                buckets
            }
            else -> {
                val today = dayFormat.format(Date())
                (6 downTo 0).map { back ->
                    val cal = (calendar.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -back) }
                    val day = dayFormat.format(cal.time)
                    val ms = all.firstOrNull { it.day == day }?.durationMs ?: 0L
                    StatsBar(shortFormat.format(cal.time), ms, day == today)
                }
            }
        }

        return StatsSummary(
            totalMs = inRange.sumOf { it.durationMs },
            totalPlays = folders.sumOf { it.plays },
            activeDays = inRange.count { it.durationMs > 0L },
            folders = folders,
            bars = bars
        )
    }

    fun clear() {
        sp.edit().remove(KEY_DAYS).apply()
    }

    private fun readRecords(): Map<String, DayRecord> {
        val raw = sp.getString(KEY_DAYS, null) ?: return emptyMap()
        return try {
            val arr = JSONObject(raw).optJSONArray("days") ?: return emptyMap()
            val result = mutableMapOf<String, DayRecord>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val day = o.optString("d", "")
                if (day.isEmpty()) continue
                val rec = DayRecord(day, o.optLong("ms", 0L))
                o.optJSONObject("f")?.let { counts ->
                    for (k in counts.keys()) rec.folderCounts[k] = counts.optInt(k)
                }
                o.optJSONObject("n")?.let { names ->
                    for (k in names.keys()) rec.folderNames[k] = names.optString(k)
                }
                result[day] = rec
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }

    companion object {
        private const val PREFS_NAME = "play_stats_prefs"
        private const val KEY_DAYS = "stats_days_json"
        private const val MAX_DAYS = 400
        const val DEFAULT_FOLDER_KEY = "unknown"
        const val DEFAULT_FOLDER_NAME = "英语音频目录"
    }
}
