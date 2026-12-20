package io.github.shmemcat.shmemplay.playlists

import android.content.ContentProvider
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import io.github.shmemcat.shmemplay.tracks.MediaStoreIdentity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaylistLibraryScannerCacheTest {
    @Test
    fun metadataCacheRoundTripsEmptyAndPopulatedPlaylistsAndIgnoresOtherTrees() {
        val dir = Files.createTempDirectory("playlist-cache-store").toFile()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir() = dir
            override fun getNoBackupFilesDir() = dir
        }
        try {
            val store = PlaylistSnapshotCacheStore(context)
            val entries = listOf(
                CachedPlaylistPaths("content://p/1", "Favorites.m3u", 42L, 1_700_000_000_000L, listOf("Music/A.mp3")),
                CachedPlaylistPaths("content://p/2", "Empty.m3u", 0L, 1_700_000_000_001L, emptyList()),
            )
            store.save("content://tree/one", entries)

            val loaded = PlaylistSnapshotCacheStore(context).load("content://tree/one")
            assertEquals(2, loaded.size)
            assertEquals(listOf("Music/A.mp3"), loaded["content://p/1"]?.normalizedPaths)
            assertEquals(emptyList<String>(), loaded["content://p/2"]?.normalizedPaths)
            assertTrue(PlaylistSnapshotCacheStore(context).load("content://tree/other").isEmpty())

            File(dir, "playlist-snapshot-cache-v1.bin").writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(PlaylistSnapshotCacheStore(context).load("content://tree/one").isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun scannerReusesMetadataCacheAcrossColdInstancesAndRereadsOnMetadataChangeOrForce() = runBlocking {
        val dir = Files.createTempDirectory("playlist-scanner-cache").toFile()
        val authority = "io.github.shmemcat.test.playlistcache"
        val opens = AtomicInteger(0)
        val contents = linkedMapOf(
            "one" to "/storage/emulated/0/Music/One.mp3\n",
            "two" to "/storage/emulated/0/Music/Two.mp3\n",
        )
        val backingDir = File(dir, "saf").apply { mkdirs() }
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?,
            ): Cursor? = null

            override fun getType(uri: Uri): String = "audio/x-mpegurl"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
                opens.incrementAndGet()
                val key = uri.lastPathSegment ?: error("missing-key")
                val file = File(backingDir, "$key.m3u")
                file.writeText(contents.getValue(key))
                val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            }
        }
        provider.attachInfo(
            RuntimeEnvironment.getApplication(),
            ProviderInfo().apply { this.authority = authority },
        )
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir() = dir
            override fun getNoBackupFilesDir() = dir
        }
        try {
            val treeUri = Uri.parse("content://$authority/tree/playlists")
            val docOne = PlaylistDocument(
                Uri.parse("content://$authority/doc/one"),
                "One.m3u",
                "audio/x-mpegurl",
                sizeBytes = contents.getValue("one").toByteArray().size.toLong(),
                lastModifiedMs = 1_700_000_000_100L,
            )
            val docTwo = PlaylistDocument(
                Uri.parse("content://$authority/doc/two"),
                "Two.m3u",
                "audio/x-mpegurl",
                sizeBytes = contents.getValue("two").toByteArray().size.toLong(),
                lastModifiedMs = 1_700_000_000_200L,
            )
            val tracks = listOf(track(1, "One.mp3"), track(2, "Two.mp3"))

            // Cold scan reads both playlists once and populates the disk metadata cache.
            val first = PlaylistLibraryScanner(context).scan(treeUri, listOf(docOne, docTwo), tracks)
            assertTrue("Unexpected warnings: ${first.warnings}", first.warnings.isEmpty())
            assertEquals(2, opens.get())
            assertEquals(listOf("Music/One.mp3"), first.playlists[0].entries.map { it.normalizedPath })
            assertEquals(listOf(tracks[0]), first.playlists[0].resolvedTracks)

            // Fresh scanner instance (simulated cold app open) hits disk cache with 0 SAF reads.
            val second = PlaylistLibraryScanner(context).scan(treeUri, listOf(docOne, docTwo), tracks)
            assertEquals(2, opens.get())
            assertEquals(listOf(tracks[1]), second.playlists[1].resolvedTracks)

            // Updating docTwo metadata forces a reread of ONLY docTwo.
            contents["two"] = "/storage/emulated/0/Music/One.mp3\n/storage/emulated/0/Music/Two.mp3\n"
            val updatedDocTwo = docTwo.copy(
                sizeBytes = contents.getValue("two").toByteArray().size.toLong(),
                lastModifiedMs = 1_700_000_000_300L,
            )
            val third = PlaylistLibraryScanner(context).scan(treeUri, listOf(docOne, updatedDocTwo), tracks)
            assertEquals(3, opens.get())
            assertEquals(2, third.playlists[1].entries.size)

            // Missing metadata always reads from SAF rather than assuming unchanged.
            val noMetaDocOne = docOne.copy(sizeBytes = null, lastModifiedMs = null)
            PlaylistLibraryScanner(context).scan(treeUri, listOf(noMetaDocOne, updatedDocTwo), tracks)
            assertEquals(4, opens.get())

            // Subset scan with pruneMissing = false does not evict docTwo from cache.
            PlaylistLibraryScanner(context).scan(treeUri, listOf(docOne), tracks, forceRead = true, pruneMissing = false)
            assertEquals(5, opens.get())
            PlaylistLibraryScanner(context).scan(treeUri, listOf(docOne, updatedDocTwo), tracks)
            assertEquals(5, opens.get())

            // Explicit forceRead = true rereads every playlist.
            PlaylistLibraryScanner(context).scan(treeUri, listOf(docOne, updatedDocTwo), tracks, forceRead = true)
            assertEquals(7, opens.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun track(id: Long, displayName: String) = LibraryTrack(
        identity = MediaStoreIdentity("external_primary", id),
        contentUri = Uri.parse("content://media/external_primary/audio/media/$id"),
        displayName = displayName,
        relativePath = "Music/",
        title = displayName.substringBeforeLast('.'),
        artist = "Artist",
        album = "Album",
        genre = "Rock",
        durationMs = 120_000,
        albumId = 1,
    )
}
