package com.example.timedmusicplayer.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.tanh

/**
 * Linear PCM gain (0..6 dB) with a soft knee limiter.
 *
 * Runs on the decoded PCM path inside DefaultAudioSink; gain is capped at 0 dB
 * ceiling (-0.09 dBFS) so boosting already-loud material compresses smoothly
 * instead of hard-clipping.
 */
class AudioGainProcessor : AudioProcessor {

    @Volatile
    private var gainDb: Int = 0

    private var format: AudioProcessor.AudioFormat = AudioProcessor.AudioFormat.NOT_SET
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false

    fun setGainDb(db: Int) {
        gainDb = db.coerceIn(0, MAX_GAIN_DB)
    }

    fun getGainDb(): Int = gainDb

    override fun configure(inputFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputFormat.encoding !in SUPPORTED_ENCODINGS) {
            throw AudioProcessor.UnhandledAudioFormatException(inputFormat)
        }
        format = inputFormat
        return inputFormat
    }

    override fun isActive(): Boolean = gainDb > 0 && format != AudioProcessor.AudioFormat.NOT_SET

    override fun queueInput(input: ByteBuffer) {
        val start = input.position()
        val frameBytes = format.bytesPerFrame
        val frames = (input.limit() - start) / frameBytes
        if (frames <= 0 || gainDb <= 0) {
            outputBuffer = input
            return
        }
        val gain = 10f.pow(gainDb / 20f)
        when (format.encoding) {
            C.ENCODING_PCM_16BIT -> {
                var i = start
                repeat(frames) {
                    val s = input.getShort(i).toFloat() / 32768f
                    val v = (shape(s * gain) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                    input.putShort(i, v)
                    i += frameBytes
                }
            }
            C.ENCODING_PCM_24BIT -> {
                var i = start
                repeat(frames) {
                    val raw = (input.get(i).toInt() and 0xFF) or
                        ((input.get(i + 1).toInt() and 0xFF) shl 8) or
                        ((input.get(i + 2).toInt() and 0xFF) shl 16)
                    val signed = if (raw and 0x800000 != 0) raw or -0x1000000 else raw
                    val s = signed.toFloat() / 8388608f
                    val v = (shape(s * gain) * 8388607f).toInt().coerceIn(-8388608, 8388607)
                    input.put(i, (v and 0xFF).toByte())
                    input.put(i + 1, ((v shr 8) and 0xFF).toByte())
                    input.put(i + 2, ((v shr 16) and 0xFF).toByte())
                    i += frameBytes
                }
            }
            C.ENCODING_PCM_32BIT -> {
                var i = start
                repeat(frames) {
                    val s = input.getInt(i).toFloat() / 2147483648f
                    val v = (shape(s * gain) * 2147483647f).toLong().coerceIn(-2147483648L, 2147483647L).toInt()
                    input.putInt(i, v)
                    i += frameBytes
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                var i = start
                repeat(frames) {
                    input.putFloat(i, shape(input.getFloat(i) * gain))
                    i += frameBytes
                }
            }
        }
        input.position(start + frames * frameBytes)
        outputBuffer = input
        outputBuffer.position(start)
        outputBuffer.limit(start + frames * frameBytes)
    }

    override fun queueEndOfStream() {
        inputEnded = true
    }

    override fun getOutput(): ByteBuffer {
        val out = outputBuffer
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        return out
    }

    override fun isEnded(): Boolean = inputEnded && outputBuffer == AudioProcessor.EMPTY_BUFFER

    override fun flush() {
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        inputEnded = false
    }

    override fun reset() {
        flush()
        format = AudioProcessor.AudioFormat.NOT_SET
    }

    private fun shape(x: Float): Float {
        val a = abs(x)
        val limited = KNEE + CEILING * tanh((a - KNEE) / CEILING)
        return if (x < 0f) -limited else limited
    }

    companion object {
        const val MAX_GAIN_DB = 6
        private const val KNEE = 0.88f
        private const val CEILING = 0.11f
        private val SUPPORTED_ENCODINGS = intArrayOf(
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_FLOAT
        )
    }
}
