package com.example.timedmusicplayer.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.ShuffleOrder
import com.example.timedmusicplayer.MainActivity
import com.example.timedmusicplayer.R
import com.example.timedmusicplayer.audio.AudioGainProcessor
import com.example.timedmusicplayer.model.MusicFolder
import com.example.timedmusicplayer.model.TrackItem
import com.example.timedmusicplayer.util.AudioFormats
import com.example.timedmusicplayer.util.DiagLog
import com.example.timedmusicplayer.util.ListenState
import com.example.timedmusicplayer.util.NaturalOrderComparator
import com.example.timedmusicplayer.util.PrefsStore
import com.example.timedmusicplayer.util.ScheduleAlarmManager
import com.example.timedmusicplayer.util.StatsStore
import java.io.File
import kotlin.random.Random

/**
 * Foreground audio playback service.
 * A single Media3 ExoPlayer instance owns the queue; this service owns the
 * persistent notification, wake lock, breakpoint saving and alarm recovery.
 */
class MusicService : Service() {

    private val localBinder = LocalBinder()
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var store: PrefsStore
    private lateinit var statsStore: StatsStore

    private var exo: ExoPlayer? = null
    private var exoListener: Player.Listener? = null
    private var gainProcessor: AudioGainProcessor? = null
    private var audioWakeLock: PowerManager.WakeLock? = null
    private var foregroundActive = false

    private val folderList = mutableListOf<MusicFolder>()
    private val trackList = mutableListOf<TrackItem>()
    private val deadTracks = mutableSetOf<String>()

    private var activeIndex = -1
    private var seekGuard = false
    private var errorIndex = -1
    private var errorAttempts = 0
    private var consecutiveErrors = 0

    private var tickTask: Runnable? = null
    private var checkpointTask: Runnable? = null

    private var statsLastWallMs = 0L
    private var statsLastFolderKey = ""
    private var statsLastFolderPlayMs = 0L
    private var lastTrackPosMs = -1L

    /** True while the user or a schedule intends audio to be playing. */
    private var playbackWanted = false

    /** Set right before onDestroy so stopPlayback() does not re-promote the dying service. */
    private var destroying = false

    var isPlaying: Boolean = false
        private set

    var statusListener: ((ServiceStatus) -> Unit)? = null

    data class ServiceStatus(
        val isPlaying: Boolean,
        val currentPositionMs: Long,
        val durationMs: Long,
        val currentIndex: Int,
        val totalCount: Int,
        val currentTitle: String,
        val playMode: Int = 0
    )

    inner class LocalBinder : Binder() {
        fun service(): MusicService = this@MusicService
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        store = PrefsStore(this)
        statsStore = StatsStore(this)
        setupNotificationChannel()
        loadLibrary()
        ScheduleAlarmManager.rescheduleAll(this)
        ScheduleAlarmManager.ensurePeriodicJob(this)
        Log.d(TAG, "Service started with ${trackList.size} tracks")
    }

    override fun onBind(intent: Intent): IBinder = localBinder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        DiagLog.add(this, "服务", "收到指令：${actionName(action)}")
        if (action == ACTION_WINDOW_PAUSE) {
            // Scheduled end of a window. Call startForeground once so a service started
            // with startForegroundService() always honours the FGS contract, then close
            // it (or fall back to the guard notification) when nothing is playing.
            promoteToForeground()
            if (isPlaying || playbackWanted) {
                pause(userInitiated = false)
            } else {
                settleIdle()
            }
            return if (shouldGuard()) START_STICKY else START_NOT_STICKY
        }
        promoteToForeground()
        when (action) {
            ACTION_PLAY -> startPlayback(intent?.getBooleanExtra(EXTRA_RESET, false) == true)
            ACTION_PLAY_FROM_START -> startPlayback(true)
            ACTION_WINDOW_START -> when {
                isPlaying -> broadcastStatus()
                isManuallyPaused() -> {
                    DiagLog.add(this, "定时", "当前时段此前已手动暂停，跳过本次自动开始")
                    settleIdle()
                }
                else -> startPlayback(resetPosition = false, fromSchedule = true)
            }
            ACTION_TOGGLE -> if (isPlaying) pause() else resume()
            ACTION_PAUSE -> pause()
            ACTION_RESUME -> resume()
            ACTION_NEXT -> skipToNext()
            ACTION_PREV -> skipToPrevious()
            ACTION_SELECT -> jumpTo(intent?.getIntExtra(EXTRA_INDEX, -1) ?: -1)
            ACTION_SEEK -> seekTo(intent?.getLongExtra(EXTRA_POSITION, 0L) ?: 0L)
            ACTION_STOP -> stopPlayback(stopService = true, userInitiated = true)
            ACTION_GUARD_SYNC -> {
                if (shouldGuard()) {
                    refreshNotification()
                } else if (!isPlaying) {
                    settleIdle()
                }
            }
            ACTION_GAIN_SYNC -> gainProcessor?.setGainDb(store.gainDb)
            else -> {
                ScheduleAlarmManager.rescheduleAll(this)
                // START_STICKY restart after a process kill: resume only when a window is
                // active and the user has not manually paused inside this window.
                when {
                    isPlaying -> Unit
                    !isManuallyPaused() && ScheduleAlarmManager.inActiveWindow(this) ->
                        startPlayback(resetPosition = false, fromSchedule = true)
                    else -> settleIdle()
                }
            }
        }
        return START_STICKY
    }

    fun getFolders(): List<MusicFolder> = folderList.toList()
    fun getTracks(): List<TrackItem> = trackList.toList()
    fun getTrackCount(): Int = trackList.size
    fun getPlayMode(): Int = store.playMode
    fun getStatus(): ServiceStatus = currentStatus()

    fun setPlayMode(mode: Int) {
        store.playMode = mode
        exo?.let { p ->
            p.repeatMode = if (mode == MODE_REPEAT_ONE) Player.REPEAT_MODE_ONE
            else Player.REPEAT_MODE_ALL
            val randomize = mode == MODE_SHUFFLE && trackList.size > 1
            p.setShuffleModeEnabled(randomize)
            if (randomize) {
                p.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(trackList.size, Random.nextLong()))
            }
        }
        broadcastStatus()
    }

    fun getCurrentTrackIndex(): Int {
        val p = exo
        return if (isPlaying && p != null && p.mediaItemCount > 0) p.currentMediaItemIndex else activeIndex
    }

    fun loadLibrary(forceRescan: Boolean = false) {
        if (isPlaying && !forceRescan) return
        folderList.clear()
        folderList.addAll(store.readFolders())
        val fingerprint = folderList.joinToString("|") { "${it.treeUri}:${it.filePath}" }
        val cached = if (forceRescan) null else store.readTrackCache(fingerprint)
        if (cached != null) {
            trackList.clear()
            trackList.addAll(cached.filter { it.filePath.isNotEmpty() || it.uri != null })
        } else {
            val mediaPaths = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) mediaIndex() else emptyMap()
            trackList.clear()
            folderList.forEach { trackList.addAll(collectTracks(it, mediaPaths)) }
            trackList.sortWith(FOLDER_PATH_ORDER)
            store.writeTrackCache(fingerprint, trackList)
        }
        deadTracks.clear()
        deadTracks.addAll(store.brokenTrackKeys)
        activeIndex = if (trackList.isEmpty()) -1 else store.lastTrackIndex.coerceIn(0, trackList.lastIndex)
        if (trackList.isNotEmpty() && exo != null && !isPlaying) {
            prepareQueue(activeIndex, resumePosition(), autoPlay = false)
        }
        broadcastStatus()
    }

    fun rescanFolders(): Int {
        store.clearTrackCache()
        store.brokenTrackKeys = emptySet()
        deadTracks.clear()
        loadLibrary(forceRescan = true)
        return trackList.size
    }

    fun addMusicFolder(folder: MusicFolder): Int {
        if (folderList.any { it.treeUri == folder.treeUri && it.filePath == folder.filePath }) return 0
        val mediaPaths = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) mediaIndex() else emptyMap()
        val found = collectTracks(folder, mediaPaths)
        if (found.isEmpty()) return 0
        folderList.add(folder)
        store.writeFolders(folderList)
        store.clearTrackCache()
        loadLibrary(forceRescan = true)
        return found.size
    }

    fun removeMusicFolder(folder: MusicFolder) {
        if (folderList.none { it.treeUri == folder.treeUri && it.filePath == folder.filePath }) return
        if (isPlaying) stopPlayback(stopService = false)
        folderList.removeAll { it.treeUri == folder.treeUri && it.filePath == folder.filePath }
        store.writeFolders(folderList)
        store.clearTrackCache()
        store.writePosition(0, 0L, "")
        loadLibrary(forceRescan = true)
    }

    private fun mediaIndex(): Map<String, Uri> {
        val result = HashMap<String, Uri>()
        try {
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DATA),
                null, null, null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                while (cursor.moveToNext()) {
                    val path = cursor.getString(dataCol) ?: continue
                    result[path] = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cursor.getLong(idCol)
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore lookup failed: ${e.message}")
        }
        return result
    }

    private fun collectTracks(folder: MusicFolder, mediaPaths: Map<String, Uri>): List<TrackItem> {
        val folderKey = folder.treeUri.ifEmpty { folder.filePath }
        val folderName = folder.displayName
        return if (folder.isFilesystem) {
            val root = File(folder.filePath.ifEmpty { folder.treeUri.removePrefix("file://") })
            if (!root.exists() || !root.isDirectory) emptyList()
            else {
                val result = mutableListOf<TrackItem>()
                walkDirectory(root, "", result, mediaPaths, folderKey, folderName)
                result
            }
        } else {
            try {
                val root = DocumentFile.fromTreeUri(this, Uri.parse(folder.treeUri))
                    ?: return emptyList()
                if (!root.exists() || !root.isDirectory) return emptyList()
                val result = mutableListOf<TrackItem>()
                walkDocumentTree(root, "", result, folderKey, folderName)
                result
            } catch (e: Exception) {
                Log.e(TAG, "SAF folder inaccessible: ${folder.treeUri}", e)
                emptyList()
            }
        }
    }

    private fun walkDirectory(
        dir: File,
        relativePrefix: String,
        output: MutableList<TrackItem>,
        mediaPaths: Map<String, Uri>,
        folderKey: String,
        folderName: String
    ) {
        val entries = try { dir.listFiles() } catch (_: Exception) { null } ?: return
        for (entry in entries) {
            try {
                val rel = if (relativePrefix.isEmpty()) entry.name else "$relativePrefix/${entry.name}"
                if (entry.isDirectory) {
                    walkDirectory(entry, rel, output, mediaPaths, folderKey, folderName)
                } else if (entry.length() > 0L && AudioFormats.looksLikeAudio("audio/x-local", entry.name)) {
                    val path = entry.absolutePath
                    val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        mediaPaths[path] ?: Uri.fromFile(entry)
                    } else Uri.fromFile(entry)
                    output.add(
                        TrackItem(
                            uri = uri,
                            sortKey = rel.lowercase(),
                            displayName = rel,
                            filePath = path,
                            folderKey = folderKey,
                            folderName = folderName
                        )
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Skip ${entry.name}: ${e.message}")
            }
        }
    }

    private fun walkDocumentTree(
        dir: DocumentFile,
        relativePrefix: String,
        output: MutableList<TrackItem>,
        folderKey: String,
        folderName: String
    ) {
        val children = try { dir.listFiles() } catch (e: Exception) {
            Log.w(TAG, "Cannot list ${dir.name}: ${e.message}")
            return
        }
        for (child in children) {
            val name = child.name ?: continue
            val rel = if (relativePrefix.isEmpty()) name else "$relativePrefix/$name"
            try {
                if (child.isDirectory) {
                    walkDocumentTree(child, rel, output, folderKey, folderName)
                } else if (child.length() != 0L && AudioFormats.looksLikeAudio(child.type, name)) {
                    output.add(
                        TrackItem(
                            uri = child.uri,
                            sortKey = rel.lowercase(),
                            displayName = rel,
                            folderKey = folderKey,
                            folderName = folderName
                        )
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Skip unreadable $rel: ${e.message}")
            }
        }
    }

    private fun obtainPlayer(): ExoPlayer {
        exo?.let { return it }
        val attrs = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()
        val gain = AudioGainProcessor().apply { setGainDb(store.gainDb) }
        gainProcessor = gain
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(gain))
                .setAudioOffloadSupportProvider { _, _ -> AudioOffloadSupport.DEFAULT_UNSUPPORTED }
                .build()
        }
        val p = ExoPlayer.Builder(this, renderersFactory)
            .setAudioAttributes(attrs, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NONE)
            .build()
        p.repeatMode = Player.REPEAT_MODE_ALL
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    consecutiveErrors = 0
                    errorIndex = -1
                    errorAttempts = 0
                    if (seekGuard) {
                        seekGuard = false
                        val duration = p.duration
                        if (duration != C.TIME_UNSET && duration > 3000L &&
                            p.currentPosition > duration - 1500L
                        ) {
                            p.seekTo(maxOf(0L, duration - 1500L))
                        }
                    }
                    activeIndex = p.currentMediaItemIndex
                    persistPosition()
                }
                broadcastStatus()
                refreshNotification()
            }

            override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) {
                if (!ready && isPlaying) flushStats(false)
                isPlaying = ready
                if (!ready && (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
                ) {
                    playbackWanted = false
                }
                if (ready) {
                    holdWakeLock()
                    flushStats(countFolderStart = true)
                } else {
                    statsLastWallMs = 0L
                    dropWakeLock()
                    persistPosition()
                }
                broadcastStatus()
                refreshNotification()
            }

            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                if (isPlaying) flushStats(false)
                activeIndex = p.currentMediaItemIndex
                errorIndex = -1
                errorAttempts = 0
                persistPosition()
                if (isPlaying) flushStats(countFolderStart = true)
                broadcastStatus()
                refreshNotification()
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "Decoder error: ${error.errorCodeName}", error)
                recoverFromError(p, error)
            }
        }
        p.addListener(listener)
        exoListener = listener
        exo = p
        return p
    }

    private fun prepareQueue(startIndex: Int, startPositionMs: Long, autoPlay: Boolean) {
        if (trackList.isEmpty()) return
        val p = obtainPlayer()
        val items = trackList.map { MediaItem.fromUri(it.uri ?: Uri.fromFile(File(it.filePath))) }
        val safeIndex = startIndex.coerceIn(0, items.lastIndex)
        p.setMediaItems(items, safeIndex, startPositionMs.coerceAtLeast(0L))
        val mode = store.playMode
        p.repeatMode = if (mode == MODE_REPEAT_ONE) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_ALL
        val shuffled = mode == MODE_SHUFFLE && items.size > 1
        p.setShuffleModeEnabled(shuffled)
        if (shuffled) {
            p.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(items.size, Random.nextLong()))
        }
        p.prepare()
        p.playWhenReady = autoPlay
        activeIndex = safeIndex
        broadcastStatus()
        refreshNotification()
    }

    private fun resumeAtIndex(p: ExoPlayer, index: Int, positionMs: Long) {
        if (trackList.isEmpty()) return
        try {
            val safe = index.coerceIn(0, trackList.lastIndex)
            activeIndex = safe
            p.prepare()
            p.seekTo(safe, positionMs.coerceAtLeast(0L))
            p.playWhenReady = true
            isPlaying = true
            holdWakeLock()
            startTimers()
            flushStats(countFolderStart = true)
            broadcastStatus()
            refreshNotification()
        } catch (e: Exception) {
            Log.e(TAG, "resumeAtIndex failed: ${e.message}")
        }
    }

    private fun recoverFromError(p: ExoPlayer, error: PlaybackException) {
        if (exo !== p || trackList.isEmpty() || !playbackWanted) return
        val index = p.currentMediaItemIndex.coerceIn(0, trackList.lastIndex)
        val track = trackList[index]
        val key = track.key()

        if (errorIndex != index || errorAttempts < 1) {
            errorIndex = index
            errorAttempts = if (errorIndex == index) errorAttempts + 1 else 1
            uiHandler.postDelayed({
                if (exo === p && playbackWanted) resumeAtIndex(p, index, 0L)
            }, 350L)
            return
        }

        if (key.isNotEmpty()) {
            deadTracks.add(key)
            store.markBroken(key)
        }
        consecutiveErrors++
        val why = when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> "文件无法读取或已损坏"
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED -> "当前设备不支持此音频编码"
            else -> "解码失败"
        }
        uiHandler.post {
            Toast.makeText(this, getString(R.string.track_unplayable, track.displayName, why), Toast.LENGTH_LONG).show()
        }
        if (consecutiveErrors >= MAX_ERRORS) {
            uiHandler.post {
                Toast.makeText(this, R.string.too_many_failures, Toast.LENGTH_LONG).show()
                pause(userInitiated = false)
            }
            return
        }
        errorIndex = -1
        errorAttempts = 0
        val next = if (store.playMode != MODE_SHUFFLE || trackList.size < 2) {
            (index + 1) % trackList.size
        } else {
            (index + 1 + Random.nextInt(trackList.size - 1)) % trackList.size
        }
        uiHandler.postDelayed({
            if (exo === p && playbackWanted) resumeAtIndex(p, next, 0L)
        }, 400L)
    }

    fun startPlayback(resetPosition: Boolean = false, fromSchedule: Boolean = false) {
        if (!fromSchedule) store.manualPauseUntilMs = 0L
        if (trackList.isEmpty()) {
            loadLibrary()
            if (trackList.isEmpty()) {
                DiagLog.add(this, "播放", "音频目录为空，无法开始播放")
                broadcastStatus()
                return
            }
        }
        promoteToForeground()
        DiagLog.add(this, "播放", if (fromSchedule) "定时开始播放" else "手动开始播放")
        val startAt = if (resetPosition) 0 else store.lastTrackIndex.coerceIn(0, trackList.lastIndex)
        val offset = if (resetPosition) 0L else resumePosition()
        playbackWanted = true
        isPlaying = true
        consecutiveErrors = 0
        errorIndex = -1
        errorAttempts = 0
        seekGuard = !resetPosition
        prepareQueue(startAt, offset, autoPlay = true)
        holdWakeLock()
        startTimers()
    }

    fun jumpTo(index: Int) {
        if (index < 0 || index >= trackList.size) return
        promoteToForeground()
        store.manualPauseUntilMs = 0L
        playbackWanted = true
        isPlaying = true
        consecutiveErrors = 0
        errorIndex = -1
        errorAttempts = 0
        seekGuard = false
        activeIndex = index
        val p = obtainPlayer()
        if (p.mediaItemCount != trackList.size) {
            prepareQueue(index, 0L, autoPlay = true)
        } else {
            p.seekTo(index, 0L)
            p.playWhenReady = true
        }
        holdWakeLock()
        startTimers()
        persistPosition()
    }

    fun skipToNext() = moveTrack(1)
    fun skipToPrevious() = moveTrack(-1)

    private fun moveTrack(delta: Int) {
        if (trackList.isEmpty()) return
        promoteToForeground()
        store.manualPauseUntilMs = 0L
        playbackWanted = true
        isPlaying = true
        consecutiveErrors = 0
        errorIndex = -1
        errorAttempts = 0
        seekGuard = false
        val p = obtainPlayer()
        if (p.mediaItemCount != trackList.size) {
            val base = activeIndex.coerceAtLeast(0)
            prepareQueue((base + delta + trackList.size * 2) % trackList.size, 0L, autoPlay = true)
        } else if (store.playMode == MODE_SHUFFLE && trackList.size > 1) {
            if (delta > 0) p.seekToNextMediaItem() else p.seekToPreviousMediaItem()
            p.playWhenReady = true
            activeIndex = p.currentMediaItemIndex
        } else {
            val base = activeIndex.coerceAtLeast(0)
            val target = (base + delta + trackList.size * 2) % trackList.size
            activeIndex = target
            p.seekTo(target, 0L)
            p.playWhenReady = true
        }
        holdWakeLock()
        startTimers()
        persistPosition()
    }

    fun seekTo(positionMs: Long) {
        val p = exo ?: return
        val duration = try { p.duration } catch (_: Exception) { C.TIME_UNSET }
        val upper = if (duration != C.TIME_UNSET) maxOf(0L, duration - 500L) else positionMs
        val target = positionMs.coerceIn(0L, upper)
        p.seekTo(target)
        persistPosition(target)
        refreshNotification()
        broadcastStatus()
    }

    fun pause(userInitiated: Boolean = true) {
        flushStats(false)
        if (userInitiated) markManualPause()
        playbackWanted = false
        exo?.playWhenReady = false
        isPlaying = false
        statsLastWallMs = 0L
        persistPosition()
        dropWakeLock()
        stopTimers()
        refreshNotification()
        broadcastStatus()
    }

    fun resume() {
        val p = exo
        if (p == null || p.mediaItemCount == 0 || trackList.isEmpty()) {
            startPlayback(false)
            return
        }
        promoteToForeground()
        store.manualPauseUntilMs = 0L
        playbackWanted = true
        isPlaying = true
        consecutiveErrors = 0
        p.playWhenReady = true
        holdWakeLock()
        startTimers()
        flushStats(countFolderStart = true)
        refreshNotification()
        broadcastStatus()
    }

    fun stopPlayback(stopService: Boolean = false, userInitiated: Boolean = false) {
        flushStats(false)
        persistPosition()
        if (userInitiated) markManualPause()
        stopTimers()
        exo?.let { p ->
            p.playWhenReady = false
            p.stop()
            p.clearMediaItems()
        }
        dropWakeLock()
        playbackWanted = false
        isPlaying = false
        statsLastWallMs = 0L
        activeIndex = -1
        consecutiveErrors = 0
        errorIndex = -1
        errorAttempts = 0
        if (shouldGuard()) {
            // Keep the guard notification alive instead of dropping the service.
            promoteToForeground()
            refreshNotification()
        } else {
            if (foregroundActive) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundActive = false
            }
            if (stopService) stopSelf()
        }
        broadcastStatus()
    }

    private fun isManuallyPaused(): Boolean =
        store.manualPauseUntilMs > System.currentTimeMillis()

    /** Remembers a deliberate user pause/stop until the current window ends. */
    private fun markManualPause() {
        store.manualPauseUntilMs = ScheduleAlarmManager.activeWindowEndAt(this) ?: 0L
    }

    /** Drops the foreground notification and stops the service when nothing is playing. */
    private fun dismissIdleService() {
        playbackWanted = false
        isPlaying = false
        if (foregroundActive) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundActive = false
        }
        stopSelf()
    }

    /** Guard mode: keep a low-priority foreground notification between windows. */
    private fun shouldGuard(): Boolean {
        if (destroying || !::store.isInitialized) return false
        if (!store.guardEnabled || !store.scheduleEnabled) return false
        return store.readSlots().any { it.enabled && it.isValid() }
    }

    /** Keeps the guard notification when guard mode applies, otherwise closes idle. */
    private fun settleIdle() {
        if (shouldGuard()) {
            playbackWanted = false
            isPlaying = false
            promoteToForeground()
            refreshNotification()
        } else {
            dismissIdleService()
        }
    }

    private fun persistPosition(explicit: Long? = null) {
        val p = exo ?: return
        val index = try { p.currentMediaItemIndex } catch (_: Exception) { -1 }
        if (index < 0 || index >= trackList.size) return
        val pos = explicit ?: try { p.currentPosition } catch (_: Exception) { 0L }
        val duration = try { p.duration } catch (_: Exception) { C.TIME_UNSET }
        store.writePosition(
            index,
            pos.coerceAtLeast(0L),
            trackList[index].key(),
            if (duration == C.TIME_UNSET) 0L else duration
        )
    }

    private fun resumePosition(): Long {
        val saved = store.lastPositionMs.coerceAtLeast(0L)
        val duration = store.lastDurationMs
        return if (duration > 3000L) saved.coerceAtMost(duration - 1500L) else saved
    }

    private fun holdWakeLock() {
        if (audioWakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            audioWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "taicang:english_audio").apply {
                setReferenceCounted(false)
            }
        }
        if (audioWakeLock?.isHeld != true) {
            try { audioWakeLock?.acquire() } catch (e: Exception) { Log.w(TAG, "WakeLock failed", e) }
        }
    }

    private fun dropWakeLock() {
        try {
            if (audioWakeLock?.isHeld == true) audioWakeLock?.release()
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock release failed", e)
        }
    }

    private fun startTimers() {
        stopTimers()
        statsLastWallMs = System.currentTimeMillis()
        tickTask = object : Runnable {
            override fun run() {
                if (isPlaying) {
                    refreshNotification()
                    broadcastStatus()
                    uiHandler.postDelayed(this, 1000L)
                }
            }
        }
        uiHandler.postDelayed(tickTask!!, 1000L)
        checkpointTask = object : Runnable {
            override fun run() {
                if (isPlaying) {
                    persistPosition()
                    flushStats(false)
                    uiHandler.postDelayed(this, 3000L)
                }
            }
        }
        uiHandler.postDelayed(checkpointTask!!, 3000L)
    }

    private fun stopTimers() {
        tickTask?.let { uiHandler.removeCallbacks(it) }
        tickTask = null
        checkpointTask?.let { uiHandler.removeCallbacks(it) }
        checkpointTask = null
    }

    private fun promoteToForeground() {
        if (foregroundActive) return
        try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundActive = true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
        }
    }

    private fun setupNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = getString(R.string.notification_channel_description) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (!isPlaying && !playbackWanted && shouldGuard()) {
            val next = ScheduleAlarmManager.nextStartAt(this)
                ?.let { ScheduleAlarmManager.formatNextStart(this, it) }
            val text = if (next != null) getString(R.string.guard_notification_text, next)
            else getString(R.string.guard_notification_idle)
            return NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.guard_notification_title))
                .setContentText(text)
                .setSmallIcon(R.mipmap.ic_launcher_foreground)
                .setContentIntent(openApp)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()
        }
        val progress = if (isPlaying) {
            getString(
                R.string.now_playing_with_progress,
                formatMs(positionNow()), formatMs(durationNow()),
                (activeIndex + 1).coerceAtLeast(1), trackList.size
            )
        } else getString(R.string.paused)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(trackList.getOrNull(activeIndex)?.displayName ?: getString(R.string.notification_title))
            .setContentText(progress)
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, getString(R.string.action_previous), controlIntent(ACTION_PREV, 2))
            .addAction(
                if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                getString(if (isPlaying) R.string.action_pause else R.string.action_play),
                controlIntent(ACTION_TOGGLE, 1)
            )
            .addAction(android.R.drawable.ic_media_next, getString(R.string.action_next), controlIntent(ACTION_NEXT, 3))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.action_stop), controlIntent(ACTION_STOP, 4))
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle().setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    private fun controlIntent(action: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code,
            Intent(this, MusicService::class.java).apply { this.action = action },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun refreshNotification() {
        if (!foregroundActive) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun currentFolder(): Pair<String, String> {
        val track = trackList.getOrNull(activeIndex)
        if (track != null) {
            if (track.folderKey.isNotEmpty()) {
                return track.folderKey to track.folderName.ifEmpty { StatsStore.DEFAULT_FOLDER_NAME }
            }
            if (track.filePath.isNotEmpty()) {
                val matched = folderList.firstOrNull { folder ->
                    folder.filePath.isNotEmpty() && track.filePath.startsWith(folder.filePath)
                }
                if (matched != null) {
                    return (matched.treeUri.ifEmpty { matched.filePath }) to
                        matched.displayName.ifEmpty { StatsStore.DEFAULT_FOLDER_NAME }
                }
            }
        }
        val first = folderList.firstOrNull()
        return if (first != null) {
            (first.treeUri.ifEmpty { first.filePath }) to
                first.displayName.ifEmpty { StatsStore.DEFAULT_FOLDER_NAME }
        } else StatsStore.DEFAULT_FOLDER_KEY to StatsStore.DEFAULT_FOLDER_NAME
    }

    /** Stable key/name for the currently selected audio file, preserved across restarts. */
    private fun currentTrackInfo(): Pair<String, String> {
        val track = trackList.getOrNull(activeIndex) ?: return "" to ""
        val identity = track.sortKey.ifEmpty { track.filePath.ifEmpty { track.uri?.toString().orEmpty() } }
        if (identity.isEmpty()) return "" to ""
        val key = "${track.folderKey}|$identity"
        return key to track.displayName.ifEmpty { identity.substringAfterLast('/') }
    }

    /**
     * Flushes elapsed real playback time and detects one *complete* playback of
     * the current file. Head-of-track state is persisted so a file finished over
     * several schedule windows (or days) still counts exactly once.
     */
    private fun flushStats(@Suppress("UNUSED_PARAMETER") countFolderStart: Boolean = false) {
        if (!::statsStore.isInitialized) return
        val now = System.currentTimeMillis()
        val (key, name) = currentFolder()
        val (trackKey, trackName) = currentTrackInfo()
        val delta = if (isPlaying && statsLastWallMs > 0L) {
            (now - statsLastWallMs).coerceIn(0L, 6000L)
        } else 0L

        var complete = false
        if (isPlaying && exo != null && trackKey.isNotEmpty()) {
            val pos = positionNow()
            val duration = durationNow()
            if (duration > 3000L) {
                val state = statsStore.listenState()
                if (state.trackKey != trackKey) {
                    val fromHead = pos <= HEAD_TOLERANCE_MS
                    statsStore.saveListenState(ListenState(trackKey, fromHead))
                    lastTrackPosMs = pos
                } else {
                    var started = state.startedFromHead
                    // Single-track loop: playback wrapped from the end back to the head.
                    if (lastTrackPosMs > duration - END_TOLERANCE_MS && pos <= HEAD_TOLERANCE_MS) {
                        started = true
                    }
                    if (started && pos >= duration - END_TOLERANCE_MS) {
                        complete = true
                        started = false
                        DiagLog.add(this, "统计", "完整播完：$trackName")
                    }
                    if (started != state.startedFromHead) {
                        statsStore.saveListenState(ListenState(trackKey, started))
                    }
                    lastTrackPosMs = pos
                }
            }
        }
        if (delta > 0L || complete) {
            statsStore.record(delta, key, name, trackKey, trackName, complete)
        }
        statsLastWallMs = if (isPlaying) now else 0L
    }

    /** Applies speaker gain immediately and persists it for future launches. */
    fun setGainDb(db: Int) {
        val safe = db.coerceIn(0, AudioGainProcessor.MAX_GAIN_DB)
        store.gainDb = safe
        gainProcessor?.setGainDb(safe)
        DiagLog.add(this, "音量", "外放增益设为 +$safe dB")
    }

    private fun positionNow(): Long = try { exo?.currentPosition ?: 0L } catch (_: Exception) { 0L }
    private fun durationNow(): Long = try {
        val d = exo?.duration ?: C.TIME_UNSET
        if (d == C.TIME_UNSET) 0L else d
    } catch (_: Exception) { 0L }

    private fun currentStatus(): ServiceStatus {
        val index = if (isPlaying) {
            try { exo?.currentMediaItemIndex?.takeIf { it >= 0 } } catch (_: Exception) { null }
        } else null
        val effectiveIndex = index ?: activeIndex
        return ServiceStatus(
            isPlaying = isPlaying,
            currentPositionMs = positionNow(),
            durationMs = durationNow(),
            currentIndex = effectiveIndex,
            totalCount = trackList.size,
            currentTitle = trackList.getOrNull(effectiveIndex)?.displayName.orEmpty(),
            playMode = store.playMode
        )
    }

    private fun broadcastStatus() {
        statusListener?.invoke(currentStatus())
    }

    private fun actionName(action: String?): String = when (action) {
        null -> "系统重启服务"
        ACTION_WINDOW_START -> "定时开始"
        ACTION_WINDOW_PAUSE -> "定时暂停"
        ACTION_GUARD_SYNC -> "守护同步"
        ACTION_GAIN_SYNC -> "音量增益同步"
        ACTION_PLAY -> "播放"
        ACTION_PLAY_FROM_START -> "从头播放"
        ACTION_STOP -> "停止"
        ACTION_TOGGLE -> "切换播放"
        ACTION_PAUSE -> "暂停"
        ACTION_RESUME -> "继续"
        ACTION_NEXT -> "下一首"
        ACTION_PREV -> "上一首"
        else -> action.substringAfterLast('.')
    }

    private fun TrackItem.key(): String = filePath.ifEmpty { uri?.toString().orEmpty() }

    override fun onDestroy() {
        destroying = true
        isRunning = false
        statusListener = null
        exoListener?.let { exo?.removeListener(it) }
        stopPlayback(stopService = false)
        exo?.release()
        exo = null
        exoListener = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TaicangMusicService"
        private const val CHANNEL_ID = "english_player_channel"
        private const val NOTIFICATION_ID = 1
        private const val MAX_ERRORS = 5
        private const val HEAD_TOLERANCE_MS = 2500L
        private const val END_TOLERANCE_MS = 3500L

        @Volatile
        var isRunning: Boolean = false
            private set

        const val MODE_SEQUENTIAL = 0
        const val MODE_REPEAT_ONE = 1
        const val MODE_SHUFFLE = 2

        const val ACTION_PLAY = "com.example.timedmusicplayer.action.START_PLAYBACK"
        const val ACTION_PLAY_FROM_START = "com.example.timedmusicplayer.action.PLAY_FROM_START"
        const val ACTION_WINDOW_START = "com.example.timedmusicplayer.action.SCHEDULE_START"
        const val ACTION_WINDOW_PAUSE = "com.example.timedmusicplayer.action.SCHEDULE_PAUSE"
        const val ACTION_TOGGLE = "com.example.timedmusicplayer.action.TOGGLE_PLAY"
        const val ACTION_PAUSE = "com.example.timedmusicplayer.action.PAUSE"
        const val ACTION_RESUME = "com.example.timedmusicplayer.action.RESUME"
        const val ACTION_NEXT = "com.example.timedmusicplayer.action.NEXT"
        const val ACTION_PREV = "com.example.timedmusicplayer.action.PREV"
        const val ACTION_SELECT = "com.example.timedmusicplayer.action.JUMP_TO"
        const val ACTION_SEEK = "com.example.timedmusicplayer.action.SEEK"
        const val ACTION_STOP = "com.example.timedmusicplayer.action.STOP"
        const val ACTION_GUARD_SYNC = "com.example.timedmusicplayer.action.GUARD_SYNC"
        const val ACTION_GAIN_SYNC = "com.example.timedmusicplayer.action.GAIN_SYNC"
        const val EXTRA_RESET = "extra_reset_position"
        const val EXTRA_INDEX = "extra_index"
        const val EXTRA_POSITION = "extra_position_ms"

        private val FOLDER_PATH_ORDER = Comparator<TrackItem> { a, b ->
            val left = a.sortKey.split("/")
            val right = b.sortKey.split("/")
            for (i in 0 until maxOf(left.size, right.size)) {
                val l = left.getOrNull(i) ?: return@Comparator -1
                val r = right.getOrNull(i) ?: return@Comparator 1
                val cmp = NaturalOrderComparator.compare(l, r)
                if (cmp != 0) return@Comparator cmp
            }
            0
        }

        fun formatMs(ms: Long): String = formatSeconds(ms / 1000L)

        fun formatSeconds(total: Long): String {
            val s = total.coerceAtLeast(0L)
            val h = s / 3600
            val m = (s % 3600) / 60
            val sec = s % 60
            return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
        }

        fun launch(context: Context, action: String, reset: Boolean = false) {
            val intent = Intent(context, MusicService::class.java).apply {
                this.action = action
                putExtra(EXTRA_RESET, reset)
            }
            ScheduleReceiver.dispatch(context, intent)
        }

        fun canScheduleExactAlarms(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            return (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
        }
    }
}
