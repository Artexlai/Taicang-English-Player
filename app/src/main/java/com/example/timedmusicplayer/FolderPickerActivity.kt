package com.example.timedmusicplayer

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.timedmusicplayer.databinding.ActivityFolderPickerBinding
import com.example.timedmusicplayer.model.MusicFolder
import com.example.timedmusicplayer.util.NaturalOrderComparator
import java.io.File

/** In-app folder browser for internal phone storage and SD cards, plus SAF fallback. */
class FolderPickerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityFolderPickerBinding
    private lateinit var adapter: DirAdapter
    private var currentDir: File = Environment.getExternalStorageDirectory()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, R.string.permission_required, Toast.LENGTH_SHORT).show()
        }
        refreshList()
    }

    private val safLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri -> uri?.let { handleSafUri(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFolderPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        adapter = DirAdapter { dir ->
            currentDir = dir
            refreshList()
        }
        binding.rvDirs.layoutManager = LinearLayoutManager(this)
        binding.rvDirs.adapter = adapter

        binding.btnInternal.setOnClickListener {
            currentDir = Environment.getExternalStorageDirectory()
            refreshList()
        }
        binding.btnSdCard.setOnClickListener {
            val sd = findSdCardRoot()
            if (sd != null) {
                currentDir = sd
                refreshList()
            } else {
                Toast.makeText(this, "未检测到 SD 卡，可尝试系统选择器", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnSaf.setOnClickListener {
            try {
                safLauncher.launch(null)
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.error_handling_folder, e.message), Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnParent.setOnClickListener {
            currentDir.parentFile?.let { parent ->
                currentDir = parent
                refreshList()
            }
        }
        binding.btnChoose.setOnClickListener { returnFileFolder(currentDir) }

        requestStoragePermissionIfNeeded()
        refreshList()
    }

    private fun requestStoragePermissionIfNeeded() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(permission)
        }
    }

    private fun findSdCardRoot(): File? {
        val root = File("/storage")
        val candidates = root.listFiles()?.filter {
            it.isDirectory && it.canRead() && it.name != "emulated" && it.name != "self"
        }.orEmpty()
        return candidates.firstOrNull()
    }

    private fun refreshList() {
        binding.tvCurrentPath.text = currentDir.absolutePath
        val dirs = try {
            currentDir.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") && it.canRead() }
                .orEmpty()
                .sortedWith(Comparator<File> { a, b -> NaturalOrderComparator.compare(a.name, b.name) })
        } catch (_: Exception) {
            emptyList()
        }
        adapter.submitList(dirs)
    }

    private fun returnFileFolder(dir: File) {
        setResult(
            Activity.RESULT_OK,
            Intent().apply {
                putExtra(EXTRA_FOLDER_NAME, dir.name.ifEmpty { getString(R.string.folder_picker_root) })
                putExtra(EXTRA_FOLDER_PATH, dir.absolutePath)
                putExtra(EXTRA_TREE_URI, "")
                putExtra(EXTRA_SOURCE_TYPE, MusicFolder.FILE)
            }
        )
        finish()
    }

    private fun handleSafUri(uri: Uri) {
        val doc = DocumentFile.fromTreeUri(this, uri)
        if (doc == null || !doc.exists() || !doc.isDirectory) {
            Toast.makeText(this, R.string.not_accessible_folder, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
        setResult(
            Activity.RESULT_OK,
            Intent().apply {
                putExtra(EXTRA_FOLDER_NAME, doc.name ?: uri.lastPathSegment ?: "音频目录")
                putExtra(EXTRA_FOLDER_PATH, "")
                putExtra(EXTRA_TREE_URI, uri.toString())
                putExtra(EXTRA_SOURCE_TYPE, MusicFolder.SAF)
            }
        )
        finish()
    }

    private class DirAdapter(private val onClick: (File) -> Unit) : RecyclerView.Adapter<DirAdapter.VH>() {
        private val items = mutableListOf<File>()

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.tvDirName)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_picker_dir, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val file = items[position]
            holder.name.text = file.name
            holder.itemView.setOnClickListener { onClick(file) }
        }

        override fun getItemCount() = items.size

        fun submitList(files: List<File>) {
            items.clear()
            items.addAll(files)
            notifyDataSetChanged()
        }
    }

    companion object {
        const val EXTRA_FOLDER_NAME = "extra_folder_name"
        const val EXTRA_FOLDER_PATH = "extra_folder_path"
        const val EXTRA_TREE_URI = "extra_tree_uri"
        const val EXTRA_SOURCE_TYPE = "extra_source_type"
    }
}
