package io.github.shmemcat.shmemplay.player

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class IdentityCheckedDataSourceTest {
    private class StubDataSource : BaseDataSource(false) {
        var opens = 0
        override fun open(dataSpec: DataSpec): Long {
            opens++
            return 0L
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
        override fun getUri(): Uri? = null
        override fun close() = Unit
    }

    private fun registerMediaProvider(
        displayName: String?,
        relativePath: String?,
        queryCount: AtomicInteger,
    ) {
        ShadowContentResolver.registerProviderInternal(
            "media",
            object : ContentProvider() {
                override fun onCreate() = true
                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): MatrixCursor {
                    queryCount.incrementAndGet()
                    val cursor = MatrixCursor(
                        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH),
                    )
                    if (displayName != null) {
                        cursor.addRow(arrayOf<Any?>(displayName, relativePath))
                    }
                    return cursor
                }
                override fun getType(uri: Uri): String? = null
                override fun insert(uri: Uri, values: ContentValues?): Uri? = null
                override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
                override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            },
        )
    }

    @Test
    fun matchingIdentityOpensDelegateAndCachesWithinSameLoad() {
        val queries = AtomicInteger(0)
        registerMediaProvider("track.mp3", "Music/Album/", queries)
        val context = RuntimeEnvironment.getApplication()
        val track = QueueTrack(
            id = "external_primary:42",
            uri = "content://media/external_primary/audio/media/42",
            title = "Track",
            filename = "track.mp3",
            relativePath = "Music/Album",
            mediaId = 42L,
        )
        val delegate = StubDataSource()
        val verified = AtomicBoolean(false)
        val spec = DataSpec(track.uri.toUri())

        IdentityCheckedDataSource(context, track, delegate, verified).open(spec)
        IdentityCheckedDataSource(context, track, delegate, verified).open(spec)

        assertEquals(2, delegate.opens)
        assertEquals(1, queries.get())
    }

    @Test
    fun mismatchedIdentityThrowsMediaIdentityMismatchWithoutOpeningDelegate() {
        val queries = AtomicInteger(0)
        registerMediaProvider("different.mp3", "Music/Other/", queries)
        val context = RuntimeEnvironment.getApplication()
        val track = QueueTrack(
            id = "external_primary:42",
            uri = "content://media/external_primary/audio/media/42",
            title = "Track",
            filename = "track.mp3",
            relativePath = "Music/Album/",
            mediaId = 42L,
        )
        val delegate = StubDataSource()
        try {
            IdentityCheckedDataSource(context, track, delegate).open(DataSpec(track.uri.toUri()))
            fail("Expected MediaIdentityMismatchException")
        } catch (_: MediaIdentityMismatchException) {
            // Expected
        }
        assertEquals(0, delegate.opens)
        assertEquals(1, queries.get())
    }

    @Test
    fun classifiesOnlyMissingOrMismatchedMediaForUnavailableMarking() {
        val mismatch = PlaybackException("mismatch", MediaIdentityMismatchException("changed"), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        val notFound = PlaybackException("missing", FileNotFoundException("gone"), PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        val transientAudio = PlaybackException("audio", IllegalStateException("sink busy"), PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED)
        val permissionDenied = PlaybackException("perm", SecurityException("denied"), PlaybackException.ERROR_CODE_IO_NO_PERMISSION)

        assertTrue(PlaybackService.isMissingOrMismatchedMedia(mismatch))
        assertTrue(PlaybackService.isMissingOrMismatchedMedia(notFound))
        assertFalse(PlaybackService.isMissingOrMismatchedMedia(transientAudio))
        assertFalse(PlaybackService.isMissingOrMismatchedMedia(permissionDenied))
    }
}
