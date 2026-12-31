package com.example.timedmusicplayer.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.timedmusicplayer.R
import com.example.timedmusicplayer.model.MusicFolder

/** Displays selected audio roots with a remove action. */
class MusicFolderAdapter(
    private val onRemove: (MusicFolder) -> Unit
) : RecyclerView.Adapter<MusicFolderAdapter.FolderRow>() {

    private val rows = mutableListOf<MusicFolder>()

    class FolderRow(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.tvFolderPath)
        val remove: View = view.findViewById(R.id.btnDelete)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FolderRow {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_music_folder, parent, false)
        return FolderRow(view)
    }

    override fun onBindViewHolder(holder: FolderRow, position: Int) {
        val folder = rows[position]
        holder.name.text = folder.displayName
        holder.remove.setOnClickListener {
            val at = holder.bindingAdapterPosition
            if (at != RecyclerView.NO_POSITION) onRemove(rows[at])
        }
    }

    override fun getItemCount(): Int = rows.size

    fun replaceAll(items: List<MusicFolder>) {
        rows.clear()
        rows.addAll(items)
        notifyDataSetChanged()
    }

    fun append(folder: MusicFolder) {
        if (rows.any { it.treeUri == folder.treeUri && it.filePath == folder.filePath }) return
        rows.add(folder)
        notifyItemInserted(rows.lastIndex)
    }

    fun delete(folder: MusicFolder) {
        val at = rows.indexOfFirst { it.treeUri == folder.treeUri && it.filePath == folder.filePath }
        if (at >= 0) {
            rows.removeAt(at)
            notifyItemRemoved(at)
        }
    }
}
