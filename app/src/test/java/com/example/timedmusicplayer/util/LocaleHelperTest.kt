package com.example.timedmusicplayer.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocaleHelperTest {
    @Test
    fun exposesSystemChineseAndEnglishModes() {
        val modes = LocaleHelper.modes()
        assertEquals(3, modes.size)
        assertTrue(modes.contains(LocaleHelper.MODE_SYSTEM))
        assertTrue(modes.contains(LocaleHelper.MODE_CHINESE))
        assertTrue(modes.contains(LocaleHelper.MODE_ENGLISH))
    }
}
