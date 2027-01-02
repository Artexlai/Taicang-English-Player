package com.example.timedmusicplayer

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.timedmusicplayer.databinding.ActivityStatsBinding
import com.example.timedmusicplayer.util.FolderPlayStat
import com.example.timedmusicplayer.util.StatsBar
import com.example.timedmusicplayer.util.StatsRange
import com.example.timedmusicplayer.util.StatsStore
import com.example.timedmusicplayer.util.StatsSummary
import com.example.timedmusicplayer.util.TrackPlayStat
import java.util.Calendar
import java.util.Locale

/** Calendar-based listening statistics with per-folder and per-file complete play counts. */
class StatsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStatsBinding
    private lateinit var store: StatsStore
    private var range: StatsRange = StatsRange.MONTH
    private var anchorDay: String = ""
    private var selectedFolderKey: String? = null
    private val expandedFolders = mutableSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityStatsBinding.inflate(layoutInflater)
        store = StatsStore(this)
        anchorDay = store.today()
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.btnRangeDay.setOnClickListener { selectRange(StatsRange.DAY) }
        binding.btnRangeWeek.setOnClickListener { selectRange(StatsRange.WEEK) }
        binding.btnRangeMonth.setOnClickListener { selectRange(StatsRange.MONTH) }
        binding.btnPrevMonth.setOnClickListener { shiftMonth(-1) }
        binding.btnNextMonth.setOnClickListener { shiftMonth(1) }
        binding.btnCalendarToggle.setOnClickListener {
            val card = binding.calendarCard
            card.visibility = if (card.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            if (card.visibility == View.VISIBLE) renderCalendar(store.summary(range, anchorDay))
        }
        selectRange(range)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_stats, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_clear_stats) {
            AlertDialog.Builder(this)
                .setTitle(R.string.stats_clear)
                .setMessage(R.string.stats_clear_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    store.clear()
                    anchorDay = store.today()
                    selectedFolderKey = null
                    expandedFolders.clear()
                    render()
                    Toast.makeText(this, R.string.stats_cleared, Toast.LENGTH_SHORT).show()
                }
                .show()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun selectRange(next: StatsRange) {
        range = next
        val cinnabar = ContextCompat.getColor(this, R.color.cinnabar)
        val cinnabarDark = ContextCompat.getColor(this, R.color.cinnabar_dark)
        val white = ContextCompat.getColor(this, R.color.white)
        listOf(
            binding.btnRangeDay to StatsRange.DAY,
            binding.btnRangeWeek to StatsRange.WEEK,
            binding.btnRangeMonth to StatsRange.MONTH
        ).forEach { (button, candidate) ->
            val selected = candidate == next
            button.backgroundTintList = ColorStateList.valueOf(if (selected) cinnabar else white)
            button.setTextColor(if (selected) white else cinnabarDark)
        }
        binding.tvTrendTitle.setText(
            if (next == StatsRange.MONTH) R.string.stats_trend_month else R.string.stats_trend_day
        )
        render()
    }

    private fun shiftMonth(delta: Int) {
        val cal = calendarOf(anchorDay)
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.add(Calendar.MONTH, delta)
        val targetMonth = String.format(Locale.US, "%04d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
        val minMonth = store.firstMonth()
        val maxMonth = store.today().substring(0, 7)
        if (targetMonth < minMonth || targetMonth > maxMonth) return
        val today = store.today()
        anchorDay = if (targetMonth == today.substring(0, 7)) today else "$targetMonth-01"
        selectedFolderKey = null
        render()
    }

    private fun render() {
        val summary = store.summary(range, anchorDay)
        binding.tvCalendarMonth.text = getString(
            R.string.stats_month_format,
            anchorDay.substring(0, 4).toInt(),
            anchorDay.substring(5, 7).toInt()
        )
        binding.btnPrevMonth.isEnabled = anchorDay.substring(0, 7) > store.firstMonth()
        binding.btnNextMonth.isEnabled = anchorDay.substring(0, 7) < store.today().substring(0, 7)
        binding.tvTotalDuration.text = formatDuration(summary.totalMs)
        binding.tvTotalMeta.text = getString(
            R.string.stats_summary_format, summary.totalPlays, summary.activeDays
        )
        renderBars(summary.bars)
        renderFolders(summary.folders)
        renderTracks(summary.tracks, summary.folders.associate { it.key to it.name })
        if (binding.calendarCard.visibility == View.VISIBLE) renderCalendar(summary)
    }

    private fun renderCalendar(summary: StatsSummary) {
        val density = resources.displayMetrics.density
        val muted = ContextCompat.getColor(this, R.color.ink_muted)
        val accent = ContextCompat.getColor(this, R.color.cinnabar_dark)
        val white = ContextCompat.getColor(this, R.color.white)
        val grid = binding.calendarGrid
        grid.removeAllViews()

        val firstDay = summary.dayMarks.firstOrNull()?.day ?: anchorDay
        val cal = calendarOf(firstDay)
        val leading = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7 // Monday = 0
        repeat(leading) {
            grid.addView(View(this).apply {
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = (44 * density).toInt()
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                }
            })
        }
        summary.dayMarks.forEach { mark ->
            val selected = mark.day == anchorDay
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, (3 * density).toInt(), 0, (3 * density).toInt())
                background = if (selected) ContextCompat.getDrawable(this@StatsActivity, R.drawable.stats_bar) else null
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = (44 * density).toInt()
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                }
                setOnClickListener {
                    anchorDay = mark.day
                    selectedFolderKey = null
                    selectRange(StatsRange.DAY)
                }
            }
            val dayText = TextView(this).apply {
                text = mark.day.substring(8).toInt().toString()
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(if (selected) white else if (mark.durationMs > 0L) accent else muted)
                setTypeface(null, if (selected || mark.durationMs > 0L) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams((4 * density).toInt(), (4 * density).toInt())
                    .apply { topMargin = (2 * density).toInt() }
                background = ContextCompat.getDrawable(this@StatsActivity, R.drawable.stats_bar)
                visibility = if (mark.durationMs > 0L) View.VISIBLE else View.INVISIBLE
                alpha = if (selected) 0.9f else 0.6f
            }
            cell.addView(dayText)
            cell.addView(dot)
            grid.addView(cell)
        }
    }

    private fun renderBars(bars: List<StatsBar>) {
        binding.barContainer.removeAllViews()
        val maxMs = bars.maxOfOrNull { it.durationMs } ?: 0L
        val density = resources.displayMetrics.density
        val accent = ContextCompat.getColor(this, R.color.cinnabar_dark)
        val muted = ContextCompat.getColor(this, R.color.ink_muted)
        val barDrawable = ContextCompat.getDrawable(this, R.drawable.stats_bar)

        bars.forEach { bar ->
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.BOTTOM
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
            val value = TextView(this).apply {
                text = shortDuration(bar.durationMs)
                textSize = if (bars.size > 10) 7f else 9f
                gravity = Gravity.CENTER
                setTextColor(if (bar.isCurrent && bar.durationMs > 0L) accent else muted)
            }
            val heightPx = if (maxMs > 0L && bar.durationMs > 0L) {
                (10f + 86f * bar.durationMs / maxMs).times(density).toInt()
            } else (3f * density).toInt()
            val barView = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, heightPx
                ).apply {
                    setMargins((2 * density).toInt(), (3 * density).toInt(), (2 * density).toInt(), 0)
                }
                background = barDrawable
                alpha = if (bar.isCurrent) 1f else 0.55f
            }
            val label = TextView(this).apply {
                text = bar.label
                textSize = if (bars.size > 10) 8f else 10f
                gravity = Gravity.CENTER
                setTextColor(if (bar.isCurrent) accent else muted)
                if (bar.isCurrent) setTypeface(null, android.graphics.Typeface.BOLD)
            }
            column.addView(value)
            column.addView(barView)
            column.addView(label)
            binding.barContainer.addView(column)
        }
    }

    private fun renderFolders(folders: List<FolderPlayStat>) {
        binding.folderContainer.removeAllViews()
        binding.tvEmptyHint.visibility = if (folders.isEmpty()) View.VISIBLE else View.GONE
        val maxPlays = folders.maxOfOrNull { it.plays } ?: 0
        val density = resources.displayMetrics.density
        val ink = ContextCompat.getColor(this, R.color.ink)
        val accent = ContextCompat.getColor(this, R.color.cinnabar)
        val trackColor = ContextCompat.getColor(this, R.color.cream_deep)
        val barDrawable = ContextCompat.getDrawable(this, R.drawable.stats_bar)

        folders.forEach { folder ->
            val active = folder.key == selectedFolderKey
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
                setOnClickListener {
                    selectedFolderKey = if (active) null else folder.key
                    render()
                }
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val name = TextView(this).apply {
                text = (if (active) "▸ " else "") + folder.name
                textSize = 13f
                setTextColor(if (active) accent else ink)
                setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val count = TextView(this).apply {
                text = getString(R.string.stats_plays_format, folder.plays)
                textSize = 13f
                setTextColor(accent)
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = (8 * density).toInt() }
            }
            top.addView(name)
            top.addView(count)

            val ratio = if (maxPlays > 0) folder.plays.toFloat() / maxPlays else 0f
            val progress = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, (4 * density).toInt()
                ).apply { topMargin = (5 * density).toInt() }
            }
            val fill = View(this).apply {
                background = barDrawable
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, ratio)
            }
            val rest = View(this).apply {
                setBackgroundColor(trackColor)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f - ratio)
            }
            progress.addView(fill)
            progress.addView(rest)

            row.addView(top)
            row.addView(progress)
            binding.folderContainer.addView(row)
        }
    }

    private fun renderTracks(tracks: List<TrackPlayStat>, folderNames: Map<String, String>) {
        val filtered = selectedFolderKey?.let { key -> tracks.filter { it.folderKey == key } } ?: tracks
        binding.trackContainer.removeAllViews()
        binding.tvTracksEmptyHint.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        val density = resources.displayMetrics.density
        val ink = ContextCompat.getColor(this, R.color.ink)
        val muted = ContextCompat.getColor(this, R.color.ink_muted)
        val accent = ContextCompat.getColor(this, R.color.cinnabar_dark)

        val byFolder = filtered.groupBy { it.folderKey }
        byFolder.forEach { (folderKey, items) ->
            val expanded = expandedFolders.contains(folderKey) || selectedFolderKey == folderKey
            val header = TextView(this).apply {
                text = (if (expanded) "▾ " else "▸ ") +
                    (folderNames[folderKey] ?: StatsStore.DEFAULT_FOLDER_NAME) +
                    "（${items.sumOf { it.plays }} 次）"
                textSize = 12f
                setTextColor(accent)
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, (7 * density).toInt(), 0, (3 * density).toInt())
                setOnClickListener {
                    if (expandedFolders.contains(folderKey)) expandedFolders.remove(folderKey)
                    else expandedFolders.add(folderKey)
                    render()
                }
            }
            binding.trackContainer.addView(header)
            if (!expanded) return@forEach
            items.sortedWith(compareByDescending<TrackPlayStat> { it.plays }
                .thenByDescending { it.durationMs }.thenBy { it.name }).forEach { item ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((8 * density).toInt(), (4 * density).toInt(), 0, (4 * density).toInt())
                }
                val label = TextView(this).apply {
                    text = item.name
                    textSize = 12f
                    setTextColor(ink)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val meta = TextView(this).apply {
                    text = "${item.plays} 次 · ${formatDuration(item.durationMs)}"
                    textSize = 11f
                    setTextColor(muted)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = (8 * density).toInt() }
                }
                row.addView(label)
                row.addView(meta)
                binding.trackContainer.addView(row)
            }
        }
    }

    private fun calendarOf(day: String): Calendar = Calendar.getInstance().apply {
        val parts = day.split("-")
        if (parts.size == 3) {
            set(parts[0].toInt(), parts[1].toInt() - 1, parts[2].toInt(), 0, 0, 0)
        }
        set(Calendar.MILLISECOND, 0)
    }

    private fun formatDuration(ms: Long): String {
        val totalMinutes = ms / 60_000L
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        val seconds = (ms % 60_000L) / 1000L
        return when {
            hours > 0 -> getString(R.string.stats_duration_hm, hours, minutes)
            minutes > 0 -> getString(R.string.stats_duration_ms, minutes, seconds)
            seconds > 0 -> getString(R.string.stats_duration_seconds, seconds)
            else -> getString(R.string.stats_duration_ms, 0, 0)
        }
    }

    private fun shortDuration(ms: Long): String {
        val totalMinutes = ms / 60_000L
        return when {
            ms <= 0L -> ""
            totalMinutes >= 60L -> "${totalMinutes / 60}h"
            totalMinutes > 0L -> "${totalMinutes}m"
            else -> "<1m"
        }
    }
}
