package com.example.timedmusicplayer.util

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.example.timedmusicplayer.model.MusicFolder
import com.example.timedmusicplayer.model.ScheduleSlot
import com.example.timedmusicplayer.model.TrackItem
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local settings store. All key names are kept stable so that installing a new
 * build over an existing one preserves folders, schedule windows and playback position.
 */
class PrefsStore(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun readFolders(): List<MusicFolder> {
        sp.getString(KEY_FOLDERS, null)?.let { raw ->
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    MusicFolder(
                        displayName = o.optString("name", o.optString("displayName", "")),
                        treeUri = o.optString("tree", o.optString("treeUri", "")),
                        sourceType = o.optString("kind", o.optString("sourceType", MusicFolder.SAF)),
                        filePath = o.optString("path", o.optString("filePath", ""))
                    )
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
        return readOldFolders()
    }

    fun writeFolders(folders: List<MusicFolder>) {
        val arr = JSONArray()
        folders.forEach {
            arr.put(
                JSONObject()
                    .put("name", it.displayName)
                    .put("tree", it.treeUri)
                    .put("kind", it.sourceType)
                    .put("path", it.filePath)
            )
        }
        sp.edit().putString(KEY_FOLDERS, arr.toString()).apply()
    }

    private fun readOldFolders(): List<MusicFolder> {
        val paths = sp.getStringSet("saved_folders", null)?.toList().orEmpty()
        val uris = sp.getStringSet("saved_folder_uris", null)?.toList().orEmpty()
        val restored = paths.zip(uris).map { (p, u) ->
            MusicFolder(displayName = p.substringAfterLast('/').ifEmpty { p }, treeUri = u)
        }
        if (restored.isNotEmpty()) writeFolders(restored)
        return restored
    }

    fun readSlots(): List<ScheduleSlot> {
        val raw = sp.getString(KEY_SLOTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val selected = mutableSetOf<Int>()
                o.optJSONArray("days")?.let { d ->
                    for (k in 0 until d.length()) selected.add(d.optInt(k))
                }
                ScheduleSlot(
                    id = o.optLong("id", i + 1L),
                    days = selected,
                    startHour = o.optInt("sh", o.optInt("startHour", 8)),
                    startMinute = o.optInt("sm", o.optInt("startMinute", 0)),
                    endHour = o.optInt("eh", o.optInt("endHour", 8)),
                    endMinute = o.optInt("em", o.optInt("endMinute", 30)),
                    enabled = o.optBoolean("on", o.optBoolean("enabled", true))
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun writeSlots(slots: List<ScheduleSlot>) {
        val arr = JSONArray()
        slots.forEach { slot ->
            val days = JSONArray()
            slot.days.forEach { days.put(it) }
            arr.put(
                JSONObject()
                    .put("id", slot.id)
                    .put("days", days)
                    .put("sh", slot.startHour)
                    .put("sm", slot.startMinute)
                    .put("eh", slot.endHour)
                    .put("em", slot.endMinute)
                    .put("on", slot.enabled)
            )
        }
        sp.edit().putString(KEY_SLOTS, arr.toString()).apply()
    }

    /** 0 = order loop, 1 = repeat one, 2 = shuffle loop. */
    var playMode: Int
        get() {
            val v = sp.getInt(KEY_PLAY_MODE, -1)
            if (v in 0..2) return v
            return if (sp.getBoolean("shuffle_mode", false)) 2 else 0
        }
        set(value) { sp.edit().putInt(KEY_PLAY_MODE, value.coerceIn(0, 2)).apply() }

    var shuffleMode: Boolean
        get() = playMode == 2
        set(value) { playMode = if (value) 2 else 0 }

    var fadeOutEnabled: Boolean
        get() = sp.getBoolean(KEY_FADE_OUT, true)
        set(value) { sp.edit().putBoolean(KEY_FADE_OUT, value).apply() }

    var lastTotalDurationSeconds: Int
        get() = sp.getInt(KEY_TOTAL_DURATION, 1800)
        set(value) { sp.edit().putInt(KEY_TOTAL_DURATION, value).apply() }

    var scheduledHour: Int
        get() = sp.getInt(KEY_SCHEDULE_HOUR, -1)
        set(value) { sp.edit().putInt(KEY_SCHEDULE_HOUR, value).apply() }

    var scheduledMinute: Int
        get() = sp.getInt(KEY_SCHEDULE_MINUTE, -1)
        set(value) { sp.edit().putInt(KEY_SCHEDULE_MINUTE, value).apply() }

    /**
     * Master switch for scheduled playback. Defaults to ON for installs that never
     * touched the switch, so merely adding a time window is enough to activate it.
     */
    var scheduleEnabled: Boolean
        get() = sp.getBoolean(KEY_SCHEDULE_ENABLED, true)
        set(value) { sp.edit().putBoolean(KEY_SCHEDULE_ENABLED, value).apply() }

    var lastTrackUri: String
        get() = sp.getString(KEY_LAST_URI, "").orEmpty()
        set(value) { sp.edit().putString(KEY_LAST_URI, value).apply() }

    var lastTrackIndex: Int
        get() = sp.getInt(KEY_LAST_INDEX, 0)
        set(value) { sp.edit().putInt(KEY_LAST_INDEX, value).apply() }

    var lastPositionMs: Long
        get() = sp.getLong(KEY_LAST_POSITION, 0L)
        set(value) { sp.edit().putLong(KEY_LAST_POSITION, value).apply() }

    var lastDurationMs: Long
        get() = sp.getLong(KEY_LAST_DURATION, 0L)
        set(value) { sp.edit().putLong(KEY_LAST_DURATION, value).apply() }

    fun writePosition(index: Int, positionMs: Long, key: String, durationMs: Long = 0L) {
        sp.edit()
            .putInt(KEY_LAST_INDEX, index)
            .putLong(KEY_LAST_POSITION, positionMs)
            .putString(KEY_LAST_URI, key)
            .putLong(KEY_LAST_DURATION, durationMs)
            .apply()
    }

    /** Request codes of registered alarms; used to cancel stale ones before re-registering. */
    var registeredAlarmCodes: Set<Int>
        get() {
            val raw = sp.getString(KEY_ALARM_CODES, null) ?: return emptySet()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { arr.getInt(it) }.toSet()
            } catch (_: Exception) {
                emptySet()
            }
        }
        set(value) {
            val arr = JSONArray()
            value.forEach { arr.put(it) }
            sp.edit().putString(KEY_ALARM_CODES, arr.toString()).apply()
        }

    fun readTrackCache(fingerprint: String): List<TrackItem>? {
        if (sp.getString(KEY_CACHE_FINGERPRINT, null) != fingerprint) return null
        val raw = sp.getString(KEY_CACHE_TRACKS, null) ?: return null
        return try {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("items") ?: root.optJSONArray("tracks") ?: return null
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                TrackItem(
                    uri = o.optString("u", o.optString("uri", ""))
                        .takeIf { it.isNotEmpty() }?.let { Uri.parse(it) },
                    sortKey = o.optString("k", o.optString("sortKey", "")),
                    displayName = o.optString("n", o.optString("displayName", "")),
                    filePath = o.optString("p", o.optString("filePath", "")),
                    folderKey = o.optString("fk", ""),
                    folderName = o.optString("fn", "")
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun writeTrackCache(fingerprint: String, tracks: List<TrackItem>) {
        val arr = JSONArray()
        tracks.forEach {
            arr.put(
                JSONObject()
                    .put("u", it.uri?.toString().orEmpty())
                    .put("k", it.sortKey)
                    .put("n", it.displayName)
                    .put("p", it.filePath)
                    .put("fk", it.folderKey)
                    .put("fn", it.folderName)
            )
        }
        sp.edit()
            .putString(KEY_CACHE_FINGERPRINT, fingerprint)
            .putString(KEY_CACHE_TRACKS, JSONObject().put("items", arr).toString())
            .apply()
    }

    fun clearTrackCache() {
        sp.edit().remove(KEY_CACHE_FINGERPRINT).remove(KEY_CACHE_TRACKS).apply()
    }

    var brokenTrackKeys: Set<String>
        get() {
            val raw = sp.getString(KEY_BROKEN, null) ?: return emptySet()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { arr.getString(it) }.toSet()
            } catch (_: Exception) {
                emptySet()
            }
        }
        set(value) {
            val arr = JSONArray()
            value.take(300).forEach { arr.put(it) }
            sp.edit().putString(KEY_BROKEN, arr.toString()).apply()
        }

    fun markBroken(key: String) {
        if (key.isNotEmpty()) brokenTrackKeys = brokenTrackKeys + key
    }

    var languageMode: String
        get() = sp.getString(KEY_LANGUAGE, LocaleHelper.SYSTEM) ?: LocaleHelper.SYSTEM
        set(value) { sp.edit().putString(KEY_LANGUAGE, value).apply() }

    /**
     * Epoch millis until which schedule auto-start stays suppressed after the user
     * manually paused or stopped playback inside an active window.
     */
    var manualPauseUntilMs: Long
        get() = sp.getLong(KEY_MANUAL_PAUSE_UNTIL, 0L)
        set(value) { sp.edit().putLong(KEY_MANUAL_PAUSE_UNTIL, value).apply() }

    /**
     * Keeps a low-priority foreground notification alive between windows so the
     * process keeps its foreground status and is far less likely to be frozen.
     * Defaults to on: reliability matters more than one quiet notification line.
     */
    var guardEnabled: Boolean
        get() = sp.getBoolean(KEY_GUARD_ENABLED, true)
        set(value) { sp.edit().putBoolean(KEY_GUARD_ENABLED, value).apply() }

    /** Speaker output gain in dB, 0..6 in 1 dB steps; 0 means no boost. */
    var gainDb: Int
        get() = sp.getInt(KEY_GAIN_DB, 0).coerceIn(0, 6)
        set(value) { sp.edit().putInt(KEY_GAIN_DB, value.coerceIn(0, 6)).apply() }

    companion object {
        const val PREFS_NAME = "music_service_prefs"
        private const val KEY_FOLDERS = "folders_json"
        private const val KEY_SLOTS = "schedule_slots_json"
        private const val KEY_PLAY_MODE = "play_mode"
        private const val KEY_FADE_OUT = "fade_out_enabled"
        private const val KEY_TOTAL_DURATION = "last_total_duration"
        private const val KEY_SCHEDULE_HOUR = "schedule_hour"
        private const val KEY_SCHEDULE_MINUTE = "schedule_minute"
        private const val KEY_SCHEDULE_ENABLED = "schedule_enabled"
        private const val KEY_LAST_URI = "last_track_uri"
        private const val KEY_LAST_INDEX = "last_track_index"
        private const val KEY_LAST_POSITION = "last_position_ms"
        private const val KEY_LAST_DURATION = "last_duration_ms"
        private const val KEY_ALARM_CODES = "active_alarm_codes"
        private const val KEY_CACHE_FINGERPRINT = "track_cache_signature"
        private const val KEY_CACHE_TRACKS = "track_cache_json"
        private const val KEY_BROKEN = "broken_tracks"
        private const val KEY_LANGUAGE = "language_mode"
        private const val KEY_MANUAL_PAUSE_UNTIL = "manual_pause_until_ms"
        private const val KEY_GUARD_ENABLED = "guard_service_enabled"
        private const val KEY_GAIN_DB = "audio_gain_db"
    }
}
