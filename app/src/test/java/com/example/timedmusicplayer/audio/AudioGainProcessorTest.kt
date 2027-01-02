package com.example.timedmusicplayer.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AudioGainProcessorTest {

    private val sampleRate = 48000
    private val channels = 2
    private val delay = Math.round(sampleRate * 4f / 1000f) // matches LOOKAHEAD_MS
    // AudioFormat constructor order is (sampleRate, channelCount, encoding).
    private val fmt = AudioProcessor.AudioFormat(sampleRate, channels, C.ENCODING_PCM_16BIT)

    private fun sineInput(frames: Int, amplitude: Double): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val v = (amplitude * 32767.0 * sin(2.0 * PI * 1000.0 * i / sampleRate)).toInt().toShort()
            repeat(channels) { buf.putShort(v) }
        }
        buf.flip()
        return buf
    }

    private fun drain(p: AudioGainProcessor, out: MutableList<Short>) {
        while (true) {
            val b = p.getOutput()
            if (!b.hasRemaining()) return
            val dup = b.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            while (dup.remaining() >= 2) out.add(dup.short)
            b.position(b.limit())
        }
    }

    @Test
    fun zeroGainIsBitExactPassthrough() {
        val p = AudioGainProcessor()
        p.configure(fmt)
        p.setGainDb(0)
        assertTrue(p.isActive())

        val input = sineInput(2048, 0.7)
        val expected = ByteArray(input.remaining())
        input.duplicate().get(expected)

        p.queueInput(input)
        val out = p.getOutput()
        val actual = ByteArray(out.remaining())
        out.duplicate().get(actual)
        assertTrue(expected.contentEquals(actual))
    }

    @Test
    fun lowLevelSignalIsAmplifiedLinearlyAt6Db() {
        val p = AudioGainProcessor()
        p.configure(fmt)
        p.setGainDb(6)
        val frames = 8192
        val input = sineInput(frames, 0.2)
        val inSamples = ShortArray(frames * channels)
        input.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(inSamples)

        p.queueInput(input)
        val out = ArrayList<Short>()
        drain(p, out)

        val g = Math.pow(10.0, 6.0 / 20.0)
        var compared = 0
        var maxErr = 0
        for (i in delay until frames) {
            for (c in 0 until channels) {
                val idx = i * channels + c
                val want = (inSamples[(i - delay) * channels + c] * g).toInt()
                val got = out[idx].toInt()
                maxErr = maxOf(maxErr, abs(got - want))
                compared++
            }
        }
        assertTrue(compared > 10000)
        // Only quantization rounding may differ; no wave-shaping distortion.
        assertTrue("maxErr=$maxErr", maxErr <= 3)
    }

    @Test
    fun loudSignalIsLimitedInLevelButKeepsWaveformShape() {
        val p = AudioGainProcessor()
        p.configure(fmt)
        p.setGainDb(6)
        val frames = 24000
        val input = sineInput(frames, 0.8)
        p.queueInput(input)
        val out = ArrayList<Short>()
        drain(p, out)

        // Steady-state part, after the look-ahead line has filled.
        val start = delay + 4800
        var peak = 0.0
        for (i in start until frames) {
            for (c in 0 until channels) {
                peak = maxOf(peak, abs(out[i * channels + c] / 32768.0))
            }
        }
        // Old buggy wave-shaper pushed every sample to ~0.77 (square wave).
        // A look-ahead limiter stays near the ceiling and keeps the sine shape.
        assertTrue("peak=$peak", peak in 0.80..0.93)

        val threshold = 0.85 * peak
        var above = 0
        var total = 0
        for (i in start until frames) {
            for (c in 0 until channels) {
                if (abs(out[i * channels + c] / 32768.0) > threshold) above++
                total++
            }
        }
        val fraction = above.toDouble() / total
        // ~35% for a sine; ~100% for the old square-wave bug.
        assertTrue("fraction above 0.85*peak = $fraction", fraction in 0.15..0.60)
    }

    @Test
    fun turningGainOnMidPlaybackTakesEffectImmediately() {
        val p = AudioGainProcessor()
        p.configure(fmt)
        p.setGainDb(0)

        // First block passes through untouched.
        val first = sineInput(1024, 0.1)
        val firstSamples = ShortArray(1024 * channels)
        first.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(firstSamples)
        p.queueInput(first)
        val out1 = ArrayList<Short>()
        drain(p, out1)
        assertEquals(firstSamples.toList(), out1)

        // Turn gain on without reconfiguring/flushing, as the settings page does.
        p.setGainDb(6)
        val frames = 4096
        val second = sineInput(frames, 0.1)
        val secondSamples = ShortArray(frames * channels)
        second.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(secondSamples)
        p.queueInput(second)
        val out2 = ArrayList<Short>()
        drain(p, out2)

        val g = Math.pow(10.0, 6.0 / 20.0)
        var ratioSum = 0.0
        var count = 0
        for (i in delay + 500 until frames - 10) {
            val got = abs(out2[i * channels].toDouble())
            val src = abs(secondSamples[(i - delay) * channels].toDouble())
            if (src > 300) {
                ratioSum += got / src
                count++
            }
        }
        val ratio = ratioSum / count
        assertTrue("ratio=$ratio expected≈$g", abs(ratio - g) < 0.05)
    }

    @Test
    fun endOfStreamDrainsDelayedTail() {
        val p = AudioGainProcessor()
        p.configure(fmt)
        p.setGainDb(3)
        val frames = 2000
        p.queueInput(sineInput(frames, 0.2))
        val out = ArrayList<Short>()
        drain(p, out)
        p.queueEndOfStream()
        drain(p, out)
        assertEquals((frames + delay) * channels, out.size)
        assertTrue(p.isEnded())
    }
}
