package com.example.timedmusicplayer.util

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.example.timedmusicplayer.R

/** Per-app language selection backed by AppCompatDelegate. */
object LocaleHelper {
    const val SYSTEM = "system"
    const val CHINESE = "zh-CN"
    const val ENGLISH = "en"

    fun apply(mode: String) {
        val locales = when (mode) {
            CHINESE -> LocaleListCompat.forLanguageTags("zh-CN")
            ENGLISH -> LocaleListCompat.forLanguageTags("en")
            else -> LocaleListCompat.getEmptyLocaleList()
        }
        AppCompatDelegate.setApplicationLocales(locales)
    }

    fun currentMode(context: Context): String {
        val saved = PrefsStore(context).languageMode
        if (saved == CHINESE || saved == ENGLISH || saved == SYSTEM) return saved
        val tag = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        return when {
            tag.startsWith("zh", ignoreCase = true) -> CHINESE
            tag.startsWith("en", ignoreCase = true) -> ENGLISH
            else -> SYSTEM
        }
    }

    fun label(context: Context, mode: String): String = when (mode) {
        CHINESE -> context.getString(R.string.language_chinese)
        ENGLISH -> context.getString(R.string.language_english)
        else -> context.getString(R.string.language_system)
    }

    fun allModes(): List<String> = listOf(SYSTEM, CHINESE, ENGLISH)
}
