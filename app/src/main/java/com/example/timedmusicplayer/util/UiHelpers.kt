package com.example.timedmusicplayer.util

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.graphics.Typeface
import android.os.PowerManager
import android.provider.Settings
import android.view.View.MeasureSpec
import android.widget.Button
import android.widget.CheckBox
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.timedmusicplayer.R
import com.example.timedmusicplayer.model.ScheduleSlot
import com.example.timedmusicplayer.service.MusicService
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import java.util.Calendar

object UiHelpers {
    private const val BLOG_URL = "https://blog.artex.work"

    fun openBlog(context: Context) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(BLOG_URL)))
        } catch (_: Exception) {
            Toast.makeText(context, BLOG_URL, Toast.LENGTH_LONG).show()
        }
    }

    fun showPlaylistDialog(activity: AppCompatActivity, service: MusicService?) {
        val tracks = service?.getTracks().orEmpty()
        if (tracks.isEmpty()) {
            Toast.makeText(activity, R.string.playlist_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val currentIndex = service?.getCurrentTrackIndex() ?: -1
        val adapter = object : RecyclerView.Adapter<PlaylistVH>() {
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): PlaylistVH {
                val tv = TextView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(32, 24, 32, 24)
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(parent.context, R.color.ink))
                    background = ContextCompat.getDrawable(parent.context, R.drawable.playlist_item_bg)
                }
                return PlaylistVH(tv)
            }

            override fun onBindViewHolder(holder: PlaylistVH, position: Int) {
                val item = tracks[position]
                val isCurrent = currentIndex == position
                holder.text.text = "${position + 1}. ${item.displayName}"
                if (isCurrent) {
                    holder.text.setTextColor(ContextCompat.getColor(activity, R.color.cinnabar_dark))
                }
                holder.itemView.setOnClickListener {
                    service?.jumpTo(position)
                    Toast.makeText(activity, item.displayName, Toast.LENGTH_SHORT).show()
                }
            }

            override fun getItemCount() = tracks.size
        }
        val rv = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            this.adapter = adapter
            setPadding(0, 8, 0, 8)
        }
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.playlist_title))
            .setView(rv)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private class PlaylistVH(val text: TextView) : RecyclerView.ViewHolder(text)

    fun showSlotDialog(
        activity: AppCompatActivity,
        prefs: PrefsStore,
        existing: ScheduleSlot?,
        onChanged: () -> Unit
    ) {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.select_days)
            textSize = 16f
            setPadding(0, 0, 0, 8)
        })

        val dayMap = linkedMapOf(
            Calendar.MONDAY to R.string.monday,
            Calendar.TUESDAY to R.string.tuesday,
            Calendar.WEDNESDAY to R.string.wednesday,
            Calendar.THURSDAY to R.string.thursday,
            Calendar.FRIDAY to R.string.friday,
            Calendar.SATURDAY to R.string.saturday,
            Calendar.SUNDAY to R.string.sunday
        )
        val grid = GridLayout(activity).apply { columnCount = 4 }
        val checkBoxes = mutableMapOf<Int, CheckBox>()
        dayMap.forEach { (day, labelRes) ->
            val cb = CheckBox(activity).apply {
                text = activity.getString(labelRes)
                isChecked = existing?.days?.contains(day) ?: true
            }
            checkBoxes[day] = cb
            grid.addView(cb)
        }
        container.addView(grid)

        var startHour = existing?.startHour ?: 8
        var startMinute = existing?.startMinute ?: 0
        var endHour = existing?.endHour ?: 8
        var endMinute = existing?.endMinute ?: 30

        fun timeText(h: Int, m: Int) = "%02d:%02d".format(h, m)

        val btnStart = Button(activity).apply {
            text = activity.getString(R.string.set_start_time) + ": " + timeText(startHour, startMinute)
        }
        val btnEnd = Button(activity).apply {
            text = activity.getString(R.string.set_end_time) + ": " + timeText(endHour, endMinute)
        }
        container.addView(btnStart)
        container.addView(btnEnd)

        btnStart.setOnClickListener {
            showTimePicker(activity, startHour, startMinute, R.string.start_time) { h, m ->
                startHour = h
                startMinute = m
                btnStart.text = activity.getString(R.string.set_start_time) + ": " + timeText(h, m)
            }
        }
        btnEnd.setOnClickListener {
            showTimePicker(activity, endHour, endMinute, R.string.end_time) { h, m ->
                endHour = h
                endMinute = m
                btnEnd.text = activity.getString(R.string.set_end_time) + ": " + timeText(h, m)
            }
        }

        AlertDialog.Builder(activity)
            .setTitle(if (existing == null) R.string.action_add_slot else R.string.action_edit_slot)
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
            .also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val selectedDays = checkBoxes.filter { it.value.isChecked }.keys.toSet()
                        val startTotal = startHour * 60 + startMinute
                        val endTotal = endHour * 60 + endMinute
                        if (selectedDays.isEmpty() || endTotal <= startTotal) {
                            Toast.makeText(activity, R.string.invalid_slot, Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        val current = prefs.readSlots().toMutableList()
                        val slot = ScheduleSlot(
                            id = existing?.id ?: ((current.maxOfOrNull { it.id } ?: 0L) + 1L),
                            days = selectedDays,
                            startHour = startHour,
                            startMinute = startMinute,
                            endHour = endHour,
                            endMinute = endMinute,
                            enabled = true
                        )
                        val index = current.indexOfFirst { it.id == slot.id }
                        if (index >= 0) current[index] = slot else current.add(slot)
                        prefs.writeSlots(current)
                        prefs.scheduleEnabled = true
                        ScheduleAlarmManager.rescheduleAll(activity)
                        onChanged()
                        Toast.makeText(
                            activity,
                            if (existing == null) R.string.slot_created else R.string.slot_updated,
                            Toast.LENGTH_SHORT
                        ).show()
                        dialog.dismiss()
                    }
                }
                dialog.show()
            }
    }

    private fun showTimePicker(
        activity: AppCompatActivity,
        hour: Int,
        minute: Int,
        titleRes: Int,
        onPicked: (Int, Int) -> Unit
    ) {
        val picker = MaterialTimePicker.Builder()
            .setTimeFormat(TimeFormat.CLOCK_24H)
            .setHour(hour)
            .setMinute(minute)
            .setTitleText(titleRes)
            .build()
        picker.addOnPositiveButtonClickListener { onPicked(picker.hour, picker.minute) }
        picker.show(activity.supportFragmentManager, "time_picker")
    }

    fun showPermissionGuide(activity: AppCompatActivity) {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 16)
        }
        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.permission_guide_desc)
            textSize = 14f
            setPadding(0, 0, 0, 12)
        })

        fun addItem(title: String, desc: String, ok: Boolean, okLabel: Int, action: () -> Unit) {
            val item = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 8, 0, 12)
            }
            item.addView(TextView(activity).apply {
                text = title
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            item.addView(TextView(activity).apply {
                text = desc
                textSize = 13f
                setPadding(0, 2, 0, 4)
            })
            val btn = Button(activity).apply {
                text = activity.getString(if (ok) okLabel else R.string.exact_alarm_button)
                isEnabled = !ok
            }
            if (!ok) btn.setOnClickListener { action() }
            item.addView(btn)
            container.addView(item)
        }

        addItem(
            activity.getString(R.string.exact_alarm_title),
            activity.getString(R.string.exact_alarm_desc),
            MusicService.canScheduleExactAlarms(activity),
            R.string.exact_alarm_ok
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    activity.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
                } catch (_: Exception) {
                    openAppDetails(activity)
                }
            }
        }

        val notificationOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        addItem(
            activity.getString(R.string.notification_perm_title),
            activity.getString(R.string.notification_perm_desc),
            notificationOk,
            R.string.notification_perm_ok
        ) {
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(
                        Settings.EXTRA_APP_PACKAGE, activity.packageName
                    )
                )
            } catch (_: Exception) {
                openAppDetails(activity)
            }
        }

        val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
        addItem(
            activity.getString(R.string.battery_title),
            activity.getString(R.string.battery_desc),
            pm.isIgnoringBatteryOptimizations(activity.packageName),
            R.string.battery_ok
        ) {
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${activity.packageName}")
                    }
                )
            } catch (_: Exception) {
                openAppDetails(activity)
            }
        }

        addItem(
            activity.getString(R.string.autostart_title),
            activity.getString(R.string.autostart_desc),
            false,
            R.string.autostart_button
        ) { openVendorAutostart(activity) }

        container.addView(TextView(activity).apply {
            text = activity.getString(R.string.permission_guide_note)
            textSize = 13f
            setPadding(0, 8, 0, 0)
        })

        AlertDialog.Builder(activity)
            .setTitle(R.string.permission_guide_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.diag_log_title) { _, _ -> showDiagLog(activity) }
            .show()
    }

    /** Shows the local scheduling diagnostics ring buffer with copy / clear actions. */
    fun showDiagLog(activity: AppCompatActivity) {
        val lines = DiagLog.read(activity)
        val ordered = lines.asReversed()
        val tv = TextView(activity).apply {
            text = if (ordered.isEmpty()) activity.getString(R.string.diag_log_empty)
            else ordered.joinToString("\n")
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.12f)
            setPadding(44, 28, 44, 12)
        }
        // Cap the log viewport so a long log never pushes the dialog buttons
        // off-screen (the dialog would otherwise grow past the display and
        // leave no way to close it).
        val maxHeight = (activity.resources.displayMetrics.heightPixels * 0.55f).toInt()
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }
        scroll.addView(tv)
        AlertDialog.Builder(activity)
            .setTitle(R.string.diag_log_title)
            .setMessage(R.string.diag_log_hint)
            .setView(scroll)
            .setPositiveButton(R.string.diag_log_close, null)
            .setNeutralButton(R.string.diag_log_copy) { _, _ ->
                try {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(
                        ClipData.newPlainText(
                            "diag",
                            "太仓英语自动播放 诊断日志\n" + ordered.joinToString("\n")
                        )
                    )
                    Toast.makeText(activity, R.string.diag_log_copied, Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {
                }
            }
            .setNegativeButton(R.string.diag_log_clear) { _, _ ->
                DiagLog.clear(activity)
                Toast.makeText(activity, R.string.diag_log_cleared, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    /** Opens Huawei/Honor startup-management screen when available, else app details. */
    private fun openVendorAutostart(context: Context) {
        val candidates = listOf(
            "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.bootstart.BootStartActivity"
        )
        for ((pkg, cls) in candidates) {
            try {
                context.startActivity(Intent().setClassName(pkg, cls))
                return
            } catch (_: Exception) {
            }
        }
        openAppDetails(context)
    }

    private fun openAppDetails(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
            )
        } catch (_: Exception) {
        }
    }
}
