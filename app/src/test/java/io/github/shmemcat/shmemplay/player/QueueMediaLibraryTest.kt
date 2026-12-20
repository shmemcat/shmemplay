package io.github.shmemcat.shmemplay.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class QueueMediaLibraryTest {
    private val tracks = (1..30000).map {
        QueueTrack(
            id = "external_primary:$it",
            uri = "content://media/external_primary/audio/media/$it",
            title = "Song $it",
            artist = "Artist",
            album = "Album",
            durationMs = 60000,
            volume = "external_primary",
            mediaId = it.toLong(),
            albumId = 12,
        )
    }

    @Test
    fun largeQueueIsBrowsableWithoutSendingThirtyThousandSongsOverBinder() {
        val book = QueueBook().create("queue", "Library", tracks, tracks[123].id)
        val folders = QueueMediaLibrary.children(book, QueueMediaLibrary.CURRENT)!!
        assertEquals(301, folders.size) // Resume + 300 groups of 100 songs.
        val lastGroup = folders.last()
        val lastSongs = QueueMediaLibrary.children(book, lastGroup.mediaId)!!
        assertEquals(100, lastSongs.size)
        assertEquals("Song 30000", lastSongs.last().mediaMetadata.title)
        assertTrue(lastSongs.all { it.mediaMetadata.isPlayable == true && it.mediaMetadata.isBrowsable == false })
        assertNotNull(QueueMediaLibrary.item(book, lastGroup.mediaId))
        assertEquals(0, QueueMediaLibrary.page(lastSongs, Int.MAX_VALUE, Int.MAX_VALUE).size)
        assertEquals(25, QueueMediaLibrary.page(lastSongs, 3, 25).size)
    }

    @Test
    fun idsRetainQueueIdentityAndRejectForeignUrisAndStaleSelections() {
        val id = QueueMediaLibrary.id("queue/a?", "external_primary:42/#")
        assertEquals(QueueMediaLibrary.Selection("queue/a?", "external_primary:42/#"), QueueMediaLibrary.selection(id))
        assertNull(QueueMediaLibrary.selection("content://media/external_primary/audio/media/42"))
        assertNull(QueueMediaLibrary.selection("shmemplay://queue/a/b/c"))
        assertNull(QueueMediaLibrary.item(QueueBook(), id))
        val missing = tracks.first().copy(unavailable = true)
        val book = QueueBook().create("q", "Queue", listOf(missing, tracks[1]), missing.id)
        assertNull(QueueMediaLibrary.item(book, QueueMediaLibrary.id("q", missing.id)))
        assertEquals(tracks[1].uri, QueueMediaLibrary.item(book, QueueMediaLibrary.id("q"))!!.localConfiguration!!.uri.toString())
    }

    @Test
    fun searchIsBoundedPrefersActiveCopyAndNormalizesAccentsAndApostrophes() {
        val book = QueueBook().create("first", "One", tracks, tracks.first().id)
            .create("second", "Two", tracks, tracks.first().id)
        val results = QueueMediaLibrary.search(book, "artist song")
        assertEquals(100, results.size)
        assertTrue(results.all { QueueMediaLibrary.selection(it.mediaId)!!.queueId == "second" })
        assertTrue(QueueMediaLibrary.search(book, "   ").isEmpty())
        assertEquals("Song 30000", QueueMediaLibrary.search(book, "song 30000").single().mediaMetadata.title)

        val accented = listOf(
            QueueTrack("a", "content://media/external_primary/audio/media/1", "Don't Stop", "Beyoncé", "Renaissance", mediaId = 1),
        )
        val accentedBook = QueueBook().create("q", "Car Drive", accented, "a")
        assertEquals("Don't Stop", QueueMediaLibrary.search(accentedBook, "dont beyonce").single().mediaMetadata.title)
    }

    @Test
    fun metadataIncludesRealTitleArtistDurationAndProviderArtworkUri() {
        val metadata = tracks.first().mediaItem().mediaMetadata
        assertEquals("Song 1", metadata.title)
        assertEquals("Artist", metadata.artist)
        assertEquals(60000L, metadata.durationMs)
        assertEquals(
            "content://io.github.shmemcat.shmemplaylist.artwork/audio/external_primary/1",
            metadata.artworkUri.toString(),
        )
        assertEquals(
            "external_primary" to 1L,
            ArtworkContentProvider.parse(metadata.artworkUri!!),
        )
        val legacyVolume = tracks.first().copy(volume = "external", mediaId = 7L).mediaItem().mediaMetadata
        assertEquals(
            "content://io.github.shmemcat.shmemplaylist.artwork/audio/external/7",
            legacyVolume.artworkUri.toString(),
        )
        assertEquals("Shmemplay", QueueMediaLibrary.item(QueueBook(), QueueMediaLibrary.ROOT)!!.mediaMetadata.title)
        assertTrue(QueueMediaLibrary.children(QueueBook(), QueueMediaLibrary.CURRENT)!!.isEmpty())
    }
}
