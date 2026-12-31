package com.example.timedmusicplayer.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFormatsTest {
    @Test
    fun detectsCommonAudioByExtension() {
        assertTrue(AudioFormats.isAudioFile(null, "song.mp3"))
        assertTrue(AudioFormats.isAudioFile(null, "track.FLAC"))
        assertTrue(AudioFormats.isAudioFile(null, "clip.m4a"))
        assertTrue(AudioFormats.isAudioFile(null, "radio.ogg"))
    }

    @Test
    fun detectsAudioByMimeType() {
        assertTrue(AudioFormats.isAudioFile("audio/mpeg", "unknown.bin"))
        assertFalse(AudioFormats.isAudioFile("image/png", "cover.png"))
        assertFalse(AudioFormats.isAudioFile(null, "readme.txt"))
    }
}
