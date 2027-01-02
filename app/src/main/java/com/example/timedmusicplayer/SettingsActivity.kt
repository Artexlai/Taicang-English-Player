package com.example.timedmusicplayer

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.timedmusicplayer.adapter.MusicFolderAdapter
import com.example.timedmusicplayer.adapter.ScheduleSlotAdapter
import com.example.timedmusicplayer.databinding.ActivitySettingsBinding
import com.example.timedmusicplayer.model.MusicFolder
import com.example.timedmusicplayer.model.ScheduleSlot
import com.example.timedmusicplayer.service.MusicService
import com.example.timedmusicplayer.util.PrefsStore
import com.example.timedmusicplayer.util.ScheduleAlarmManager
import com.example.timedmusicplayer.util.UiHelpers
import com.example.timedmusicplayer.util.UpdateChecker

/** All configuration: audio folders, weekly schedule, background reliability, about. */
class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: PrefsStore
    private var musicService: MusicService? = null
    private var isServiceBound = false

    private lateinit var folderAdapter: MusicFolderAdapter
    private lateinit var slotAdapter: ScheduleSlotAdapter

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            musicService = (service as MusicService.LocalBinder).service()
            isServiceBound = true
            musicService?.loadLibrary()
            folderAdapter.replaceAll(musicService!!.getFolders())
            refreshSummaries()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            musicService = null
            isServiceBound = false
        }
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val name = data.getStringExtra(FolderPickerActivity.EXTRA_FOLDER_NAME).orEmpty()
        val path = data.getStringExtra(FolderPickerActivity.EXTRA_FOLDER_PATH).orEmpty()
        val treeUri = data.getStringExtra(FolderPickerActivity.EXTRA_TREE_URI).orEmpty()
        val sourceType = data.getStringExtra(FolderPickerActivity.EXTRA_SOURCE_TYPE)
            ?: MusicFolder.SAF
        val folder = MusicFolder(
            displayName = name.ifEmpty { "音频目录" },
            treeUri = treeUri,
            sourceType = sourceType,
            filePath = path
        )
        addFolder(folder)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        prefs = PrefsStore(this)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        setupAdapters()
        setupUI()
        restoreState()
        bindMusicService()
    }

    private fun setupAdapters() {
        folderAdapter = MusicFolderAdapter { folder ->
            musicService?.removeMusicFolder(folder)
            folderAdapter.delete(folder)
            refreshSummaries()
            Toast.makeText(this, R.string.folder_deleted, Toast.LENGTH_SHORT).show()
        }
        slotAdapter = ScheduleSlotAdapter(
            onToggle = { slot, enabled ->
                val slots = prefs.readSlots().map {
                    if (it.id == slot.id) it.copy(enabled = enabled) else it
                }
                prefs.writeSlots(slots)
                ScheduleAlarmManager.rescheduleAll(this)
                refreshScheduleSummary()
            },
            onEdit = { slot ->
                UiHelpers.showSlotDialog(this, prefs, slot) { refreshScheduleSummary() }
            },
            onDelete = { slot ->
                val slots = prefs.readSlots().filter { it.id != slot.id }
                prefs.writeSlots(slots)
                ScheduleAlarmManager.rescheduleAll(this)
                refreshScheduleSummary()
                Toast.makeText(this, R.string.slot_deleted, Toast.LENGTH_SHORT).show()
            }
        )
        binding.rvMusicFolders.apply {
            layoutManager = LinearLayoutManager(this@SettingsActivity)
            adapter = folderAdapter
            isNestedScrollingEnabled = false
        }
        binding.rvScheduleSlots.apply {
            layoutManager = LinearLayoutManager(this@SettingsActivity)
            adapter = slotAdapter
            isNestedScrollingEnabled = false
        }
    }

    private fun setupUI() {
        binding.apply {
            btnAddFolder.setOnClickListener {
                folderPickerLauncher.launch(Intent(this@SettingsActivity, FolderPickerActivity::class.java))
            }
            btnRescan.setOnClickListener {
                val count = musicService?.rescanFolders() ?: 0
                refreshSummaries()
                Toast.makeText(this@SettingsActivity, getString(R.string.track_count_format, count), Toast.LENGTH_SHORT).show()
            }
            switchScheduleEnabled.setOnCheckedChangeListener { _, isChecked ->
                prefs.scheduleEnabled = isChecked
                ScheduleAlarmManager.rescheduleAll(this@SettingsActivity)
                if (isChecked) ScheduleAlarmManager.syncPlayback(this@SettingsActivity, allowPause = false)
                ScheduleAlarmManager.syncGuard(this@SettingsActivity)
                refreshScheduleSummary()
            }
            btnAddSlot.setOnClickListener {
                UiHelpers.showSlotDialog(this@SettingsActivity, prefs, null) { refreshScheduleSummary() }
            }
            btnPermissionGuide.setOnClickListener { UiHelpers.showPermissionGuide(this@SettingsActivity) }
            switchGuard.setOnCheckedChangeListener { _, isChecked ->
                prefs.guardEnabled = isChecked
                ScheduleAlarmManager.syncGuard(this@SettingsActivity)
            }
            btnGainMinus.setOnClickListener { adjustGain(-1) }
            btnGainPlus.setOnClickListener { adjustGain(1) }
            btnVisitBlog.setOnClickListener { UiHelpers.openBlog(this@SettingsActivity) }
            btnCheckUpdate.setOnClickListener { UpdateChecker.checkManually(this@SettingsActivity) }
        }
    }

    private fun adjustGain(delta: Int) {
        val next = (prefs.gainDb + delta).coerceIn(0, 6)
        prefs.gainDb = next
        musicService?.setGainDb(next)
        if (musicService == null && MusicService.isRunning) {
            startService(Intent(this, MusicService::class.java).apply {
                action = MusicService.ACTION_GAIN_SYNC
            })
        }
        renderGain()
    }

    private fun renderGain() {
        val db = prefs.gainDb
        binding.tvGainValue.text = if (db == 0) {
            getString(R.string.gain_off_label)
        } else getString(R.string.gain_value_format, db)
        binding.btnGainMinus.isEnabled = db > 0
        binding.btnGainPlus.isEnabled = db < 6
    }

    private fun restoreState() {
        binding.btnCheckUpdate.text = getString(R.string.check_update_fmt, "v" + BuildConfig.VERSION_NAME)
        binding.switchScheduleEnabled.isChecked = prefs.scheduleEnabled
        binding.switchGuard.isChecked = prefs.guardEnabled
        renderGain()
        folderAdapter.replaceAll(prefs.readFolders())
        slotAdapter.submitList(prefs.readSlots())
        refreshSummaries()
    }

    private fun addFolder(folder: MusicFolder) {
        val service = musicService
        val added = service?.addMusicFolder(folder) ?: 0
        if (added > 0 || service == null) {
            folderAdapter.append(folder)
            if (service == null) {
                val current = prefs.readFolders().toMutableList()
                if (current.none { it.treeUri == folder.treeUri && it.filePath == folder.filePath }) {
                    current.add(folder)
                    prefs.writeFolders(current)
                    prefs.clearTrackCache()
                }
            }
            refreshSummaries()
            Toast.makeText(
                this,
                getString(R.string.folder_added, folder.displayName, added),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(this, R.string.folder_already_added, Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshSummaries() {
        val count = musicService?.getTrackCount()
            ?: prefs.readTrackCache(prefs.readFolders().joinToString("|") { "${it.treeUri}:${it.filePath}" })?.size
            ?: 0
        binding.tvTrackCount.text = if (count > 0) {
            getString(R.string.track_count_format, count)
        } else {
            getString(R.string.track_count_empty)
        }
        refreshScheduleSummary()
    }

    private fun refreshScheduleSummary() {
        val slots = prefs.readSlots()
        val enabledCount = slots.count { it.enabled }
        binding.tvScheduleSummary.text = when {
            !prefs.scheduleEnabled -> getString(R.string.schedule_disabled_hint)
            slots.isEmpty() -> getString(R.string.schedule_none)
            else -> getString(R.string.schedule_summary_format, enabledCount)
        }
        slotAdapter.submitList(slots)
    }

    private fun bindMusicService() {
        if (isServiceBound) return
        Intent(this, MusicService::class.java).also { intent ->
            bindService(intent, serviceConnection, BIND_AUTO_CREATE)
        }
    }

    override fun onResume() {
        super.onResume()
        UpdateChecker.resumePending(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        UpdateChecker.resumePending(this)
    }

    override fun onDestroy() {
        if (isServiceBound) {
            unbindService(serviceConnection)
            isServiceBound = false
        }
        super.onDestroy()
    }
}
