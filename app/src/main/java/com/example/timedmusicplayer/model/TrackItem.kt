package com.example.timedmusicplayer.model

import android.net.Uri

/** One audio file inside the selected root folder (including subfolders). */
data class TrackItem(
    val uri: Uri? = null,
    /** Sort key relative to the root folder, e.g. "Unit01/1.mp3". */
    val sortKey: String = "",
    /** Human-friendly title, e.g. "Unit01/1.mp3" or "1.mp3". */
    val displayName: String = "",
    /** Absolute path for file-system based folders; empty for SAF tracks. */
    val filePath: String = "",
    /** Stable identifier of the root folder chosen by the user, for statistics. */
    val folderKey: String = "",
    /** Display name of the root folder, for statistics. */
    val folderName: String = ""
)
