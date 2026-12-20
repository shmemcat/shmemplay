package io.github.shmemcat.shmemplay.player

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.concurrent.Executor

/**
 * Read-only provider serving downsampled album artwork thumbnails for MediaStore audio items
 * so Android Auto, SystemUI notifications, and music widgets do not rely on deprecated
 * `content://media/<volume>/audio/albumart/<id>` URIs.
 */
class ArtworkContentProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? =
        if (parse(uri) != null) MIME_JPEG else null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("ArtworkContentProvider is read-only")
        }
        val appContext = context?.applicationContext
            ?: throw FileNotFoundException("Provider context unavailable")
        val (volume, mediaId) = parse(uri)
            ?: throw FileNotFoundException("Invalid artwork URI: $uri")
        val bitmap = loadBitmap(appContext, volume, mediaId, DEFAULT_DIMENSION_PX)
            ?: throw FileNotFoundException("No artwork found for $uri")
        val encoded = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            out.toByteArray()
        }
        return openPipeHelper(uri, MIME_JPEG, null, encoded) { output, _, _, _, data ->
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(output).use { stream ->
                    if (data != null) stream.write(data)
                }
            }
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val DEFAULT_AUTHORITY = "io.github.shmemcat.shmemplaylist.artwork"
        private const val PATH_AUDIO = "audio"
        private const val MIME_JPEG = "image/jpeg"
        private const val DEFAULT_DIMENSION_PX = 512
        private const val JPEG_QUALITY = 88
        private val VOLUME_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")

        fun uriFor(
            volume: String,
            mediaId: Long,
            authority: String = DEFAULT_AUTHORITY,
        ): Uri? {
            if (mediaId <= 0L || !VOLUME_PATTERN.matches(volume)) return null
            return Uri.Builder()
                .scheme("content")
                .authority(authority)
                .appendPath(PATH_AUDIO)
                .appendPath(volume)
                .appendPath(mediaId.toString())
                .build()
        }

        internal fun parse(uri: Uri): Pair<String, Long>? {
            if (uri.scheme != "content" || uri.query != null || uri.fragment != null) return null
            val authority = uri.authority ?: return null
            if (!authority.endsWith(".artwork")) return null
            val segments = uri.pathSegments
            if (segments.size != 3 || segments[0] != PATH_AUDIO) return null
            val volume = segments[1]
            if (!VOLUME_PATTERN.matches(volume)) return null
            val mediaId = segments[2].toLongOrNull()?.takeIf { it > 0L } ?: return null
            return volume to mediaId
        }

        internal fun loadBitmap(
            context: Context,
            volume: String,
            mediaId: Long,
            maxDimensionPx: Int = DEFAULT_DIMENSION_PX,
        ): Bitmap? {
            val dim = maxDimensionPx.coerceAtLeast(1)
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Audio.Media.getContentUri(volume)
            } else {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            }
            val trackUri = ContentUris.withAppendedId(collection, mediaId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val thumbnail = runCatching {
                    context.contentResolver.loadThumbnail(trackUri, Size(dim, dim), null)
                }.getOrNull()
                if (thumbnail != null) return thumbnail
            }
            return runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, trackUri)
                    retriever.embeddedPicture?.let { bytes ->
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        var sample = 1
                        while (bounds.outWidth / (sample * 2) >= dim && bounds.outHeight / (sample * 2) >= dim) {
                            sample *= 2
                        }
                        BitmapFactory.decodeByteArray(
                            bytes,
                            0,
                            bytes.size,
                            BitmapFactory.Options().apply { inSampleSize = sample },
                        )
                    }
                } finally {
                    retriever.release()
                }
            }.getOrNull()
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class ArtworkBitmapLoader(
    private val context: Context,
    private val executor: Executor,
    private val fallback: BitmapLoader,
) : BitmapLoader {
    override fun supportsMimeType(mimeType: String): Boolean = fallback.supportsMimeType(mimeType)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = fallback.decodeBitmap(data)

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val parsed = ArtworkContentProvider.parse(uri) ?: return fallback.loadBitmap(uri)
        val future = SettableFuture.create<Bitmap>()
        executor.execute {
            try {
                val bitmap = ArtworkContentProvider.loadBitmap(context, parsed.first, parsed.second)
                if (bitmap != null) {
                    future.set(bitmap)
                } else {
                    future.setException(FileNotFoundException("No artwork found for $uri"))
                }
            } catch (failure: Throwable) {
                future.setException(failure)
            }
        }
        return future
    }
}
