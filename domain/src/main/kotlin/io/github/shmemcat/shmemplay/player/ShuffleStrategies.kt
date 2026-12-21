package io.github.shmemcat.shmemplay.player

import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow
import kotlin.random.Random

enum class ShuffleMode(val label: String) {
    STANDARD("Shuffle"),
    ALBUM("Shuffle albums"),
    SMART("Smart shuffle"),
}

object ShuffleStrategies {
    private const val ARTIST_SPACING_WINDOW = 24

    fun canAlbumShuffle(tracks: List<QueueTrack>): Boolean {
        var firstKey: String? = null
        var hasKnownAlbum = false
        var hasMultipleGroups = false
        for (track in tracks) {
            val albumName = track.album.trim()
            val isKnown = albumName.isNotEmpty() && !albumName.equals("Unknown album", ignoreCase = true)
            if (isKnown) hasKnownAlbum = true
            val key = albumGroupKey(track)
            if (firstKey == null) {
                firstKey = key
            } else if (key != firstKey) {
                hasMultipleGroups = true
            }
            if (hasKnownAlbum && hasMultipleGroups) return true
        }
        return false
    }

    fun canSmartShuffle(tracks: List<QueueTrack>): Boolean = tracks.size >= 2

    fun shuffle(
        tracks: List<QueueTrack>,
        mode: ShuffleMode,
        playCounts: Map<String, Int> = emptyMap(),
        random: Random = Random.Default,
    ): List<QueueTrack> {
        if (tracks.size <= 1) return tracks.toList()
        return when (mode) {
            ShuffleMode.STANDARD -> tracks.shuffled(random)
            ShuffleMode.ALBUM -> albumShuffle(tracks, random)
            ShuffleMode.SMART -> smartShuffle(tracks, playCounts, random)
        }
    }

    /**
     * Groups consecutive/same-album tracks while preserving each album's internal track order,
     * then shuffles the album groups. Unknown-album tracks remain individual items so they
     * don't clump together into one giant group.
     */
    fun albumShuffle(tracks: List<QueueTrack>, random: Random = Random.Default): List<QueueTrack> {
        if (tracks.size <= 1) return tracks.toList()
        val groups = LinkedHashMap<String, MutableList<QueueTrack>>()
        tracks.forEachIndexed { idx, track ->
            val key = albumGroupKey(track, unknownFallbackIndex = idx)
            groups.getOrPut(key) { mutableListOf() }.add(track)
        }
        val shuffledGroups = groups.values.toMutableList().apply { shuffle(random) }
        return buildList(tracks.size) {
            shuffledGroups.forEach { addAll(it) }
        }
    }

    /**
     * Weighted random shuffle that favors less-played / unplayed songs (using Listening Stats)
     * and spaces out consecutive tracks by the same artist.
     */
    fun smartShuffle(
        tracks: List<QueueTrack>,
        playCounts: Map<String, Int>,
        random: Random = Random.Default,
    ): List<QueueTrack> {
        if (tracks.size <= 1) return tracks.toList()
        // Weighted permutation via Efraimidis-Spirakis: score = -ln(u) / weight (smaller score comes first)
        val weighted = tracks.map { track ->
            val key = ListeningTrackKey.fromQueueTrack(track)
            val plays = (playCounts[key] ?: 0).coerceAtLeast(0)
            val weight = 1.0 / (1.0 + plays.toDouble()).pow(0.75)
            val u = random.nextDouble().coerceIn(1e-12, 1.0 - 1e-12)
            val score = -ln(u) / weight
            track to score
        }.sortedBy { it.second }.mapTo(ArrayDeque(tracks.size)) { it.first }

        val result = ArrayList<QueueTrack>(tracks.size)
        var lastArtist: String? = null
        var secondLastArtist: String? = null
        val buffer = ArrayList<QueueTrack>(ARTIST_SPACING_WINDOW)

        while (weighted.isNotEmpty()) {
            val windowSize = minOf(ARTIST_SPACING_WINDOW, weighted.size)
            buffer.clear()
            repeat(windowSize) { buffer.add(weighted.removeFirst()) }

            var chosenIndex = -1
            // First pass: avoid matching either of the last 2 artists
            for (i in buffer.indices) {
                val artist = primaryArtistKey(buffer[i])
                if (artist == null || (artist != lastArtist && artist != secondLastArtist)) {
                    chosenIndex = i
                    break
                }
            }
            // Second pass: at least avoid matching the immediately previous artist
            if (chosenIndex < 0) {
                for (i in buffer.indices) {
                    val artist = primaryArtistKey(buffer[i])
                    if (artist == null || artist != lastArtist) {
                        chosenIndex = i
                        break
                    }
                }
            }
            if (chosenIndex < 0) chosenIndex = 0

            val chosen = buffer.removeAt(chosenIndex)
            result.add(chosen)
            secondLastArtist = lastArtist
            lastArtist = primaryArtistKey(chosen)

            // Push unchosen candidates back to the front in their relative weighted order
            for (i in buffer.lastIndex downTo 0) {
                weighted.addFirst(buffer[i])
            }
        }

        // Repair any tail collisions by swapping with the nearest valid earlier slot
        for (i in 1 until result.size) {
            val curArtist = primaryArtistKey(result[i]) ?: continue
            if (curArtist != primaryArtistKey(result[i - 1])) continue
            val nextArtist = result.getOrNull(i + 1)?.let(::primaryArtistKey)
            for (j in result.lastIndex downTo 0) {
                if (j == i || j == i - 1) continue
                val candArtist = primaryArtistKey(result[j])
                if (candArtist == curArtist || candArtist == nextArtist) continue
                val leftJ = result.getOrNull(j - 1)?.let(::primaryArtistKey)
                val rightJ = result.getOrNull(j + 1)?.let(::primaryArtistKey)
                if (leftJ != curArtist && rightJ != curArtist) {
                    val tmp = result[i]
                    result[i] = result[j]
                    result[j] = tmp
                    break
                }
            }
        }
        return result
    }

    internal fun albumGroupKey(track: QueueTrack, unknownFallbackIndex: Int = -1): String {
        val albumName = track.album.trim()
        val isUnknown = albumName.isEmpty() || albumName.equals("Unknown album", ignoreCase = true)
        if (isUnknown) {
            return if (unknownFallbackIndex >= 0) "unknown:$unknownFallbackIndex:${track.id}" else "unknown:${track.id}"
        }
        return if (track.albumId != null) {
            "albumId:${track.albumId}"
        } else {
            "album:${albumName.lowercase(Locale.ROOT)}"
        }
    }

    private fun primaryArtistKey(track: QueueTrack): String? {
        val raw = track.artist.trim()
        if (raw.isEmpty() || raw.equals("Unknown artist", ignoreCase = true)) return null
        val primary = raw.substringBefore(';').trim()
        return primary.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
    }
}
