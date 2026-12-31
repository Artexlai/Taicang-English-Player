package com.example.timedmusicplayer.util

/** Recognises audio entries during recursive folder scanning. */
object AudioFormats {
    private val AUDIO_SUFFIXES = setOf(
        "mp3", "mp2", "mpa", "m4a", "m4b", "m4p", "aac", "adts",
        "wav", "wave", "flac", "alac", "aiff", "aif", "aifc", "au", "snd", "caf", "wv",
        "ogg", "oga", "opus", "spx", "vorbis", "amr", "awb",
        "wma", "ape", "mpc", "ac3", "eac3", "dts", "tta", "dsf", "dff", "mid", "midi", "kar"
    )

    /** Container extensions that may also carry video; require an audio MIME hint. */
    private val CONTAINER_SUFFIXES = setOf("mp4", "mka", "webm", "3gp", "3g2", "ra", "ram")

    fun looksLikeAudio(mime: String?, name: String?): Boolean {
        val fileName = name?.trim()?.lowercase() ?: return false
        val suffix = fileName.substringAfterLast('.', "")
        val normalizedMime = mime?.trim()?.lowercase()
        if (normalizedMime?.startsWith("audio/") == true) return true
        if (normalizedMime == "application/ogg" ||
            normalizedMime == "application/x-flac" ||
            normalizedMime == "application/x-ogg"
        ) return true
        if (suffix in CONTAINER_SUFFIXES) {
            return normalizedMime != null &&
                (normalizedMime.startsWith("audio/") || normalizedMime.contains("audio"))
        }
        return suffix in AUDIO_SUFFIXES
    }
}
