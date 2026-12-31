package com.example.timedmusicplayer.util

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import com.example.timedmusicplayer.BuildConfig
import com.example.timedmusicplayer.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Optional self-update against the latest GitHub Release.
 * Disabled unless enableSelfUpdate=true and githubRepo are set in gradle.properties.
 * Store builds must keep this disabled because app stores forbid self-installed APKs.
 */
object UpdateChecker {
    private class Release(val tag: String, val apkUrl: String)

    fun checkIfEnabled(activity: Activity) {
        if (!BuildConfig.ENABLE_SELF_UPDATE) return
        val repo = BuildConfig.GITHUB_REPO.trim()
        if (repo.isEmpty()) return
        CoroutineScope(Dispatchers.Main).launch {
            val release = withContext(Dispatchers.IO) { fetchRelease(repo) } ?: return@launch
            if (!isNewer(release.tag)) return@launch
            AlertDialog.Builder(activity)
                .setTitle(R.string.update_found_title)
                .setMessage(activity.getString(R.string.update_found_message, release.tag))
                .setPositiveButton(R.string.update_now) { _, _ ->
                    CoroutineScope(Dispatchers.Main).launch {
                        val apk = withContext(Dispatchers.IO) { fetchApk(activity, release.apkUrl) }
                        if (apk == null) {
                            Toast.makeText(activity, R.string.update_download_failed, Toast.LENGTH_LONG).show()
                        } else {
                            askToInstall(activity, apk)
                        }
                    }
                }
                .setNegativeButton(R.string.update_later, null)
                .show()
        }
    }

    private fun isNewer(tag: String): Boolean {
        val remote = tag.trim().removePrefix("v").split(".").mapNotNull { it.toIntOrNull() }
        val local = BuildConfig.VERSION_NAME.split(".").mapNotNull { it.toIntOrNull() }
        if (remote.isEmpty()) return false
        for (i in 0 until maxOf(remote.size, local.size)) {
            val a = remote.getOrNull(i) ?: 0
            val b = local.getOrNull(i) ?: 0
            if (a != b) return a > b
        }
        return false
    }

    private fun fetchRelease(repo: String): Release? {
        val connection = (URL("https://api.github.com/repos/$repo/releases/latest").openConnection()
            as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "TaicangEnglishPlayer")
        }
        return try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name", "")
            val assets = json.optJSONArray("assets") ?: return null
            var downloadUrl = ""
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name", "").endsWith(".apk", ignoreCase = true)) {
                    downloadUrl = asset.optString("browser_download_url", "")
                    break
                }
            }
            if (tag.isEmpty() || downloadUrl.isEmpty()) null else Release(tag, downloadUrl)
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchApk(context: Context, url: String): File? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 30000
            setRequestProperty("User-Agent", "TaicangEnglishPlayer")
        }
        return try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val folder = File(context.cacheDir, "updates").apply { mkdirs() }
            val target = File(folder, "taicang-player-update.apk")
            connection.inputStream.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            if (target.length() > 100_000L) target else null
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun askToInstall(activity: Activity, apk: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(activity, R.string.update_allow_install, Toast.LENGTH_LONG).show()
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${activity.packageName}")
                    }
                )
            } catch (_: Exception) {
            }
            return
        }
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apk
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.update_download_failed, Toast.LENGTH_LONG).show()
        }
    }
}
