package com.example.timedmusicplayer.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Speaker gain (0..MAX_GAIN_DB dB) with a look-ahead peak limiter.
 *
 * 0 dB is a bit-exact passthrough. For +1..+6 dB the samples are scaled by a
 * linear gain and, whenever the scaled peak would exceed [CEILING], the gain
 * envelope is pulled down smoothly a few milliseconds ahead of the peak and
 * released slowly afterwards. The waveform itself is never reshaped: loud
 * peaks only get a brief gain reduction, so the result stays clean instead of
 * being soft/hard clipped into distortion.
 *
 * The processor stays active once configured (0 dB passes bytes straight
 * through) because Media3 snapshots the active processor list at flush()
 * time; this way turning gain from 0 to >0 while playing takes effect on the
 * very next audio buffer.
 */
class AudioGainProcessor : AudioProcessor {

    @Volatile
    private var gainDb: Int = 0

    private var format: AudioProcessor.AudioFormat = AudioProcessor.AudioFormat.NOT_SET

    private var channelCount = 0
    private var delayFrames = 0
    private var ring: FloatArray = FloatArray(0)
    private var ringPos = 0
    private var bufferedFrames = 0
    private var envelope = 1f
    private var attackCoef = 1f
    private var releaseCoef = 1f
    private var scratch: FloatArray = FloatArray(0)

    private var pendingOutput: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var workBuffer: ByteBuffer? = null
    private var inputEnded = false
    private var tailEmitted = false

    fun setGainDb(db: Int) {
        gainDb = db.coerceIn(0, MAX_GAIN_DB)
    }

    fun getGainDb(): Int = gainDb

    override fun configure(inputFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputFormat.encoding !in SUPPORTED_ENCODINGS) {
            throw AudioProcessor.UnhandledAudioFormatException(inputFormat)
        }
        format = inputFormat
        channelCount = inputFormat.channelCount.coerceAtLeast(1)
        delayFrames = max(1, (inputFormat.sampleRate * LOOKAHEAD_MS / 1000f).roundToInt())
        ring = FloatArray(delayFrames * channelCount)
        scratch = FloatArray(channelCount)
        attackCoef = 1f - exp(-1f / (ATTACK_MS / 1000f * inputFormat.sampleRate))
        releaseCoef = 1f - exp(-1f / (RELEASE_MS / 1000f * inputFormat.sampleRate))
        resetState()
        return inputFormat
    }

    /**
     * Always active once configured so that 0 dB -> N dB changes during
     * playback are picked up immediately (see class comment).
     */
    override fun isActive(): Boolean = format != AudioProcessor.AudioFormat.NOT_SET

    override fun queueInput(input: ByteBuffer) {
        val start = input.position()
        val frameBytes = format.bytesPerFrame
        val frames = (input.limit() - start) / frameBytes
        val db = gainDb
        if (frames <= 0) {
            input.position(input.limit())
            pendingOutput = AudioProcessor.EMPTY_BUFFER
            return
        }
        if (db <= 0) {
            // 0 dB: untouched, bit-exact passthrough. Drop any half-filled
            // look-ahead line so nothing stale leaks out when gain comes back.
            bufferedFrames = 0
            ringPos = 0
            envelope = 1f
            pendingOutput = input
            return
        }

        val gain = 10f.pow(db / 20f)
        val outBytes = frames * frameBytes
        val out = obtainOutputBuffer(outBytes)
        out.clear()
        var inPos = start
        var outPos = 0
        val encoding = format.encoding
        val ch = channelCount

        repeat(frames) {
            // 1. Read one frame and apply the linear gain.
            var peak = 0f
            when (encoding) {
                C.ENCODING_PCM_16BIT -> {
                    for (c in 0 until ch) {
                        val s = input.getShort(inPos).toFloat() / 32768f * gain
                        scratch[c] = s
                        peak = max(peak, abs(s))
                        inPos += 2
                    }
                }
                C.ENCODING_PCM_24BIT -> {
                    for (c in 0 until ch) {
                        val raw = (input.get(inPos).toInt() and 0xFF) or
                            ((input.get(inPos + 1).toInt() and 0xFF) shl 8) or
                            ((input.get(inPos + 2).toInt() and 0xFF) shl 16)
                        val signed = if (raw and 0x800000 != 0) raw or -0x1000000 else raw
                        val s = signed.toFloat() / 8388608f * gain
                        scratch[c] = s
                        peak = max(peak, abs(s))
                        inPos += 3
                    }
                }
                C.ENCODING_PCM_32BIT -> {
                    for (c in 0 until ch) {
                        val s = input.getInt(inPos).toFloat() / 2147483648f * gain
                        scratch[c] = s
                        peak = max(peak, abs(s))
                        inPos += 4
                    }
                }
                else -> { // C.ENCODING_PCM_FLOAT
                    for (c in 0 until ch) {
                        val s = input.getFloat(inPos) * gain
                        scratch[c] = s
                        peak = max(peak, abs(s))
                        inPos += 4
                    }
                }
            }

            // 2. Update the limiter envelope (fast attack, slow release).
            val desired = if (peak > CEILING) CEILING / peak else 1f
            val coef = if (desired < envelope) attackCoef else releaseCoef
            envelope += (desired - envelope) * coef

            // 3. Push the gained frame into the look-ahead delay line and emit
            //    the frame that is delayFrames old, scaled by the envelope.
            if (bufferedFrames == delayFrames) {
                val base = ringPos * ch
                when (encoding) {
                    C.ENCODING_PCM_16BIT -> {
                        for (c in 0 until ch) {
                            val v = clamp(ring[base + c] * envelope)
                            out.putShort(outPos, (v * 32767f).roundToInt().coerceIn(-32768, 32767).toShort())
                            ring[base + c] = scratch[c]
                            outPos += 2
                        }
                    }
                    C.ENCODING_PCM_24BIT -> {
                        for (c in 0 until ch) {
                            val v = clamp(ring[base + c] * envelope)
                            val q = (v * 8388607f).roundToInt().coerceIn(-8388608, 8388607)
                            out.put(outPos, (q and 0xFF).toByte())
                            out.put(outPos + 1, ((q shr 8) and 0xFF).toByte())
                            out.put(outPos + 2, ((q shr 16) and 0xFF).toByte())
                            ring[base + c] = scratch[c]
                            outPos += 3
                        }
                    }
                    C.ENCODING_PCM_32BIT -> {
                        for (c in 0 until ch) {
                            val v = clamp(ring[base + c] * envelope)
                            val q = (v * 2147483647f).toLong().coerceIn(-2147483648L, 2147483647L).toInt()
                            out.putInt(outPos, q)
                            ring[base + c] = scratch[c]
                            outPos += 4
                        }
                    }
                    else -> {
                        for (c in 0 until ch) {
                            val v = clamp(ring[base + c] * envelope)
                            out.putFloat(outPos, v)
                            ring[base + c] = scratch[c]
                            outPos += 4
                        }
                    }
                }
                ringPos = (ringPos + 1) % delayFrames
            } else {
                // Still filling the delay line: emit silence for the first few ms.
                for (c in 0 until ch) {
                    when (encoding) {
                        C.ENCODING_PCM_16BIT -> {
                            out.putShort(outPos, 0)
                            outPos += 2
                        }
                        C.ENCODING_PCM_24BIT -> {
                            out.put(outPos, 0)
                            out.put(outPos + 1, 0)
                            out.put(outPos + 2, 0)
                            outPos += 3
                        }
                        C.ENCODING_PCM_32BIT -> {
                            out.putInt(outPos, 0)
                            outPos += 4
                        }
                        else -> {
                            out.putFloat(outPos, 0f)
                            outPos += 4
                        }
                    }
                    ring[ringPos * ch + c] = scratch[c]
                }
                ringPos = (ringPos + 1) % delayFrames
                bufferedFrames++
            }
        }
        out.position(0)
        out.limit(outBytes)
        input.position(start + frames * frameBytes)
        pendingOutput = out
    }

    override fun queueEndOfStream() {
        inputEnded = true
    }

    override fun getOutput(): ByteBuffer {
        val pending = pendingOutput
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        if (pending !== AudioProcessor.EMPTY_BUFFER && pending.hasRemaining()) return pending
        if (inputEnded && !tailEmitted && bufferedFrames > 0) {
            tailEmitted = true
            return drainTail()
        }
        return AudioProcessor.EMPTY_BUFFER
    }

    override fun isEnded(): Boolean = inputEnded && bufferedFrames == 0

    override fun flush() {
        resetState()
    }

    override fun reset() {
        resetState()
        format = AudioProcessor.AudioFormat.NOT_SET
    }

    private fun resetState() {
        ringPos = 0
        bufferedFrames = 0
        envelope = 1f
        inputEnded = false
        tailEmitted = false
        pendingOutput = AudioProcessor.EMPTY_BUFFER
    }

    /** Emits the frames still sitting in the look-ahead line when input ends. */
    private fun drainTail(): ByteBuffer {
        val frames = bufferedFrames
        if (frames <= 0) return AudioProcessor.EMPTY_BUFFER
        val frameBytes = format.bytesPerFrame
        val out = obtainOutputBuffer(frames * frameBytes)
        out.clear()
        var outPos = 0
        val ch = channelCount
        val encoding = format.encoding
        var idx = ringPos
        repeat(frames) {
            val base = idx * ch
            for (c in 0 until ch) {
                val v = clamp(ring[base + c] * envelope)
                when (encoding) {
                    C.ENCODING_PCM_16BIT -> {
                        out.putShort(outPos, (v * 32767f).roundToInt().coerceIn(-32768, 32767).toShort())
                        outPos += 2
                    }
                    C.ENCODING_PCM_24BIT -> {
                        val q = (v * 8388607f).roundToInt().coerceIn(-8388608, 8388607)
                        out.put(outPos, (q and 0xFF).toByte())
                        out.put(outPos + 1, ((q shr 8) and 0xFF).toByte())
                        out.put(outPos + 2, ((q shr 16) and 0xFF).toByte())
                        outPos += 3
                    }
                    C.ENCODING_PCM_32BIT -> {
                        val q = (v * 2147483647f).toLong().coerceIn(-2147483648L, 2147483647L).toInt()
                        out.putInt(outPos, q)
                        outPos += 4
                    }
                    else -> {
                        out.putFloat(outPos, v)
                        outPos += 4
                    }
                }
            }
            idx = (idx + 1) % delayFrames
        }
        ringPos = 0
        bufferedFrames = 0
        out.position(0)
        out.limit(frames * frameBytes)
        return out
    }

    private fun obtainOutputBuffer(size: Int): ByteBuffer {
        val cached = workBuffer
        if (cached != null && cached.capacity() >= size) return cached
        val fresh = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN)
        workBuffer = fresh
        return fresh
    }

    private fun clamp(v: Float): Float =
        if (v > SAFETY_CLAMP) SAFETY_CLAMP else if (v < -SAFETY_CLAMP) -SAFETY_CLAMP else v

    companion object {
        const val MAX_GAIN_DB = 6

        /** Peak ceiling the limiter targets, about -1 dBFS of headroom. */
        private const val CEILING = 0.89f

        /** Last-resort clamp; the envelope keeps normal output well below this. */
        private const val SAFETY_CLAMP = 0.98f

        private const val LOOKAHEAD_MS = 4f
        private const val ATTACK_MS = 0.8f
        private const val RELEASE_MS = 180f

        private val SUPPORTED_ENCODINGS = intArrayOf(
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_FLOAT
        )
    }
}
