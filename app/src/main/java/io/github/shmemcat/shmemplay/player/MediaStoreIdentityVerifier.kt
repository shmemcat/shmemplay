package io.github.shmemcat.shmemplay.player

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.net.toUri
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import java.io.IOException

/** Thrown when a saved MediaStore URI is missing or has been reassigned to a different audio file. */
class MediaIdentityMismatchException(message: String) : IOException(message)

/** MediaStore can reuse numeric IDs after a database rebuild. Verify filename and path before opening/mutating. */
object MediaStoreIdentityVerifier {
    fun matches(
        context: Context,
        uri: Uri,
        expectedDisplayName: String,
        expectedRelativePath: String?,
    ): Boolean {
        val columns = if (Build.VERSION.SDK_INT >= 29) {
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH)
        } else {
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        }
        return context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            cursor.moveToFirst() &&
                cursor.getString(0) == expectedDisplayName &&
                (
                    Build.VERSION.SDK_INT < 29 ||
                        expectedRelativePath == null ||
                        cursor.getString(1)?.trim('/') == expectedRelativePath.trim('/')
                    )
        } ?: false
    }

    fun matches(context: Context, track: QueueTrack): Boolean =
        matches(context, track.uri.toUri(), track.filename, track.relativePath)

    fun matches(context: Context, track: LibraryTrack): Boolean =
        matches(context, track.contentUri, track.displayName, track.relativePath)
}
