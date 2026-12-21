package io.github.shmemcat.shmemplay.tracks

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import io.github.shmemcat.shmemplay.domain.Artists
import io.github.shmemcat.shmemplay.domain.AudioTextTags
import io.github.shmemcat.shmemplay.domain.Genres
import io.github.shmemcat.shmemplay.domain.PRIMARY_STORAGE_ROOT
import io.github.shmemcat.shmemplay.domain.PhonePathV1
import io.github.shmemcat.shmemplay.domain.ReplayGainData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

data class LibraryTrack(
    val identity: MediaStoreIdentity,
    val contentUri: Uri,
    val displayName: String,
    val relativePath: String?,
    val title: String,
    val artist: String,
    val album: String,
    val genre: String,
    val durationMs: Long,
    val albumId: Long?,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val replayGain: ReplayGainData? = null,
) {
    val genres: List<String> get() = Genres.split(genre)
    val artists: List<String> get() = Artists.split(artist)
    val stableId: String = "${identity.volumeName}:${identity.mediaId}"
    val folderRoot: String get() = relativePath
        ?.trim('/')
        ?.substringBefore('/')
        ?.takeIf(String::isNotBlank)
        ?: "Unknown folder"

    @Volatile
    private var cachedCanonicalPath: Any? = UNINITIALIZED_CANONICAL_PATH

    val canonicalPlaylistPath: String?
        get() {
            val cached = cachedCanonicalPath
            if (cached !== UNINITIALIZED_CANONICAL_PATH) return cached as String?
            val computed = if (
                identity.volumeName.equals("external_primary", true) ||
                identity.volumeName.equals("external", true)
            ) {
                relativePath?.takeIf(String::isNotBlank)?.let {
                    PhonePathV1.normalize("$it/$displayName")
                }
            } else {
                null
            }
            cachedCanonicalPath = computed
            return computed
        }

    private companion object {
        val UNINITIALIZED_CANONICAL_PATH = Any()
    }
}

sealed interface MusicLibraryResult {
    data class Success(val tracks: List<LibraryTrack>) : MusicLibraryResult
    data object PermissionRequired : MusicLibraryResult
    data class Failed(val reason: String) : MusicLibraryResult
}

interface MusicLibraryRepository {
    suspend fun loadAll(): MusicLibraryResult
}

class MediaStoreMusicLibraryRepository(private val context: Context) : MusicLibraryRepository {
    private val resolver = context.contentResolver

    override suspend fun loadAll(): MusicLibraryResult = withContext(Dispatchers.IO) {
        if (!AudioPermissionPolicy.isGranted(context)) {
            return@withContext MusicLibraryResult.PermissionRequired
        }
        try {
            val tracks = buildList {
                externalVolumes().forEach { volume -> addAll(queryVolume(volume)) }
            }.distinctBy(LibraryTrack::identity)
                .sortedWith(trackComparator)
            MusicLibraryResult.Success(tracks)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            MusicLibraryResult.Failed(failure.safeLibraryReason())
        }
    }

    private data class RawMediaRow(
        val effectiveVolume: String,
        val id: Long,
        val contentUri: Uri,
        val displayName: String,
        val relativePath: String?,
        val title: String,
        val rawArtist: String,
        val album: String,
        val rawGenre: String,
        val durationMs: Long,
        val albumId: Long?,
        val trackNumber: Int?,
        val discNumber: Int?,
    )

    private suspend fun queryVolume(volume: String): List<LibraryTrack> = coroutineScope {
        val collection = MediaStore.Audio.Media.getContentUri(volume)
        val genres = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) emptyMap() else queryGenres(volume)
        val rawRows = buildList {
            resolver.query(
                collection,
                projection(),
                "${MediaStore.Audio.AudioColumns.IS_MUSIC} != 0",
                null,
                "${MediaStore.Audio.AudioColumns.TITLE} COLLATE NOCASE ASC, " +
                    "${MediaStore.MediaColumns._ID} ASC",
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    coroutineContext.ensureActive()
                    val id = cursor.long(MediaStore.MediaColumns._ID) ?: continue
                    var effectiveVolume = volume
                    val relativePath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cursor.string(MediaStore.MediaColumns.RELATIVE_PATH)
                    } else {
                        val rawData = cursor.string(MediaStore.MediaColumns.DATA)
                        val dir = rawData?.substringBeforeLast('/', "")
                        if (rawData != null && !rawData.startsWith(PRIMARY_STORAGE_ROOT, ignoreCase = true)) {
                            // On Android 8-9, non-primary SD card paths share the "external" volume name;
                            // isolate them so they are never treated as /storage/emulated/0/ canonical paths.
                            effectiveVolume = "external_removable"
                            dir?.let(PhonePathV1::normalize)?.let { if (it.isEmpty()) null else "$it/" }
                        } else {
                            dir?.let(PhonePathV1::normalize)?.let { if (it.isEmpty()) null else "$it/" }
                        }
                    }
                    val displayName = cursor.string(MediaStore.MediaColumns.DISPLAY_NAME).orEmpty()
                    // MediaStore packs the disc into the thousands of TRACK on older Android versions.
                    val albumPosition = cursor.long(MediaStore.Audio.AudioColumns.TRACK)?.toInt()?.takeIf { it > 0 }
                    val discNumber = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        cursor.long(MediaStore.Audio.AudioColumns.DISC_NUMBER)?.toInt()?.takeIf { it > 0 }
                    } else null
                    add(
                        RawMediaRow(
                            effectiveVolume = effectiveVolume,
                            id = id,
                            contentUri = ContentUris.withAppendedId(collection, id),
                            displayName = displayName,
                            relativePath = relativePath,
                            title = cursor.string(MediaStore.Audio.AudioColumns.TITLE)
                                .cleanUnknown("Unknown title", displayName.substringBeforeLast('.')),
                            rawArtist = cursor.string(MediaStore.Audio.AudioColumns.ARTIST).orEmpty(),
                            album = cursor.string(MediaStore.Audio.AudioColumns.ALBUM)
                                .cleanUnknown("Unknown album"),
                            rawGenre = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                cursor.string(MediaStore.Audio.AudioColumns.GENRE).orEmpty()
                            } else {
                                genres[id].orEmpty()
                            },
                            durationMs = cursor.long(MediaStore.Audio.AudioColumns.DURATION) ?: 0L,
                            albumId = cursor.long(MediaStore.Audio.AudioColumns.ALBUM_ID),
                            trackNumber = albumPosition?.rem(1000)?.takeIf { it > 0 },
                            discNumber = discNumber ?: albumPosition?.div(1000)?.takeIf { it > 0 },
                        ),
                    )
                }
            } ?: error("media provider returned no library cursor")
        }
        if (rawRows.isEmpty()) return@coroutineScope emptyList()
        val tracks = arrayOfNulls<LibraryTrack>(rawRows.size)
        val cursor = AtomicInteger(0)
        val workerCount = minOf(MAX_CONCURRENT_TAG_READS, rawRows.size)
        (0 until workerCount).map {
            async(Dispatchers.IO) {
                while (true) {
                    coroutineContext.ensureActive()
                    val index = cursor.getAndIncrement()
                    if (index >= rawRows.size) break
                    val row = rawRows[index]
                    val embedded = if (hasReadableEmbeddedTags(row.displayName)) {
                        readTags(row.contentUri)
                    } else {
                        AudioTextTags.Values()
                    }
                    val artist = Artists.join(
                        Artists.credits(embedded.artists.ifEmpty { Artists.split(row.rawArtist) }),
                    ).ifEmpty { "Unknown artist" }
                    val genre = Genres.join(
                        embedded.genres.ifEmpty { Genres.split(row.rawGenre) },
                    ).ifEmpty { "Unknown genre" }
                    tracks[index] = LibraryTrack(
                        identity = MediaStoreIdentity(row.effectiveVolume, row.id),
                        contentUri = row.contentUri,
                        displayName = row.displayName,
                        relativePath = row.relativePath,
                        title = row.title,
                        artist = artist,
                        album = row.album,
                        genre = genre,
                        durationMs = row.durationMs,
                        albumId = row.albumId,
                        trackNumber = row.trackNumber,
                        discNumber = row.discNumber,
                        replayGain = embedded.replayGain.takeIf { it.hasAny },
                    )
                }
            }
        }.awaitAll()
        tracks.filterNotNull()
    }

    private fun hasReadableEmbeddedTags(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(Locale.ROOT) in EMBEDDED_TAG_EXTENSIONS

    private fun readTags(uri: Uri): AudioTextTags.Values =
        runCatching { resolver.openInputStream(uri)?.buffered()?.use(AudioTextTags::read) }
            .getOrNull() ?: AudioTextTags.Values()

    private fun queryGenres(volume: String): Map<Long, String> = runCatching {
        val result = linkedMapOf<Long, MutableList<String>>()
        val genresUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Genres.getContentUri(volume)
        } else {
            MediaStore.Audio.Genres.EXTERNAL_CONTENT_URI
        }
        resolver.query(
            genresUri,
            arrayOf(MediaStore.Audio.Genres._ID, MediaStore.Audio.Genres.NAME),
            null,
            null,
            null,
        )?.use { genreCursor ->
            while (genreCursor.moveToNext()) {
                val genreId = genreCursor.long(MediaStore.Audio.Genres._ID) ?: continue
                val name = genreCursor.string(MediaStore.Audio.Genres.NAME)?.takeIf(String::isNotBlank)
                    ?: continue
                val membersUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Audio.Genres.Members.getContentUri(volume, genreId)
                } else {
                    MediaStore.Audio.Genres.Members.getContentUri("external", genreId)
                }
                resolver.query(
                    membersUri,
                    arrayOf(MediaStore.Audio.Genres.Members.AUDIO_ID),
                    null,
                    null,
                    null,
                )?.use { memberCursor ->
                    while (memberCursor.moveToNext()) {
                        val audioId = memberCursor.long(MediaStore.Audio.Genres.Members.AUDIO_ID) ?: continue
                        result.getOrPut(audioId, ::mutableListOf).add(name)
                    }
                }
            }
        }
        result.mapValues { (_, names) -> Genres.join(names) }
    }.getOrDefault(emptyMap())

    private fun projection(): Array<String> = buildList {
        add(MediaStore.MediaColumns._ID)
        add(MediaStore.MediaColumns.DISPLAY_NAME)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(MediaStore.MediaColumns.RELATIVE_PATH)
        else add(MediaStore.MediaColumns.DATA)
        add(MediaStore.Audio.AudioColumns.TITLE)
        add(MediaStore.Audio.AudioColumns.ARTIST)
        add(MediaStore.Audio.AudioColumns.ALBUM)
        add(MediaStore.Audio.AudioColumns.DURATION)
        add(MediaStore.Audio.AudioColumns.ALBUM_ID)
        add(MediaStore.Audio.AudioColumns.TRACK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.Audio.AudioColumns.DISC_NUMBER)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.Audio.AudioColumns.GENRE)
    }.toTypedArray()

    private fun externalVolumes(): Set<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStore.getExternalVolumeNames(context)
    } else {
        setOf("external")
    }

    private fun android.database.Cursor.string(column: String): String? =
        getColumnIndex(column).takeIf { it >= 0 && !isNull(it) }?.let(::getString)

    private fun android.database.Cursor.long(column: String): Long? =
        getColumnIndex(column).takeIf { it >= 0 && !isNull(it) }?.let(::getLong)

    private fun String?.cleanUnknown(fallback: String, secondary: String = fallback): String {
        val value = this?.trim()
        return if (value.isNullOrBlank() || value == "<unknown>") secondary.ifBlank { fallback } else value
    }

    private companion object {
        const val MAX_CONCURRENT_TAG_READS = 4
        val EMBEDDED_TAG_EXTENSIONS = setOf("mp3", "flac", "ogg", "opus", "oga")
        val trackComparator = compareBy<LibraryTrack, String>(String.CASE_INSENSITIVE_ORDER) { it.title }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.artist }
            .thenBy { it.stableId }
    }
}

object LibrarySearch {
    fun matches(track: LibraryTrack, query: String): Boolean {
        val terms = normalize(query).split(' ').filter(String::isNotBlank)
        if (terms.isEmpty()) return true
        val searchable = normalize(
            listOf(track.title, track.artist, track.album, track.genre, track.displayName)
                .joinToString(" "),
        )
        return terms.all(searchable::contains)
    }

    fun matches(value: String, query: String): Boolean {
        val terms = normalize(query).split(' ').filter(String::isNotBlank)
        val searchable = normalize(value)
        return terms.all(searchable::contains)
    }

    fun normalize(value: String): String = io.github.shmemcat.shmemplay.domain.SearchText.normalize(value)
}

private fun Throwable.safeLibraryReason(): String = when (this) {
    is SecurityException -> "permission denied"
    is IllegalArgumentException -> "media provider rejected the library query"
    else -> this::class.java.simpleName.take(64)
}
