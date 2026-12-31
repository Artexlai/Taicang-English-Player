package com.example.timedmusicplayer

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.timedmusicplayer.databinding.ActivityStatsBinding
import com.example.timedmusicplayer.util.StatsBar
import com.example.timedmusicplayer.util.StatsRange
import com.example.timedmusicplayer.util.StatsStore

/** Daily / weekly / monthly listening duration and per-folder play counts. */
class StatsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStatsBinding
    private lateinit var store: StatsStore
    private var range: StatsRange = StatsRange.WEEK

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityStatsBinding.inflate(layoutInflater)
        store = StatsStore(this)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.btnRangeDay.setOnClickListener { selectRange(StatsRange.DAY) }
        binding.btnRangeWeek.setOnClickListener { selectRange(StatsRange.WEEK) }
        binding.btnRangeMonth.setOnClickListener { selectRange(StatsRange.MONTH) }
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
        val buttons = listOf(
            binding.btnRangeDay to StatsRange.DAY,
            binding.btnRangeWeek to StatsRange.WEEK,
            binding.btnRangeMonth to StatsRange.MONTH
        )
        buttons.forEach { (button, candidate) ->
            val selected = candidate == next
            button.backgroundTintList = ColorStateList.valueOf(if (selected) cinnabar else white)
            button.setTextColor(if (selected) white else cinnabarDark)
        }
        binding.tvTrendTitle.setText(
            if (next == StatsRange.MONTH) R.string.stats_trend_month else R.string.stats_trend_day
        )
        render()
    }

    private fun render() {
        val summary = store.summary(range)
        binding.tvTotalDuration.text = formatDuration(summary.totalMs)
        binding.tvTotalMeta.text = getString(
            R.string.stats_summary_format, summary.totalPlays, summary.activeDays
        )
        renderBars(summary.bars)
        renderFolders(summary.folders)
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
                gravity = android.view.Gravity.BOTTOM
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
            val value = TextView(this).apply {
                text = shortDuration(bar.durationMs)
                textSize = 9f
                gravity = android.view.Gravity.CENTER
                setTextColor(if (bar.isCurrent && bar.durationMs > 0L) accent else muted)
            }
            val heightPx = if (maxMs > 0L && bar.durationMs > 0L) {
                (12f + 88f * bar.durationMs / maxMs).times(density).toInt()
            } else (3f * density).toInt()
            val barView = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, heightPx
                ).apply {
                    setMargins((4 * density).toInt(), (3 * density).toInt(), (4 * density).toInt(), 0)
                }
                background = barDrawable
                alpha = if (bar.isCurrent) 1f else 0.55f
            }
            val label = TextView(this).apply {
                text = bar.label
                textSize = 10f
                gravity = android.view.Gravity.CENTER
                setTextColor(if (bar.isCurrent) accent else muted)
                if (bar.isCurrent) setTypeface(null, android.graphics.Typeface.BOLD)
            }
            column.addView(value)
            column.addView(barView)
            column.addView(label)
            binding.barContainer.addView(column)
        }
    }

    private fun renderFolders(folders: List<com.example.timedmusicplayer.util.FolderPlayStat>) {
        binding.folderContainer.removeAllViews()
        binding.tvEmptyHint.visibility = if (folders.isEmpty()) View.VISIBLE else View.GONE
        val maxPlays = folders.maxOfOrNull { it.plays } ?: 0
        val density = resources.displayMetrics.density
        val ink = ContextCompat.getColor(this, R.color.ink)
        val accent = ContextCompat.getColor(this, R.color.cinnabar)
        val trackColor = ContextCompat.getColor(this, R.color.cream_deep)
        val barDrawable = ContextCompat.getDrawable(this, R.drawable.stats_bar)

        folders.forEach { folder ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val name = TextView(this).apply {
                text = folder.name
                textSize = 13f
                setTextColor(ink)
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
