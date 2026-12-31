package com.example.timedmusicplayer.util

import android.content.Context
import android.os.Build
import com.example.timedmusicplayer.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Silent, anonymous install/usage ping for direct distribution.
 *
 * Sends only a random install id, app version and device model to the author's
 * own endpoint; no phone number, account, location or file names are collected.
 * Runs on a background thread with a short timeout and fails silently, so the
 * user never sees a prompt and playback is never affected.
 *
 * Events:
 *   install   - first launch after a fresh install (new install id)
 *   upgrade   - existing install id seen with a different version name
 *   heartbeat - at most one per local day for the same version
 *
 * Disabled when APP_STATS_URL is empty (store builds keep it empty).
 */
object InstallPing {
    private const val PREFS = "install_ping_prefs"
    private const val KEY_ID = "install_id"
    private const val KEY_LAST_VERSION = "last_version_name"
    private const val KEY_LAST_DAY = "last_report_day"

    fun reportAsync(context: Context) {
        val base = BuildConfig.APP_STATS_URL.trim()
        if (base.isEmpty()) return
        val ctx = context.applicationContext
        val t = Thread {
            try {
                report(ctx, base)
            } catch (_: Throwable) {
                // Silent by design: retry happens on a later launch.
            }
        }
        t.isDaemon = true
        t.name = "install-ping"
        t.priority = Thread.MIN_PRIORITY
        t.start()
    }

    @Synchronized
    private fun report(ctx: Context, base: String) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var id = sp.getString(KEY_ID, null)
        val firstTime = id == null
        if (id == null) {
            id = UUID.randomUUID().toString().replace("-", "")
            sp.edit().putString(KEY_ID, id).apply()
        }
        val versionName = BuildConfig.VERSION_NAME
        val lastVersion = sp.getString(KEY_LAST_VERSION, null)
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val lastDay = sp.getString(KEY_LAST_DAY, null)
        val event = when {
            firstTime -> "install"
            lastVersion != versionName -> "upgrade"
            lastDay != today -> "heartbeat"
            else -> return
        }

        val body = JSONObject()
            .put("id", id)
            .put("event", event)
            .put("vn", versionName)
            .put("vc", BuildConfig.VERSION_CODE)
            .put("model", Build.MODEL ?: "")

        val conn = URL(base).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("User-Agent", "TaicangEnglishPlayer/$versionName")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                sp.edit()
                    .putString(KEY_LAST_VERSION, versionName)
                    .putString(KEY_LAST_DAY, today)
                    .apply()
            }
        } finally {
            conn.disconnect()
        }
    }
}
