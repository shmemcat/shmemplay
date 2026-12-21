package io.github.shmemcat.shmemplay.domain

import kotlin.math.pow

data class ReplayGainData(
    val trackGainDb: Float? = null,
    val trackPeak: Float? = null,
    val albumGainDb: Float? = null,
    val albumPeak: Float? = null,
) {
    val hasAny: Boolean get() = trackGainDb != null || albumGainDb != null

    fun mergedWith(other: ReplayGainData): ReplayGainData = ReplayGainData(
        trackGainDb = trackGainDb ?: other.trackGainDb,
        trackPeak = trackPeak ?: other.trackPeak,
        albumGainDb = albumGainDb ?: other.albumGainDb,
        albumPeak = albumPeak ?: other.albumPeak,
    )
}

enum class ReplayGainMode(val label: String) {
    TRACK("Track"),
    ALBUM("Album"),
    SMART("Smart (album in order, else track)"),
}

object ReplayGainParser {
    private val gainRegex = Regex("""^\s*([+-]?\d+(?:\.\d+)?)\s*(?:dB)?\s*$""", RegexOption.IGNORE_CASE)

    fun parseGainDb(raw: String?): Float? {
        if (raw.isNullOrBlank()) return null
        val match = gainRegex.matchEntire(raw) ?: return null
        val value = match.groupValues[1].toFloatOrNull() ?: return null
        return value.takeIf { it.isFinite() && it in -60f..60f }
    }

    fun parsePeak(raw: String?): Float? {
        if (raw.isNullOrBlank()) return null
        val value = raw.trim().toFloatOrNull() ?: return null
        return value.takeIf { it.isFinite() && it > 0f && it <= 10f }
    }

    /**
     * Opus R128_*_GAIN tags store Q7.8 fixed-point dB referenced to -23 LUFS.
     * Add +5 dB to align with ReplayGain's -18 LUFS reference level.
     */
    fun parseR128GainDb(raw: String?): Float? {
        if (raw.isNullOrBlank()) return null
        val q78 = raw.trim().toIntOrNull() ?: return null
        val db = (q78 / 256f) + 5f
        return db.takeIf { it.isFinite() && it in -60f..60f }
    }

    internal class Builder {
        var trackGainDb: Float? = null
        var trackPeak: Float? = null
        var albumGainDb: Float? = null
        var albumPeak: Float? = null
        private var r128TrackGainDb: Float? = null
        private var r128AlbumGainDb: Float? = null

        fun accept(key: String, rawValue: String) {
            when (key.trim().uppercase()) {
                "REPLAYGAIN_TRACK_GAIN" -> parseGainDb(rawValue)?.let { trackGainDb = it }
                "REPLAYGAIN_TRACK_PEAK" -> parsePeak(rawValue)?.let { trackPeak = it }
                "REPLAYGAIN_ALBUM_GAIN" -> parseGainDb(rawValue)?.let { albumGainDb = it }
                "REPLAYGAIN_ALBUM_PEAK" -> parsePeak(rawValue)?.let { albumPeak = it }
                "R128_TRACK_GAIN" -> parseR128GainDb(rawValue)?.let { r128TrackGainDb = it }
                "R128_ALBUM_GAIN" -> parseR128GainDb(rawValue)?.let { r128AlbumGainDb = it }
            }
        }

        fun build(): ReplayGainData = ReplayGainData(
            trackGainDb = trackGainDb ?: r128TrackGainDb,
            trackPeak = trackPeak,
            albumGainDb = albumGainDb ?: r128AlbumGainDb,
            albumPeak = albumPeak,
        )
    }
}

object ReplayGainCalculator {
    const val MIN_GAIN_DB = -24f
    const val MAX_GAIN_DB = 18f

    fun computeLinearGain(
        enabled: Boolean,
        data: ReplayGainData?,
        mode: ReplayGainMode,
        isAlbumContext: Boolean,
        preampDb: Float,
        fallbackGainDb: Float,
        preventClipping: Boolean,
    ): Float {
        if (!enabled) return 1.0f
        val useAlbum = mode == ReplayGainMode.ALBUM || (mode == ReplayGainMode.SMART && isAlbumContext)
        val selectedGain: Float?
        val selectedPeak: Float?
        if (useAlbum) {
            if (data?.albumGainDb != null) {
                selectedGain = data.albumGainDb
                selectedPeak = data.albumPeak ?: data.trackPeak
            } else {
                selectedGain = data?.trackGainDb
                selectedPeak = data?.trackPeak
            }
        } else {
            if (data?.trackGainDb != null) {
                selectedGain = data.trackGainDb
                selectedPeak = data.trackPeak
            } else {
                selectedGain = data?.albumGainDb
                selectedPeak = data?.albumPeak
            }
        }

        val totalDb = ((selectedGain ?: fallbackGainDb) + preampDb).coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        var linear = 10.0.pow(totalDb / 20.0).toFloat()
        if (preventClipping && selectedPeak != null && selectedPeak > 0f && linear * selectedPeak > 1.0f) {
            linear = 1.0f / selectedPeak
        }
        return linear.coerceIn(0.01f, 8.0f)
    }
}
