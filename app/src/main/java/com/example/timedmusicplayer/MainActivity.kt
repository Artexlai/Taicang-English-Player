package com.example.timedmusicplayer

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.example.timedmusicplayer.databinding.ActivityMainBinding
import com.example.timedmusicplayer.service.MusicService
import com.example.timedmusicplayer.util.PrefsStore
import com.example.timedmusicplayer.util.ScheduleAlarmManager
import com.example.timedmusicplayer.util.UiHelpers
import com.example.timedmusicplayer.util.UpdateChecker

/** Main player screen with adaptive cover, playback controls and compact schedule summary. */
class MainActivity : AppCompatActivity() {

    private lateinit var ui: ActivityMainBinding
    private lateinit var store: PrefsStore
    private var service: MusicService? = null
    private var bound = false
    private var draggingSeek = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as MusicService.LocalBinder).service()
            bound = true
            service?.statusListener = { state -> runOnUiThread { render(state) } }
            service?.loadLibrary()
            service?.getStatus()?.let { render(it) }
            refreshSummary()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service?.statusListener = null
            service = null
            bound = false
        }
    }

    private val askNotifications = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* reflected in the permission checklist */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityMainBinding.inflate(layoutInflater)
        store = PrefsStore(this)
        setContentView(ui.root)
        ui.tvVersionBadge.text = "v" + BuildConfig.VERSION_NAME

        wireControls()
        UpdateChecker.checkIfEnabled(this)
        askNotificationPermission()
        // Repair alarms dropped by the system and resume playback if a window is active.
        ScheduleAlarmManager.rescheduleAll(this)
        ScheduleAlarmManager.syncPlayback(this, allowPause = false)
        ScheduleAlarmManager.syncGuard(this)
        bindService(Intent(this, MusicService::class.java), connection, BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        service?.getStatus()?.let { render(it) }
        refreshSummary()
        fitCover()
        UpdateChecker.resumePending(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        UpdateChecker.resumePending(this)
    }

    private fun fitCover() {
        ui.coverWrap.post {
            val w = ui.coverWrap.width
            val h = ui.coverWrap.height
            if (w <= 0 || h <= 0) return@post
            val density = resources.displayMetrics.density
            val side = minOf(w, h - (4 * density).toInt(), (340 * density).toInt())
                .coerceAtLeast((116 * density).toInt())
            val lp = ui.coverCard.layoutParams
            if (lp.width != side || lp.height != side) {
                lp.width = side
                lp.height = side
                ui.coverCard.layoutParams = lp
                ui.coverCard.radius = side * 0.11f
                val pad = (side * 0.04f).toInt()
                ui.ivCover.setPadding(pad, pad, pad, pad)
                val badgeMargin = (side * 0.065f).toInt()
                val blp = ui.tvVersionBadge.layoutParams as FrameLayout.LayoutParams
                blp.marginEnd = badgeMargin
                blp.rightMargin = badgeMargin
                blp.bottomMargin = badgeMargin
                ui.tvVersionBadge.layoutParams = blp
                ui.tvVersionBadge.textSize = (side / density * 0.068f).coerceIn(9f, 12f)
            }
        }
    }

    private fun wireControls() {
        ui.apply {
            btnPlayPause.setOnClickListener {
                val s = service ?: return@setOnClickListener
                if (s.isPlaying) s.pause() else s.resume()
            }
            btnPrev.setOnClickListener { service?.skipToPrevious() }
            btnNext.setOnClickListener { service?.skipToNext() }
            btnPlayMode.setOnClickListener {
                val next = ((service?.getPlayMode() ?: store.playMode) + 1) % 3
                if (service != null) service!!.setPlayMode(next) else store.playMode = next
                showMode(next)
                Toast.makeText(
                    this@MainActivity,
                    getString(
                        when (next) {
                            MusicService.MODE_REPEAT_ONE -> R.string.play_mode_repeat_one
                            MusicService.MODE_SHUFFLE -> R.string.play_mode_shuffle
                            else -> R.string.play_mode_sequential
                        }
                    ),
                    Toast.LENGTH_SHORT
                ).show()
            }
            seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar?) { draggingSeek = true }
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) tvCurrentTime.text = MusicService.formatSeconds(progress.toLong())
                }
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    draggingSeek = false
                    bar?.let { service?.seekTo(it.progress * 1000L) }
                }
            })
            btnPlaylist.setOnClickListener { UiHelpers.showPlaylistDialog(this@MainActivity, service) }
            btnStats.setOnClickListener { startActivity(Intent(this@MainActivity, StatsActivity::class.java)) }
            btnSettings.setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
            btnScheduleQuick.setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
            btnVisitBlog.setOnClickListener { UiHelpers.openBlog(this@MainActivity) }
        }
    }

    private fun showMode(mode: Int) {
        val (icon, label, emphasis) = when (mode) {
            MusicService.MODE_REPEAT_ONE -> Triple(R.drawable.ic_repeat_one, R.string.play_mode_repeat_one, true)
            MusicService.MODE_SHUFFLE -> Triple(R.drawable.ic_shuffle, R.string.play_mode_shuffle, true)
            else -> Triple(R.drawable.ic_order, R.string.play_mode_sequential, false)
        }
        ui.ivPlayMode.setImageResource(icon)
        ui.tvPlayMode.setText(label)
        val color = ContextCompat.getColor(this, if (emphasis) R.color.cinnabar else R.color.ink_soft)
        ImageViewCompat.setImageTintList(ui.ivPlayMode, ColorStateList.valueOf(color))
        ui.tvPlayMode.setTextColor(color)
        ui.btnPlayMode.background = if (emphasis) {
            ContextCompat.getDrawable(this, R.drawable.shuffle_active_bg)
        } else null
        ui.btnPlayMode.contentDescription = getString(label)
    }

    private fun render(state: MusicService.ServiceStatus) {
        showMode(state.playMode)
        val hasLibrary = state.totalCount > 0
        val title = state.currentTitle
        val shortTitle = title.substringAfterLast("/")
        ui.tvSongTitle.text = when {
            shortTitle.isNotEmpty() -> shortTitle
            hasLibrary -> getString(R.string.track_count_format, state.totalCount)
            else -> getString(R.string.playback_status_idle)
        }
        val folder = title.substringBeforeLast("/").takeIf { title.contains("/") }.orEmpty()
        val counter = when {
            hasLibrary && state.currentIndex >= 0 ->
                getString(R.string.playback_status_format, state.currentIndex + 1, state.totalCount)
            hasLibrary -> getString(R.string.track_count_format, state.totalCount)
            else -> getString(R.string.track_count_empty)
        }
        ui.tvSongSub.text = if (folder.isNotEmpty()) "$folder · $counter" else counter

        ui.ivPlayPause.setImageResource(
            if (state.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        )
        ui.ivPlayPause.contentDescription = getString(
            if (state.isPlaying) R.string.action_pause else R.string.action_play
        )
        ui.tvCurrentTime.text = MusicService.formatMs(state.currentPositionMs)
        ui.tvTotalTime.text = MusicService.formatMs(state.durationMs)
        val seconds = (state.durationMs / 1000L).toInt()
        if (seconds > 0) {
            ui.seekBar.max = seconds
            if (!draggingSeek) {
                ui.seekBar.progress = (state.currentPositionMs / 1000L).toInt().coerceIn(0, seconds)
            }
        }
    }

    private fun refreshSummary() {
        showMode(service?.getPlayMode() ?: store.playMode)
        val tracks = service?.getTrackCount() ?: 0
        val windows = if (store.scheduleEnabled) store.readSlots().count { it.enabled } else 0
        ui.tvScheduleQuick.text = if (windows > 0) {
            getString(R.string.schedule_quick_active, windows, tracks)
        } else getString(R.string.schedule_quick_off)
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onDestroy() {
        service?.statusListener = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }
}
