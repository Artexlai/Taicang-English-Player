package com.example.timedmusicplayer.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.switchmaterial.SwitchMaterial
import com.example.timedmusicplayer.R
import com.example.timedmusicplayer.model.ScheduleSlot
import java.util.Calendar

class ScheduleSlotAdapter(
    private val onToggle: (ScheduleSlot, Boolean) -> Unit,
    private val onEdit: (ScheduleSlot) -> Unit,
    private val onDelete: (ScheduleSlot) -> Unit
) : RecyclerView.Adapter<ScheduleSlotAdapter.ViewHolder>() {

    private val slots = mutableListOf<ScheduleSlot>()

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvSlotText: TextView = view.findViewById(R.id.tvSlotText)
        val swSlotEnabled: SwitchMaterial = view.findViewById(R.id.swSlotEnabled)
        val btnDeleteSlot: ImageButton = view.findViewById(R.id.btnDeleteSlot)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_schedule_slot, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val slot = slots[position]
        val ctx = holder.itemView.context
        holder.tvSlotText.text = ctx.getString(
            R.string.schedule_slot_format,
            formatDays(ctx, slot.days),
            "%02d:%02d".format(slot.startHour, slot.startMinute),
            "%02d:%02d".format(slot.endHour, slot.endMinute)
        )
        holder.swSlotEnabled.isChecked = slot.enabled
        holder.swSlotEnabled.setOnCheckedChangeListener { _, isChecked ->
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onToggle(slots[pos], isChecked)
            }
        }
        holder.tvSlotText.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onEdit(slots[pos])
        }
        holder.btnDeleteSlot.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onDelete(slots[pos])
        }
    }

    override fun getItemCount() = slots.size

    fun submitList(items: List<ScheduleSlot>) {
        slots.clear()
        slots.addAll(items.sortedWith(compareBy({ it.startMinutes }, { it.id })))
        notifyDataSetChanged()
    }

    private fun formatDays(context: android.content.Context, days: Set<Int>): String {
        if (days.isEmpty()) return ""
        val ordered = ScheduleSlot.WEEKDAYS_ORDERED
        if (days.containsAll(ordered)) return context.getString(R.string.weekdays_all)
        val workdays = ordered.take(5)
        if (days == workdays.toSet()) return context.getString(R.string.weekdays_workdays)
        val weekend = ordered.takeLast(2)
        if (days == weekend.toSet()) return context.getString(R.string.weekdays_weekend)
        val labels = mapOf(
            Calendar.MONDAY to R.string.monday,
            Calendar.TUESDAY to R.string.tuesday,
            Calendar.WEDNESDAY to R.string.wednesday,
            Calendar.THURSDAY to R.string.thursday,
            Calendar.FRIDAY to R.string.friday,
            Calendar.SATURDAY to R.string.saturday,
            Calendar.SUNDAY to R.string.sunday
        )
        return ordered.filter { days.contains(it) }
            .joinToString("、") { context.getString(labels[it]!!) }
    }
}
