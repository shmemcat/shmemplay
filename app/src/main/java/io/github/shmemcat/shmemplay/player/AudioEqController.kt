package io.github.shmemcat.shmemplay.player

import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.os.Build
import kotlin.math.abs

/**
 * Applies 10-band EQ + pre-gain + gentle anti-clipping limiter to an ExoPlayer audio session.
 * Uses Android DynamicsProcessing on API 28+ and falls back to Android Equalizer on API 26-27.
 */
internal class AudioEqController {
    private var attachedSessionId: Int = 0
    private var dynamics: DynamicsProcessing? = null
    private var legacyEq: Equalizer? = null

    fun apply(audioSessionId: Int, enabled: Boolean, profile: EqProfile) {
        if (!enabled) {
            release()
            return
        }
        if (audioSessionId <= 0) return
        val normalized = profile.normalized()
        if (attachedSessionId != audioSessionId || (dynamics == null && legacyEq == null)) {
            release()
            attachedSessionId = audioSessionId
            initEffect(audioSessionId)
        }
        applyProfileToEffect(normalized)
    }

    fun release() {
        runCatching { dynamics?.enabled = false }
        runCatching { dynamics?.release() }
        dynamics = null
        runCatching { legacyEq?.enabled = false }
        runCatching { legacyEq?.release() }
        legacyEq = null
        attachedSessionId = 0
    }

    private fun initEffect(audioSessionId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val bandCount = EqProfile.EQ_BAND_FREQUENCIES_HZ.size
                val config = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2,
                    true,
                    bandCount,
                    false,
                    0,
                    false,
                    0,
                    true,
                ).build()
                val dp = DynamicsProcessing(0, audioSessionId, config)
                val eq = DynamicsProcessing.Eq(true, true, bandCount)
                EqProfile.EQ_BAND_FREQUENCIES_HZ.forEachIndexed { index, freq ->
                    eq.getBand(index).apply {
                        isEnabled = true
                        cutoffFrequency = freq.toFloat()
                        gain = 0f
                    }
                }
                dp.setPreEqAllChannelsTo(eq)
                val limiter = DynamicsProcessing.Limiter(true, true, 0, 1.0f, 60.0f, 10.0f, -0.5f, 0.0f)
                dp.setLimiterAllChannelsTo(limiter)
                dp.enabled = true
                dynamics = dp
            }.onFailure {
                dynamics = null
                initLegacyEqualizer(audioSessionId)
            }
        } else {
            initLegacyEqualizer(audioSessionId)
        }
    }

    private fun initLegacyEqualizer(audioSessionId: Int) {
        runCatching {
            val eq = Equalizer(0, audioSessionId)
            eq.enabled = true
            legacyEq = eq
        }.onFailure {
            legacyEq = null
        }
    }

    private fun applyProfileToEffect(profile: EqProfile) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val dp = dynamics
            if (dp != null) {
                runCatching {
                    val bandCount = EqProfile.EQ_BAND_FREQUENCIES_HZ.size
                    val eq = DynamicsProcessing.Eq(true, true, bandCount)
                    EqProfile.EQ_BAND_FREQUENCIES_HZ.forEachIndexed { index, freq ->
                        eq.getBand(index).apply {
                            isEnabled = true
                            cutoffFrequency = freq.toFloat()
                            gain = profile.bandGainsDb.getOrElse(index) { 0f }
                        }
                    }
                    dp.setPreEqAllChannelsTo(eq)
                    dp.setInputGainAllChannelsTo(profile.preGainDb)
                    dp.enabled = true
                }
                return
            }
        }
        val eq = legacyEq ?: return
        runCatching {
            val range = eq.bandLevelRange
            val minMb = range[0].toInt()
            val maxMb = range[1].toInt()
            val numBands = eq.numberOfBands.toInt()
            for (band in 0 until numBands) {
                val centerHz = eq.getCenterFreq(band.toShort()) / 1000
                val nearestIdx = EqProfile.EQ_BAND_FREQUENCIES_HZ.indices.minByOrNull {
                    abs(EqProfile.EQ_BAND_FREQUENCIES_HZ[it] - centerHz)
                } ?: 0
                val db = profile.bandGainsDb.getOrElse(nearestIdx) { 0f } + profile.preGainDb
                val mb = (db * 100f).toInt().coerceIn(minMb, maxMb).toShort()
                eq.setBandLevel(band.toShort(), mb)
            }
            eq.enabled = true
        }
    }
}
