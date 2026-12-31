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
 * Optional self-update for direct distribution.
 * Checks Gitee first (fast in mainland China) with GitHub as fallback, and picks
 * the highest version among reachable sources so a lagging mirror never blocks updates.
 * Store builds must keep enableSelfUpdate=false.
 */
object UpdateChecker {
    private class Release(val tag: String, val apkUrl: String, val source: String)

    private var lastCheckMs = 0L

    fun checkIfEnabled(activity: Activity) {
        if (!BuildConfig.ENABLE_SELF_UPDATE) return
        val now = System.currentTimeMillis()
        if (now - lastCheckMs < 10 * 60 * 1000L) return
        lastCheckMs = now

        CoroutineScope(Dispatchers.Main).launch {
            val release = withContext(Dispatchers.IO) { fetchBestRelease() } ?: return@launch
            AlertDialog.Builder(activity)
                .setTitle(R.string.update_found_title)
                .setMessage(activity.getString(R.string.update_found_message, "${release.tag} (${release.source})"))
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

    private fun fetchBestRelease(): Release? {
        val candidates = mutableListOf<Release>()
        val giteeRepo = BuildConfig.GITEE_REPO.trim()
        val githubRepo = BuildConfig.GITHUB_REPO.trim()
        if (giteeRepo.isNotEmpty()) {
            fetchRelease("https://gitee.com/api/v5/repos/$giteeRepo/releases/latest", "Gitee")
                ?.let { candidates.add(it) }
        }
        if (githubRepo.isNotEmpty()) {
            fetchRelease("https://api.github.com/repos/$githubRepo/releases/latest", "GitHub")
                ?.let { candidates.add(it) }
        }
        var best: Release? = null
        for (candidate in candidates) {
            if (!isNewer(candidate.tag) || !isTrustedHost(candidate.apkUrl)) continue
            val current = best
            if (current == null || compareVersions(parseVersion(candidate.tag), parseVersion(current.tag)) > 0) {
                best = candidate
            }
        }
        return best
    }

    private fun parseVersion(tag: String): List<Int> =
        tag.trim().removePrefix("v").split(".").mapNotNull { it.toIntOrNull() }

    private fun compareVersions(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val left = a.getOrNull(i) ?: 0
            val right = b.getOrNull(i) ?: 0
            if (left != right) return left.compareTo(right)
        }
        return 0
    }

    private fun isNewer(tag: String): Boolean {
        val remote = parseVersion(tag)
        if (remote.isEmpty()) return false
        return compareVersions(remote, parseVersion(BuildConfig.VERSION_NAME)) > 0
    }

    private fun isTrustedHost(url: String): Boolean {
        val host = runCatching { URL(url).host.lowercase() }.getOrNull() ?: return false
        return host == "gitee.com" || host == "github.com" ||
            host.endsWith(".gitee.com") || host.endsWith(".github.com") ||
            host.endsWith("githubusercontent.com")
    }

    private fun fetchRelease(apiUrl: String, source: String): Release? {
        val connection = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Accept", "application/vnd.github+json, application/json")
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
                val name = asset.optString("name", "")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    downloadUrl = asset.optString("browser_download_url", "")
                        .ifEmpty { asset.optString("download_url", "") }
                    if (downloadUrl.isNotEmpty()) break
                }
            }
            if (tag.isEmpty() || downloadUrl.isEmpty()) null else Release(tag, downloadUrl, source)
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchApk(context: Context, url: String): File? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 90000
            setRequestProperty("User-Agent", "TaicangEnglishPlayer")
            instanceFollowRedirects = true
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
