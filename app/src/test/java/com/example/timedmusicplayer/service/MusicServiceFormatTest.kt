package com.example.timedmusicplayer.service

import org.junit.Assert.assertEquals
import org.junit.Test

class MusicServiceFormatTest {
    @Test
    fun formatsDurationsForNotification() {
        assertEquals("00:05", MusicService.formatDuration(5))
        assertEquals("03:01", MusicService.formatDuration(181))
        assertEquals("1:01:01", MusicService.formatDuration(3661))
    }
}
