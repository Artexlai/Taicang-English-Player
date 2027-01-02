package com.example.timedmusicplayer.util

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import com.example.timedmusicplayer.BuildConfig
import com.example.timedmusicplayer.MainActivity
import com.example.timedmusicplayer.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Optional self-update for direct distribution.
 *
 * Flow: ask Gitee/GitHub for the newest tag -> build the same APK name on every
 * channel we publish to (NAS mirror, Cloudflare mirror, Gitee asset, GitHub asset)
 * -> probe all of them in parallel and rank by response time -> download from the
 * fastest one (single stream, no Range needed) -> verify size, package name,
 * version code and signing certificate -> hand the file to the system installer.
 * If a channel fails, the next fastest one is tried automatically. Every step is
 * written to DiagLog so a failed update on a real phone can be explained later.
 *
 * Store builds must keep enableSelfUpdate=false.
 */
object UpdateChecker {
    private const val TAG = "升级"
    private const val APK_PREFIX = "taicang-english-player-"
    private const val UPDATE_DIR = "updates"
    private const val APK_FILE = "taicang-player-update.apk"
    private const val PART_FILE = "taicang-player-update.apk.part"
    private const val NOTIFY_CHANNEL = "app_update"
    private const val NOTIFY_ID = 2001
    private const val AUTO_THROTTLE_MS = 10 * 60 * 1000L
    private const val PROBE_TIMEOUT_MS = 6000
    private const val PROBE_BYTES = 32 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MIN_APK_BYTES = 1_000_000L
    private const val USER_AGENT = "TaicangEnglishPlayer"
    private fun manifestUrls(): List<String> {
        val urls = mutableListOf(
            "https://blog.artex.work/download/update.json",
            "https://artex.work/download/update.json"
        )
        // Repo raw files do not consume the Gitee/GitHub releases API quota and are
        // fast on mainland networks. They are the third/fourth discovery path.
        val giteeRepo = BuildConfig.GITEE_REPO.trim()
        if (giteeRepo.isNotEmpty()) urls.add("https://gitee.com/$giteeRepo/raw/main/update.json")
        val githubRepo = BuildConfig.GITHUB_REPO.trim()
        if (githubRepo.isNotEmpty()) urls.add("https://raw.githubusercontent.com/$githubRepo/main/update.json")
        return urls
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lastAutoCheckMs = 0L
    private var working = false
    @Volatile
    private var lastFailKind: String = ""
    @Volatile
    private var cancelRequested = false

    private var progressDialog: AlertDialog? = null
    private var progressBar: ProgressBar? = null
    private var progressText: TextView? = null

    @Volatile
    private var pendingApk: File? = null
    @Volatile
    private var pendingVersion: String = ""

    private data class Source(val name: String, val url: String)
    private data class Asset(val name: String, val url: String)
    private data class ApiRelease(val tag: String, val source: String, val assets: List<Asset>)
    private data class RemoteRelease(
        val tag: String,
        val version: String,
        val sources: List<Source>,
        val sha256: String = "",
        val size: Long = -1L
    )
    private data class Discovery(val release: RemoteRelease?, val reachable: Boolean)
    private data class ProbeResult(val source: Source, val ms: Long, val total: Long, val ok: Boolean)

    // ------------------------------------------------------------------ public API

    /** Called from MainActivity.onCreate; throttled to one network check per 10 minutes. */
    fun checkIfEnabled(activity: Activity) {
        if (!BuildConfig.ENABLE_SELF_UPDATE) return
        val now = System.currentTimeMillis()
        if (now - lastAutoCheckMs < AUTO_THROTTLE_MS) return
        lastAutoCheckMs = now
        check(activity, manual = false)
    }

    /** Called from the settings "check for updates" button; ignores the throttle. */
    fun checkManually(activity: Activity) {
        if (!BuildConfig.ENABLE_SELF_UPDATE) {
            toast(activity, R.string.update_disabled_toast)
            return
        }
        check(activity, manual = true)
    }

    /**
     * Called from MainActivity / SettingsActivity onResume and onNewIntent. If a verified
     * APK is waiting (downloaded while the app was in the background, or blocked on the
     * unknown sources permission) and installation is now allowed, prompt immediately.
     */
    fun resumePending(activity: Activity) {
        if (!BuildConfig.ENABLE_SELF_UPDATE) return
        val file = pendingApk ?: return
        val version = pendingVersion
        if (!file.exists()) {
            pendingApk = null
            return
        }
        if (working) return
        if (!canInstall(activity)) return
        askToInstall(activity, file, version)
    }

    // ------------------------------------------------------------------ discovery

    private fun check(activity: Activity, manual: Boolean) {
        if (working) {
            if (manual) toast(activity, R.string.update_busy_toast)
            return
        }
        working = true
        val appContext = activity.applicationContext
        scope.launch {
            try {
                val discovery = withContext(Dispatchers.IO) { fetchLatestRelease(appContext) }
                val release = discovery.release
                if (release == null) {
                    working = false
                    if (discovery.reachable) {
                        DiagLog.add(appContext, TAG, "检查更新：已是最新版本 v${BuildConfig.VERSION_NAME}")
                        if (manual) {
                            Toast.makeText(
                                activity,
                                activity.getString(R.string.update_latest_toast, "v" + BuildConfig.VERSION_NAME),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else {
                        DiagLog.add(appContext, TAG, "检查更新：所有发布源均无法连接")
                        if (manual) toast(activity, R.string.update_check_failed)
                    }
                    return@launch
                }
                DiagLog.add(appContext, TAG, "发现新版本 v${release.version}（${release.sources.joinToString("/") { it.name }}）")
                if (activity.isFinishing || activity.isDestroyed) {
                    working = false
                    return@launch
                }
                showFoundDialog(activity, release)
            } catch (e: Exception) {
                DiagLog.add(appContext, TAG, "检查更新异常：${e.javaClass.simpleName}")
                working = false
                if (manual) toast(activity, R.string.update_check_failed)
            }
        }
    }

    private fun fetchLatestRelease(context: Context): Discovery {
        val giteeRepo = BuildConfig.GITEE_REPO.trim()
        val githubRepo = BuildConfig.GITHUB_REPO.trim()

        // 1) Preferred: our own static manifest on Cloudflare / NAS, plus the raw file
        //    in both repositories. None of them consume the releases API quota.
        for (url in manifestUrls()) {
            val json = getJson(url, 8000)
            if (json == null) {
                DiagLog.add(context, TAG, "版本清单不可用：$url")
                continue
            }
            val version = json.optString("version", "").trim().removePrefix("v").removePrefix("V")
            if (version.isEmpty()) {
                DiagLog.add(context, TAG, "版本清单内容异常：$url")
                continue
            }
            DiagLog.add(context, TAG, "新版本来自清单：$url（v$version）")
            if (!isNewer(version)) return Discovery(null, true)
            return Discovery(buildFromManifest(json, version, giteeRepo, githubRepo), true)
        }

        // 2) Fallback: GitHub / Gitee releases API (for older manifests or mirrors).
        DiagLog.add(context, TAG, "版本清单均不可用，回退 GitHub/Gitee API")
        val found = mutableListOf<ApiRelease>()
        if (giteeRepo.isNotEmpty()) {
            fetchApi("https://gitee.com/api/v5/repos/$giteeRepo/releases/latest", "Gitee")?.let { found.add(it) }
        }
        if (githubRepo.isNotEmpty()) {
            fetchApi("https://api.github.com/repos/$githubRepo/releases/latest", "GitHub")?.let { found.add(it) }
        }
        val best = found.filter { isNewer(it.tag) }
            .maxByOrNull { scoreOf(parseVersion(it.tag)) }
            ?: return Discovery(null, found.isNotEmpty())
        val tag = best.tag.trim()
        val version = tag.removePrefix("v").removePrefix("V")
        val fileName = "$APK_PREFIX$version.apk"

        val sources = mutableListOf<Source>()
        // Our own mirrors first: no redirects, no captive portals, fastest in mainland China.
        sources.add(Source("NAS", "https://artex.work/download/$fileName"))
        sources.add(Source("Cloudflare", "https://blog.artex.work/download/$fileName"))
        for (r in found) {
            if (!r.tag.trim().equals(tag, ignoreCase = true)) continue
            for (a in r.assets) {
                if (a.name.equals(fileName, ignoreCase = true) && isTrustedHttps(a.url)) {
                    sources.add(Source(r.source, a.url))
                }
            }
        }
        if (giteeRepo.isNotEmpty()) {
            sources.add(Source("Gitee", "https://gitee.com/$giteeRepo/releases/download/$tag/$fileName"))
        }
        if (githubRepo.isNotEmpty()) {
            sources.add(Source("GitHub", "https://github.com/$githubRepo/releases/download/$tag/$fileName"))
        }
        return Discovery(RemoteRelease(tag, version, sources.distinctBy { it.url }), true)
    }

    /** Parse our own /download/update.json (published to NAS, Cloudflare and both repos). */
    private fun buildFromManifest(
        json: JSONObject,
        version: String,
        giteeRepo: String,
        githubRepo: String
    ): RemoteRelease {
        val tag = json.optString("tag", "").trim().ifEmpty { "v$version" }
        val apk = json.optString("apk", "").trim().ifEmpty { "$APK_PREFIX$version.apk" }
        val sha = json.optString("sha256", "").trim()
        val size = json.optLong("size", -1L)

        val sources = mutableListOf<Source>()
        val arr = json.optJSONArray("sources")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val u = arr.optString(i, "").trim()
                if (isTrustedHttps(u) && u.endsWith("/$apk", ignoreCase = true)) {
                    sources.add(Source(sourceName(u), u))
                }
            }
        }
        sources.add(Source("NAS", "https://artex.work/download/$apk"))
        sources.add(Source("Cloudflare", "https://blog.artex.work/download/$apk"))
        if (giteeRepo.isNotEmpty()) {
            sources.add(Source("Gitee", "https://gitee.com/$giteeRepo/releases/download/$tag/$apk"))
        }
        if (githubRepo.isNotEmpty()) {
            sources.add(Source("GitHub", "https://github.com/$githubRepo/releases/download/$tag/$apk"))
        }
        return RemoteRelease(tag, version, sources.distinctBy { it.url }, sha, size)
    }

    private fun sourceName(url: String): String = when (URL(url).host.lowercase()) {
        "artex.work" -> "NAS"
        "blog.artex.work" -> "Cloudflare"
        "gitee.com" -> "Gitee"
        "raw.githubusercontent.com" -> "GitHubRaw"
        else -> "GitHub"
    }

    private fun getJson(url: String, timeoutMs: Int): JSONObject? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json, application/json")
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("Pragma", "no-cache")
            setRequestProperty("User-Agent", USER_AGENT)
        }
        return try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchApi(apiUrl: String, source: String): ApiRelease? {
        val json = getJson(apiUrl, 8000) ?: return null
        val tag = json.optString("tag_name", "")
        if (tag.isEmpty()) return null
        val assets = mutableListOf<Asset>()
        val arr = json.optJSONArray("assets")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                val name = a.optString("name", "")
                val url = a.optString("browser_download_url", "")
                    .ifEmpty { a.optString("download_url", "") }
                    .ifEmpty { a.optString("url", "") }
                if (url.isNotEmpty()) assets.add(Asset(name, url))
            }
        }
        return ApiRelease(tag, source, assets)
    }

    private fun parseVersion(tag: String): List<Int> =
        tag.trim().removePrefix("v").removePrefix("V").split(".").mapNotNull { it.toIntOrNull() }

    private fun scoreOf(v: List<Int>): Long {
        var score = 0L
        for (i in 0 until 3) score = score * 1000 + (v.getOrNull(i) ?: 0).toLong()
        return score
    }

    private fun isNewer(tag: String): Boolean {
        val remote = parseVersion(tag)
        if (remote.isEmpty()) return false
        return scoreOf(remote) > scoreOf(parseVersion(BuildConfig.VERSION_NAME))
    }

    private fun isTrustedHttps(url: String): Boolean {
        val u = runCatching { URL(url) }.getOrNull() ?: return false
        if (!u.protocol.equals("https", ignoreCase = true)) return false
        val host = u.host.lowercase()
        return host == "artex.work" || host == "blog.artex.work" ||
            host == "gitee.com" || host == "github.com" ||
            host.endsWith(".gitee.com") || host.endsWith(".github.com") ||
            host.endsWith("githubusercontent.com")
    }

    // ------------------------------------------------------------------ user dialogs

    private fun showFoundDialog(activity: Activity, release: RemoteRelease) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.update_found_title)
            .setMessage(activity.getString(R.string.update_found_message, "v${release.version}"))
            .setPositiveButton(R.string.update_now) { _, _ -> startDownload(activity, release) }
            .setNegativeButton(R.string.update_later) { _, _ -> finishWork() }
            .setOnCancelListener { finishWork() }
            .show()
    }

    private fun showRetryDialog(activity: Activity, release: RemoteRelease, verifyFailed: Boolean = false) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (verifyFailed) {
            // The bytes arrived and matched the manifest, but this device refused the
            // APK locally (e.g. API 28/29 signing check bug in older builds). Do not
            // mislead the user with a "check your network" message.
            AlertDialog.Builder(activity)
                .setTitle(R.string.update_verify_failed_title)
                .setMessage(R.string.update_verify_failed_message)
                .setPositiveButton(R.string.update_manual_download) { _, _ ->
                    finishWork()
                    try {
                        activity.startActivity(Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://blog.artex.work/manual/")))
                    } catch (_: Exception) {
                    }
                }
                .setNegativeButton(R.string.update_later) { _, _ -> finishWork() }
                .setOnCancelListener { finishWork() }
                .show()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.update_failed_title)
            .setMessage(R.string.update_download_failed)
            .setPositiveButton(R.string.update_retry) { _, _ -> startDownload(activity, release) }
            .setNegativeButton(R.string.update_later) { _, _ -> finishWork() }
            .setOnCancelListener { finishWork() }
            .show()
    }

    private fun finishWork() {
        working = false
    }

    // ------------------------------------------------------------------ probe + download

    private fun startDownload(activity: Activity, release: RemoteRelease) {
        val appContext = activity.applicationContext
        cancelRequested = false
        working = true
        DiagLog.add(appContext, TAG, "开始更新流程 v${release.version}，候选源 ${release.sources.size} 个")
        scope.launch {
            try {
                val ranked = withContext(Dispatchers.IO) { rankSources(release.sources) }
                DiagLog.add(appContext, TAG, "测速结果：" + summarizeProbe(ranked, release.sources))
                if (ranked.isEmpty()) {
                    working = false
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        showRetryDialog(activity, release)
                    }
                    return@launch
                }
                if (cancelRequested) {
                    working = false
                    return@launch
                }
                if (activity.isFinishing || activity.isDestroyed) {
                    working = false
                    return@launch
                }
                showProgress(activity, activity.getString(R.string.update_probing), indeterminate = true)

                val dir = File(appContext.filesDir, UPDATE_DIR).apply { mkdirs() }
                val target = File(dir, APK_FILE)
                val part = File(dir, PART_FILE)

                var verified: File? = null
                var usedSource = ""
                var sawVerifyFailure = false
                for (probe in ranked) {
                    if (cancelRequested) break
                    runOnUi(activity) {
                        setProgress(activity.getString(R.string.update_downloading_fmt, "v${release.version}", 0), 0, indeterminate = false)
                    }
                    val file = withContext(Dispatchers.IO) {
                        downloadAndVerify(
                            appContext, probe.source, part, target,
                            release.version, release.sha256, release.size
                        ) { pct ->
                            runOnUi(activity) {
                                setProgress(
                                    activity.getString(R.string.update_downloading_fmt, "v${release.version}", pct),
                                    pct,
                                    indeterminate = false
                                )
                            }
                        }
                    }
                    if (file != null) {
                        verified = file
                        usedSource = probe.source.name
                        break
                    }
                    if (cancelRequested) break
                    val kind = lastFailKind
                    if (kind.startsWith("verify")) sawVerifyFailure = true
                    DiagLog.add(appContext, TAG, "源 ${probe.source.name} 下载或校验失败（$kind），尝试下一个")
                }

                dismissProgress()
                if (cancelRequested) {
                    DiagLog.add(appContext, TAG, "用户取消了更新")
                    working = false
                    return@launch
                }
                val apk = verified
                if (apk == null) {
                    working = false
                    DiagLog.add(appContext, TAG, "所有下载源均失败（verifyFailed=$sawVerifyFailure）")
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        showRetryDialog(activity, release, verifyFailed = sawVerifyFailure)
                    }
                    return@launch
                }
                working = false
                DiagLog.add(appContext, TAG, "下载校验通过：${apk.name} 来自 $usedSource（${apk.length() / 1024} KB）")
                onDownloaded(appContext, activity, apk, release.version)
            } catch (e: Exception) {
                dismissProgress()
                working = false
                DiagLog.add(appContext, TAG, "更新流程异常：${e.javaClass.simpleName}")
                if (!activity.isFinishing && !activity.isDestroyed) {
                    showRetryDialog(activity, release)
                }
            }
        }
    }

    private suspend fun rankSources(sources: List<Source>): List<ProbeResult> = coroutineScope {
        val jobs = sources.map { src -> async(Dispatchers.IO) { probe(src) } }
        jobs.awaitAll().filter { it.ok }.sortedBy { it.ms }
    }

    private fun summarizeProbe(ranked: List<ProbeResult>, sources: List<Source>): String {
        val okNames = ranked.map { "${it.source.name} ${it.ms}ms" }
        val failed = sources.filter { s -> ranked.none { it.source.url == s.url } }.map { it.name }
        return (okNames + failed.map { "$it 不可用" }).joinToString("，")
    }

    /** Small GET with Range; measures how long the first 32 KB take and learns the full size. */
    private fun probe(src: Source): ProbeResult {
        val started = System.nanoTime()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(src.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = PROBE_TIMEOUT_MS
                readTimeout = PROBE_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Range", "bytes=0-${PROBE_BYTES - 1}")
            }
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                return ProbeResult(src, Long.MAX_VALUE, -1, false)
            }
            val type = conn.contentType.orEmpty().lowercase()
            if (type.contains("text/html")) return ProbeResult(src, Long.MAX_VALUE, -1, false)
            val total = parseTotal(conn)
            val buffer = ByteArray(8 * 1024)
            var read = 0
            conn.inputStream.use { input ->
                while (read < PROBE_BYTES) {
                    val n = input.read(buffer)
                    if (n <= 0) break
                    read += n
                }
            }
            val ms = (System.nanoTime() - started) / 1_000_000
            val ok = read >= 1024 && (total < 0 || total >= MIN_APK_BYTES)
            ProbeResult(src, ms, total, ok)
        } catch (_: Exception) {
            ProbeResult(src, Long.MAX_VALUE, -1, false)
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseTotal(conn: HttpURLConnection): Long {
        val range = conn.getHeaderField("Content-Range")
        if (range != null && range.contains("/")) {
            val n = range.substringAfterLast("/").trim().toLongOrNull()
            if (n != null && n > 0) return n
        }
        if (conn.responseCode == HttpURLConnection.HTTP_OK) {
            val n = conn.contentLengthLong
            if (n > 0) return n
        }
        return -1
    }

    /**
     * Single-stream download into a .part file, then verify it is a complete,
     * signed-by-us APK of the expected version before promoting it to the target.
     * Returns the verified file or null; never leaves a partial file behind.
     */
    private fun downloadAndVerify(
        context: Context,
        source: Source,
        part: File,
        target: File,
        version: String,
        expectedSha256: String,
        expectedSize: Long,
        onProgress: (Int) -> Unit
    ): File? {
        var conn: HttpURLConnection? = null
        lastFailKind = ""
        try {
            part.delete()
            conn = (URL(source.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                // Never let the platform transparently gunzip: Content-Length would
                // then describe the compressed bytes while we count inflated ones.
                setRequestProperty("Accept-Encoding", "identity")
            }
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) { lastFailKind = "network:HTTP $code"; return null }
            val type = conn.contentType.orEmpty().lowercase()
            if (type.contains("text/html")) { lastFailKind = "network:返回网页"; return null }
            val expected = conn.contentLengthLong
            if (expected in 1L until MIN_APK_BYTES) { lastFailKind = "network:响应大小异常($expected)"; return null }
            val digest = if (expectedSha256.length == 64) {
                runCatching { MessageDigest.getInstance("SHA-256") }.getOrNull()
            } else null
            var written = 0L
            var lastPct = -1
            val buffer = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    while (true) {
                        if (cancelRequested) return null
                        val n = input.read(buffer)
                        if (n <= 0) break
                        output.write(buffer, 0, n)
                        digest?.update(buffer, 0, n)
                        written += n
                        if (expected > 0) {
                            val pct = (written * 100 / expected).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            if (written < MIN_APK_BYTES) { lastFailKind = "network:下载字节不足($written)"; return null }
            if (expected > 0 && written != expected) { lastFailKind = "network:长度不一致($written≠$expected)"; return null }
            if (expectedSize > 0 && written != expectedSize) { lastFailKind = "network:与清单大小不符(${written}≠$expectedSize)"; return null }
            if (digest != null) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    lastFailKind = "network:SHA-256不匹配"
                    DiagLog.add(context, TAG, "源 ${source.name} 下载文件 SHA-256 不匹配")
                    return null
                }
            }
            if (!verifyApk(context, part, version)) {
                lastFailKind = "verify:APK校验未通过"
                return null
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) { lastFailKind = "local:保存文件失败"; return null }
            onProgress(100)
            return target
        } catch (e: Exception) {
            lastFailKind = "network:${e.javaClass.simpleName}"
            DiagLog.add(context, TAG, "源 ${source.name} 下载异常：${e.javaClass.simpleName}")
            return null
        } finally {
            conn?.disconnect()
            if (part.exists() && !part.isDirectory) part.delete()
        }
    }

    private fun verifyApk(context: Context, file: File, version: String): Boolean {
        val info: PackageInfo = archiveInfo(context, file) ?: run {
            DiagLog.add(context, TAG, "APK 校验失败：系统无法解析安装包")
            return false
        }
        if (info.packageName != context.packageName) {
            DiagLog.add(context, TAG, "APK 校验失败：包名不符（${info.packageName}）")
            return false
        }
        val archiveName = info.versionName.orEmpty().trim()
        if (archiveName.isNotEmpty() && archiveName != version) {
            DiagLog.add(context, TAG, "APK 校验失败：版本名不符（$archiveName ≠ $version）")
            return false
        }
        val archiveCode = if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        val liveCode = if (Build.VERSION.SDK_INT >= 28) {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong()
        }
        if (archiveCode <= liveCode) {
            DiagLog.add(context, TAG, "APK 校验失败：版本号未提升（$archiveCode ≤ $liveCode）")
            return false
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val archiveSigners = signersFrom(info)
            val liveInfo = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
            )
            val liveSigners = signersFrom(liveInfo)
            if (archiveSigners.isEmpty() || liveSigners.isEmpty() || archiveSigners.intersect(liveSigners).isEmpty()) {
                DiagLog.add(context, TAG, "APK 校验失败：签名不一致（安装包 ${archiveSigners.size} 个/本机 ${liveSigners.size} 个）")
                return false
            }
        }
        return true
    }

    /**
     * Signer certs of a PackageInfo. On API 28/29 (and some Android 13 OEM builds)
     * getPackageArchiveInfo() only fills archive signers when GET_SIGNATURES was
     * requested; signingInfo comes back null if GET_SIGNING_CERTIFICATES is passed
     * alone. Prefer signingInfo, then fall back to the legacy signatures array.
     */
    private fun signersFrom(info: PackageInfo): Set<String> {
        if (Build.VERSION.SDK_INT >= 28) {
            val modern = certSha256(info.signingInfo?.apkContentsSigners)
            if (modern.isNotEmpty()) return modern
        }
        @Suppress("DEPRECATION")
        val legacy = info.signatures
        return certSha256(legacy)
    }

    /** Compare raw certificate bytes instead of Signature.hashCode(), which varies by ROM. */
    private fun certSha256(signers: Array<android.content.pm.Signature>?): Set<String> {
        if (signers.isNullOrEmpty()) return emptySet()
        return signers.mapNotNull { sig ->
            runCatching {
                MessageDigest.getInstance("SHA-256")
                    .digest(sig.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            }.getOrNull()
        }.toSet()
    }

    private fun archiveInfo(context: Context, file: File): PackageInfo? {
        return try {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= 28) {
                // Request legacy GET_SIGNATURES together with GET_SIGNING_CERTIFICATES:
                // archive parsing on API 28/29 ignores the latter on its own.
                @Suppress("DEPRECATION")
                val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
                pm.getPackageArchiveInfo(file.absolutePath, flags)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(file.absolutePath, 0)
            }
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ install

    private fun onDownloaded(context: Context, activity: Activity, apk: File, version: String) {
        pendingApk = apk
        pendingVersion = version
        // Always post a safety-net notification; askToInstall() clears it once the
        // system installer actually opens. This covers background downloads and
        // permission-settings round trips without ever failing silently.
        notifyDownloaded(context, version)
        if (activity.isFinishing || activity.isDestroyed) return
        // The progress AlertDialog owns window focus until the frame after dismiss().
        // Checking hasWindowFocus() here misclassified a foreground activity as
        // background and skipped installation. Post to the decor view so focus has
        // settled before we hand the APK to the system installer.
        try {
            activity.window.decorView.post {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    askToInstall(activity, apk, version)
                }
            }
        } catch (_: Exception) {
            askToInstall(activity, apk, version)
        }
    }

    private fun canInstall(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    private fun askToInstall(activity: Activity, file: File, version: String) {
        if (!file.exists()) return
        if (!canInstall(activity)) {
            DiagLog.add(activity, TAG, "尚未允许安装未知来源应用，跳转系统设置")
            toast(activity, R.string.update_allow_install)
            val packageUri = Uri.parse("package:${activity.packageName}")
            val ok = try {
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri)
                )
                true
            } catch (_: Exception) {
                false
            }
            if (!ok) {
                try {
                    activity.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
                    )
                } catch (e: Exception) {
                    DiagLog.add(activity, TAG, "打开系统设置失败：${e.javaClass.simpleName}")
                }
            }
            return
        }
        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri("apk", uri)
            }
            pendingApk = null
            pendingVersion = ""
            activity.startActivity(intent)
            DiagLog.add(activity, TAG, "已拉起系统安装器 v$version")
            try {
                NotificationManagerCompat.from(activity).cancel(NOTIFY_ID)
            } catch (_: Exception) {
            }
        } catch (e: Exception) {
            pendingApk = file
            DiagLog.add(activity, TAG, "拉起安装器失败：${e.javaClass.simpleName}")
            toast(activity, R.string.update_download_failed)
            // Last resort: open the mirror in the browser; downloads there are not
            // subject to in-app install restrictions and the user can tap the APK.
            try {
                val fallback = "https://artex.work/download/$APK_PREFIX$version.apk"
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallback)))
            } catch (_: Exception) {
            }
        }
    }

    private fun notifyDownloaded(context: Context, version: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        NOTIFY_CHANNEL,
                        context.getString(R.string.update_channel_name),
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(context, NOTIFY_ID, intent, flags)
            val notification = NotificationCompat.Builder(context, NOTIFY_CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.update_downloaded_title))
                .setContentText(context.getString(R.string.update_downloaded_text, "v$version"))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            NotificationManagerCompat.from(context).notify(NOTIFY_ID, notification)
            DiagLog.add(context, TAG, "后台下载完成，已发通知提示安装 v$version")
        } catch (e: Exception) {
            DiagLog.add(context, TAG, "发送更新通知失败：${e.javaClass.simpleName}")
        }
    }

    // ------------------------------------------------------------------ progress dialog

    private fun showProgress(activity: Activity, text: String, indeterminate: Boolean) {
        dismissProgress()
        try {
            val density = activity.resources.displayMetrics.density
            val pad = (20 * density).toInt()
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad / 2)
            }
            val tv = TextView(activity).apply {
                this.text = text
                textSize = 14f
            }
            val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                this.isIndeterminate = indeterminate
            }
            box.addView(tv)
            box.addView(
                bar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (12 * density).toInt() }
            )
            progressText = tv
            progressBar = bar
            progressDialog = AlertDialog.Builder(activity)
                .setTitle(R.string.update_progress_title)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton(R.string.update_cancel) { _, _ -> requestCancel(activity) }
                .show()
        } catch (_: Exception) {
            progressDialog = null
        }
    }

    private fun setProgress(text: String, pct: Int, indeterminate: Boolean) {
        try {
            progressText?.text = text
            progressBar?.let {
                it.isIndeterminate = indeterminate
                if (!indeterminate) it.progress = pct.coerceIn(0, 100)
            }
        } catch (_: Exception) {
        }
    }

    private fun dismissProgress() {
        try {
            progressDialog?.dismiss()
        } catch (_: Exception) {
        }
        progressDialog = null
        progressBar = null
        progressText = null
    }

    private fun requestCancel(activity: Activity) {
        cancelRequested = true
        dismissProgress()
        toast(activity, R.string.update_canceled)
    }

    // ------------------------------------------------------------------ small helpers

    private fun runOnUi(activity: Activity, block: () -> Unit) {
        try {
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) block()
            }
        } catch (_: Exception) {
        }
    }

    private fun toast(activity: Activity, resId: Int) {
        try {
            if (!activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, resId, Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
        }
    }
}
