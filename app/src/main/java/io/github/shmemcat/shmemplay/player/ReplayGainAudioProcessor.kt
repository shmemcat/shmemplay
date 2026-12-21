package io.github.shmemcat.shmemplay.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Media3 PCM gain processor for ReplayGain loudness normalization.
 * Ramps gain smoothly over ~20ms to avoid clicks on live toggles or track changes.
 */
@UnstableApi
class ReplayGainAudioProcessor : BaseAudioProcessor() {
    @Volatile
    private var targetGain: Float = 1.0f

    private var currentGain: Float = 1.0f
    private var rampStepPerFrame: Float = 0.002f

    fun setGain(linearGain: Float) {
        targetGain = linearGain.coerceIn(0.01f, 8.0f)
    }

    fun currentTargetGain(): Float = targetGain

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val rampFrames = (inputAudioFormat.sampleRate * 0.020f).coerceAtLeast(64f)
        rampStepPerFrame = 1.0f / rampFrames
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val target = targetGain
        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)

        if (abs(target - 1.0f) < 1e-4f && abs(currentGain - 1.0f) < 1e-4f) {
            currentGain = 1.0f
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val out = replaceOutputBuffer(remaining)
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> {
                val frameBytes = channels * 2
                val frames = remaining / frameBytes
                var g = currentGain
                val step = rampStepPerFrame
                repeat(frames) {
                    g = stepGain(g, target, step)
                    repeat(channels) {
                        val sample = inputBuffer.short.toFloat() * g
                        val clamped = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        out.putShort(clamped.toShort())
                    }
                }
                while (inputBuffer.hasRemaining()) out.put(inputBuffer.get())
                currentGain = g
            }
            C.ENCODING_PCM_FLOAT -> {
                val frameBytes = channels * 4
                val frames = remaining / frameBytes
                var g = currentGain
                val step = rampStepPerFrame
                repeat(frames) {
                    g = stepGain(g, target, step)
                    repeat(channels) {
                        val sample = (inputBuffer.float * g).coerceIn(-1.0f, 1.0f)
                        out.putFloat(sample)
                    }
                }
                while (inputBuffer.hasRemaining()) out.put(inputBuffer.get())
                currentGain = g
            }
            else -> {
                out.put(inputBuffer)
            }
        }
        out.flip()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onFlush() {
        currentGain = targetGain
    }

    override fun onReset() {
        currentGain = 1.0f
    }

    private fun stepGain(current: Float, target: Float, step: Float): Float {
        val diff = target - current
        if (abs(diff) <= step) return target
        return if (diff > 0f) current + step else current - step
    }
}
