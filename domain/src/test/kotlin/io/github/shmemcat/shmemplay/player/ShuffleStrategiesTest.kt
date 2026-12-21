package io.github.shmemcat.shmemplay.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ShuffleStrategiesTest {

    private fun track(
        id: String,
        artist: String,
        album: String,
        albumId: Long? = null,
    ) = QueueTrack(
        id = id,
        uri = "content://media/$id",
        title = "Title $id",
        artist = artist,
        album = album,
        filename = "$id.mp3",
        relativePath = "Music/",
        albumId = albumId,
    )

    @Test
    fun albumShuffleKeepsEachAlbumsTracksTogetherInOrder() {
        val tracks = listOf(
            track("a1", "Artist A", "Album A", 1L),
            track("a2", "Artist A", "Album A", 1L),
            track("a3", "Artist A", "Album A", 1L),
            track("b1", "Artist B", "Album B", 2L),
            track("b2", "Artist B", "Album B", 2L),
            track("c1", "Artist C", "Album C", 3L),
            track("c2", "Artist C", "Album C", 3L),
        )
        assertTrue(ShuffleStrategies.canAlbumShuffle(tracks))
        assertFalse(ShuffleStrategies.canAlbumShuffle(tracks.take(3)))

        val shuffled = ShuffleStrategies.albumShuffle(tracks, Random(42))
        assertEquals(tracks.size, shuffled.size)
        assertEquals(tracks.map { it.id }.toSet(), shuffled.map { it.id }.toSet())

        // Verify each album's tracks stay contiguous and in exact original order
        for (prefix in listOf("a", "b", "c")) {
            val indices = shuffled.mapIndexedNotNull { idx, t -> if (t.id.startsWith(prefix)) idx else null }
            val expectedOrder = tracks.filter { it.id.startsWith(prefix) }.map { it.id }
            assertEquals(expectedOrder, indices.map { shuffled[it].id })
            for (i in 1 until indices.size) {
                assertEquals("Album $prefix should stay contiguous", indices[i - 1] + 1, indices[i])
            }
        }
    }

    @Test
    fun smartShuffleAvoidsBackToBackSameArtistAndFavorsUnplayedTracks() {
        val tracks = (1..30).map { idx ->
            val artist = "Artist ${(idx % 5) + 1}"
            track("t$idx", artist, "Album $idx", idx.toLong())
        }
        val playCounts = tracks.associate { t ->
            val num = t.id.removePrefix("t").toInt()
            // Tracks 1..15 heavily played; 16..30 never played
            ListeningTrackKey.fromQueueTrack(t) to if (num <= 15) 50 else 0
        }

        var unplayedInFirstTen = 0
        val trials = 25
        repeat(trials) { seed ->
            val result = ShuffleStrategies.smartShuffle(tracks, playCounts, Random(seed))
            assertEquals(tracks.size, result.size)
            assertEquals(tracks.map { it.id }.toSet(), result.map { it.id }.toSet())
            // No consecutive duplicate artists when 5 distinct artists have equal counts
            for (i in 1 until result.size) {
                assertFalse(
                    "Back-to-back artist at $i: ${result[i].artist}",
                    result[i].artist == result[i - 1].artist,
                )
            }
            unplayedInFirstTen += result.take(10).count { it.id.removePrefix("t").toInt() > 15 }
        }
        // Unplayed songs should appear significantly more often in the top 10 than 50/50
        assertTrue("Expected unplayed bias, got $unplayedInFirstTen / ${trials * 10}", unplayedInFirstTen > trials * 6)
    }

    @Test
    fun albumShuffleDisabledWhenAllTracksHaveUnknownAlbum() {
        val unknowns = listOf(
            track("u1", "Artist 1", "Unknown album", null),
            track("u2", "Artist 2", "", null),
            track("u3", "Artist 3", "Unknown album", null),
        )
        assertFalse(ShuffleStrategies.canAlbumShuffle(unknowns))
    }

    @Test
    fun queueShuffledWithAlbumFinishesCurrentAlbumAndRestoresSourceOrderOnUnshuffle() {
        val tracks = listOf(
            track("a1", "Artist A", "Album A", 1L),
            track("a2", "Artist A", "Album A", 1L),
            track("a3", "Artist A", "Album A", 1L),
            track("b1", "Artist B", "Album B", 2L),
            track("b2", "Artist B", "Album B", 2L),
            track("c1", "Artist C", "Album C", 3L),
        )
        val originalSourceOrder = listOf("c1", "a2", "b1", "a1", "b2", "a3")
        val book = QueueBook().createShuffledWith(
            id = "q1",
            name = "Playlist",
            tracks = tracks,
            mode = ShuffleMode.ALBUM,
            random = Random(7),
            sourceOrder = originalSourceOrder,
        )
        // Turning shuffle off must restore exact playlist order, not album-sorted order
        val unshuffled = book.queues.single().shuffled(false)
        assertEquals(originalSourceOrder, unshuffled.entries.map { it.id })

        // Switching an unshuffled queue at a2 to ALBUM shuffle keeps a3 immediately after a2
        val activeAtA2 = MusicQueue("q2", "Q2", 1L, tracks, currentId = "a2")
        val albumShuffled = activeAtA2.shuffledWith(ShuffleMode.ALBUM, random = Random(9))
        assertEquals("a2", albumShuffled.entries[0].id)
        assertEquals("a3", albumShuffled.entries[1].id)
        assertEquals(tracks.map { it.id }.toSet(), albumShuffled.entries.map { it.id }.toSet())
    }
}
