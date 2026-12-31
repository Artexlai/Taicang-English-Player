package com.example.timedmusicplayer.model

/**
 * An audio root chosen by the user.
 * [sourceType] is "saf" for a persisted Storage Access Framework tree URI,
 * or "file" for a direct filesystem path on internal/removable storage.
 */
data class MusicFolder(
    val displayName: String,
    val treeUri: String = "",
    val sourceType: String = SAF,
    val filePath: String = ""
) {
    val isFilesystem: Boolean
        get() = sourceType == FILE || treeUri.startsWith("file:")

    companion object {
        const val SAF = "saf"
        const val FILE = "file"
    }
}
