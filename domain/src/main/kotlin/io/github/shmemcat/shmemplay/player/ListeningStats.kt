package io.github.shmemcat.shmemplay.player

import io.github.shmemcat.shmemplay.domain.Artists
import io.github.shmemcat.shmemplay.domain.PhonePathV1
import java.util.Locale

object ListeningTrackKey {
    fun fromParts(
        volume: String,
        relativePath: String?,
        filename: String,
        stableId: String,
    ): String {
        val canonical = if (
            (volume.equals("external_primary", true) || volume.equals("external", true)) &&
            !relativePath.isNullOrBlank() &&
            filename.isNotBlank()
        ) {
            PhonePathV1.normalize("$relativePath/$filename")
        } else {
            null
        }
        return if (!canonical.isNullOrBlank()) "path:$canonical" else "id:$stableId"
    }

    fun fromQueueTrack(track: QueueTrack): String =
        fromParts(track.volume, track.relativePath, track.filename, track.id)
}

data class RecordedPlayEvent(
    val track: QueueTrack,
    val listenedMs: Long,
)

data class RecordedSkipEvent(
    val track: QueueTrack,
    val withinEarlyThreshold: Boolean,
    val withinFirstHalf: Boolean,
)

data class EndTransitionEvents(
    val recordedPlay: RecordedPlayEvent? = null,
    val recordedSkip: RecordedSkipEvent? = null,
)

/**
 * O(1) in-memory session tracker for plays ("listened to most of the song") and early manual skips.
 * Tracks cumulative natural listening time so scrubbing does not fake plays, while restarting via
 * Previous/Repeat starts a fresh listen that can earn another play count.
 */
class ListeningSessionTracker(
    private val earlySkipThresholdMs: Long = EARLY_SKIP_THRESHOLD_MS,
    private val playCompletionRatio: Double = PLAY_COMPLETION_RATIO,
    private val unknownDurationPlayMs: Long = UNKNOWN_DURATION_PLAY_MS,
    private val maxNaturalTickDeltaMs: Long = MAX_NATURAL_TICK_DELTA_MS,
) {
    private var activeQueueId: String? = null
    private var activeTrackId: String? = null
    private var lastPositionMs: Long = 0L
    private var listenedMs: Long = 0L
    private var playRecorded: Boolean = false

    fun observe(
        queueId: String?,
        track: QueueTrack?,
        positionMs: Long,
        playing: Boolean,
    ): RecordedPlayEvent? {
        val clampedPos = positionMs.coerceAtLeast(0L)
        if (queueId == null || track == null) {
            reset(null, null, 0L)
            return null
        }
        if (queueId != activeQueueId || track.id != activeTrackId) {
            reset(queueId, track.id, clampedPos)
            return null
        }

        if (playing) {
            val delta = clampedPos - lastPositionMs
            if (delta in 1L..maxNaturalTickDeltaMs) {
                listenedMs += delta
            } else if (playRecorded && clampedPos < lastPositionMs && clampedPos <= RESTART_WINDOW_MS) {
                // User restarted the song (e.g. via Previous or seeking back to the start) after already earning a play.
                listenedMs = 0L
                playRecorded = false
            }
        } else if (playRecorded && clampedPos < lastPositionMs && clampedPos <= RESTART_WINDOW_MS) {
            listenedMs = 0L
            playRecorded = false
        }

        lastPositionMs = clampedPos

        if (!playRecorded && hasReachedPlayThreshold(track.durationMs, listenedMs)) {
            playRecorded = true
            return RecordedPlayEvent(track, recordedDurationMs(track, listenedMs))
        }
        return null
    }

    /** Called when Previous restarts the active song back to 0s. */
    fun onTrackRestarted() {
        listenedMs = 0L
        playRecorded = false
        lastPositionMs = 0L
    }

    fun onAdvance(
        queueId: String?,
        track: QueueTrack?,
        positionMs: Long,
        playing: Boolean,
        manualNext: Boolean,
        transitioned: Boolean,
    ): EndTransitionEvents {
        if (queueId == null || track == null) {
            if (transitioned) reset(null, null, 0L)
            return EndTransitionEvents()
        }

        val clampedPos = positionMs.coerceAtLeast(0L)
        val observedPlay = observe(queueId, track, clampedPos, playing)
        var recordedPlay = observedPlay
        var recordedSkip: RecordedSkipEvent? = null

        if (manualNext) {
            if (transitioned && playing && !playRecorded) {
                val duration = track.durationMs
                val halfMs = if (duration > 0L) duration / 2L else 0L
                val withinFirstHalf = if (duration > 0L) {
                    clampedPos < halfMs && listenedMs < halfMs
                } else {
                    clampedPos <= earlySkipThresholdMs && listenedMs <= earlySkipThresholdMs
                }
                val withinEarly = withinFirstHalf &&
                    clampedPos <= earlySkipThresholdMs &&
                    listenedMs <= earlySkipThresholdMs
                if (withinFirstHalf || withinEarly) {
                    recordedSkip = RecordedSkipEvent(
                        track = track,
                        withinEarlyThreshold = withinEarly,
                        withinFirstHalf = true,
                    )
                }
            }
        } else {
            // Natural end-of-song: count if not already recorded and the user actually listened to at least half.
            if (!playRecorded) {
                val minNaturalEndMs = if (track.durationMs > 0L) {
                    (track.durationMs * NATURAL_END_MIN_RATIO).toLong().coerceAtLeast(1L)
                } else {
                    1L
                }
                if (listenedMs >= minNaturalEndMs) {
                    playRecorded = true
                    recordedPlay = RecordedPlayEvent(track, recordedDurationMs(track, listenedMs))
                }
            }
        }

        if (transitioned) {
            reset(null, null, 0L)
        }
        return EndTransitionEvents(recordedPlay = recordedPlay, recordedSkip = recordedSkip)
    }

    private fun recordedDurationMs(track: QueueTrack, accumulatedMs: Long): Long =
        if (track.durationMs > 0L) track.durationMs else accumulatedMs.coerceAtLeast(0L)

    private fun hasReachedPlayThreshold(durationMs: Long, accumulatedMs: Long): Boolean {
        val threshold = if (durationMs > 0L) {
            (durationMs * playCompletionRatio).toLong().coerceAtLeast(1_000L)
        } else {
            unknownDurationPlayMs
        }
        return accumulatedMs >= threshold
    }

    private fun reset(queueId: String?, trackId: String?, positionMs: Long) {
        activeQueueId = queueId
        activeTrackId = trackId
        lastPositionMs = positionMs
        listenedMs = 0L
        playRecorded = false
    }

    companion object {
        const val EARLY_SKIP_THRESHOLD_MS = 10_000L
        const val PLAY_COMPLETION_RATIO = 0.65
        const val NATURAL_END_MIN_RATIO = 0.50
        const val UNKNOWN_DURATION_PLAY_MS = 30_000L
        const val MAX_NATURAL_TICK_DELTA_MS = 5_000L
        const val RESTART_WINDOW_MS = 5_000L
    }
}

data class MonthlyPlayRecord(
    val yearMonth: Int,
    val trackKey: String,
    val title: String,
    val artist: String,
    val album: String,
    val playCount: Int,
    val listenedMs: Long,
    val lastPlayedAtEpochMs: Long,
)

data class RankedSongStat(
    val trackKey: String,
    val title: String,
    val artist: String,
    val album: String,
    val playCount: Int,
    val listenedMs: Long,
    val lastPlayedAtEpochMs: Long,
)

data class RankedArtistStat(
    val artist: String,
    val playCount: Int,
    val listenedMs: Long,
    val uniqueSongs: Int,
)

data class WrappedSummary(
    val totalPlays: Int,
    val totalListenedMs: Long,
    val uniqueSongs: Int,
    val uniqueArtists: Int,
    val topSongs: List<RankedSongStat>,
    val topArtists: List<RankedArtistStat>,
)

object WrappedAggregator {
    fun aggregate(records: List<MonthlyPlayRecord>): WrappedSummary {
        if (records.isEmpty()) {
            return WrappedSummary(0, 0L, 0, 0, emptyList(), emptyList())
        }

        data class SongAccum(
            var title: String,
            var artist: String,
            var album: String,
            var plays: Int,
            var listenedMs: Long,
            var lastPlayedAt: Long,
        )

        val songsByKey = linkedMapOf<String, SongAccum>()
        for (record in records) {
            if (record.playCount <= 0) continue
            val existing = songsByKey[record.trackKey]
            if (existing == null) {
                songsByKey[record.trackKey] = SongAccum(
                    title = record.title,
                    artist = record.artist,
                    album = record.album,
                    plays = record.playCount,
                    listenedMs = record.listenedMs,
                    lastPlayedAt = record.lastPlayedAtEpochMs,
                )
            } else {
                existing.plays += record.playCount
                existing.listenedMs += record.listenedMs
                if (record.lastPlayedAtEpochMs >= existing.lastPlayedAt) {
                    existing.lastPlayedAt = record.lastPlayedAtEpochMs
                    if (record.title.isNotBlank()) existing.title = record.title
                    if (record.artist.isNotBlank()) existing.artist = record.artist
                    if (record.album.isNotBlank()) existing.album = record.album
                }
            }
        }

        val rankedSongs = songsByKey.entries
            .map { (key, acc) ->
                RankedSongStat(
                    trackKey = key,
                    title = acc.title.ifBlank { "Unknown title" },
                    artist = acc.artist.ifBlank { "Unknown artist" },
                    album = acc.album,
                    playCount = acc.plays,
                    listenedMs = acc.listenedMs,
                    lastPlayedAtEpochMs = acc.lastPlayedAt,
                )
            }
            .sortedWith(
                compareByDescending<RankedSongStat> { it.playCount }
                    .thenByDescending { it.listenedMs }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title },
            )

        data class ArtistAccum(
            val displayName: String,
            var plays: Int = 0,
            var listenedMs: Long = 0L,
            val trackKeys: MutableSet<String> = hashSetOf(),
        )

        val artistsByKey = linkedMapOf<String, ArtistAccum>()
        for (song in rankedSongs) {
            val names = Artists.split(song.artist)
            for (name in names) {
                val normalized = name.lowercase(Locale.ROOT)
                val acc = artistsByKey.getOrPut(normalized) { ArtistAccum(displayName = name) }
                acc.plays += song.playCount
                acc.listenedMs += song.listenedMs
                acc.trackKeys += song.trackKey
            }
        }

        val rankedArtists = artistsByKey.values
            .map { acc ->
                RankedArtistStat(
                    artist = acc.displayName,
                    playCount = acc.plays,
                    listenedMs = acc.listenedMs,
                    uniqueSongs = acc.trackKeys.size,
                )
            }
            .sortedWith(
                compareByDescending<RankedArtistStat> { it.playCount }
                    .thenByDescending { it.listenedMs }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.artist },
            )

        return WrappedSummary(
            totalPlays = rankedSongs.sumOf { it.playCount },
            totalListenedMs = rankedSongs.sumOf { it.listenedMs },
            uniqueSongs = rankedSongs.size,
            uniqueArtists = rankedArtists.size,
            topSongs = rankedSongs,
            topArtists = rankedArtists,
        )
    }
}

data class SkippedTrackCsvRow(
    val rank: Int,
    val earlySkipCount: Int,
    val firstHalfSkipCount: Int,
    val playCount: Int,
    val title: String,
    val artist: String,
    val album: String,
    val filename: String,
    val canonicalPath: String,
    val playlists: List<String>,
    val lastSkippedAtIso: String,
    val inLibrary: Boolean,
)

object ListeningStatsCsv {
    private const val HEADER =
        "rank,early_skip_count,first_half_skip_count,play_count,title,artist,album,filename,canonical_path,playlists,last_skipped_at,in_library"

    fun formatSkippedTracks(rows: List<SkippedTrackCsvRow>): String = buildString {
        append(HEADER)
        append('\n')
        for (row in rows) {
            append(row.rank)
            append(',')
            append(row.earlySkipCount)
            append(',')
            append(row.firstHalfSkipCount)
            append(',')
            append(row.playCount)
            append(',')
            append(escape(row.title))
            append(',')
            append(escape(row.artist))
            append(',')
            append(escape(row.album))
            append(',')
            append(escape(row.filename))
            append(',')
            append(escape(row.canonicalPath))
            append(',')
            append(escape(row.playlists.joinToString("; ")))
            append(',')
            append(escape(row.lastSkippedAtIso))
            append(',')
            append(row.inLibrary)
            append('\n')
        }
    }

    internal fun escape(value: String): String {
        val needsQuotes = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (!needsQuotes) value else "\"${value.replace("\"", "\"\"")}\""
    }
}
