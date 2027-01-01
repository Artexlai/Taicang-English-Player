package com.example.timedmusicplayer.util

import android.content.Context
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local ring buffer of scheduling / wake-up diagnostics. It never leaves the
 * device unless the user copies it from the in-app diagnostics dialog, and it
 * is what makes a missed window explainable: did the alarm fire, was the
 * service start rejected, or did playback fail to begin?
 */
object DiagLog {
    private const val PREFS = "diag_log_prefs"
    private const val KEY_LINES = "lines"
    private const val MAX_LINES = 240

    @Synchronized
    fun add(context: Context, tag: String, message: String) {
        try {
            val app = context.applicationContext
            val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val arr = JSONArray(sp.getString(KEY_LINES, "[]"))
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            arr.put("$stamp [$tag] $message")
            val start = (arr.length() - MAX_LINES).coerceAtLeast(0)
            val trimmed = JSONArray()
            for (i in start until arr.length()) trimmed.put(arr.optString(i))
            sp.edit().putString(KEY_LINES, trimmed.toString()).apply()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun read(context: Context): List<String> {
        return try {
            val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val arr = JSONArray(sp.getString(KEY_LINES, "[]"))
            (0 until arr.length()).map { arr.optString(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun clear(context: Context) {
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_LINES).apply()
        } catch (_: Exception) {
        }
    }
}
