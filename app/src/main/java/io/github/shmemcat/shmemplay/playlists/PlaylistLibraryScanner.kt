package io.github.shmemcat.shmemplay.playlists

import android.content.Context
import android.net.Uri
import io.github.shmemcat.shmemplay.domain.M3uParserV1
import io.github.shmemcat.shmemplay.domain.ParseResult
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class PlaylistEntry(val normalizedPath: String, val track: LibraryTrack?)

data class PlaylistSnapshot(
    val document: PlaylistDocument,
    val entries: List<PlaylistEntry>,
    val live: Boolean = false,
    val sourceError: String? = null,
) {
    val resolvedTracks: List<LibraryTrack> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        entries.mapNotNull(PlaylistEntry::track)
    }
    val resolvedTrackIds: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        resolvedTracks.mapTo(linkedSetOf(), LibraryTrack::stableId)
    }
}

data class PlaylistLibraryScan(
    val playlists: List<PlaylistSnapshot>,
    val warnings: List<String>,
)

data class SelectionMembership(
    val snapshot: PlaylistSnapshot,
    val selectedCount: Int,
    val presentTrackIds: Set<String>,
    val occurrenceCount: Int,
) {
    val presentCount: Int get() = presentTrackIds.size
    val containsAny: Boolean get() = presentTrackIds.isNotEmpty()
    val containsAll: Boolean get() = selectedCount > 0 && presentCount == selectedCount
}

internal data class RawPlaylist(
    val document: PlaylistDocument,
    val normalizedPaths: List<String>,
)

internal data class RawPlaylistScan(
    val playlists: List<RawPlaylist>,
    val warnings: List<String>,
)

class PlaylistLibraryScanner internal constructor(
    context: Context,
    private val cacheStore: PlaylistSnapshotCacheStore = PlaylistSnapshotCacheStore(context),
) {
    constructor(context: Context) : this(context, PlaylistSnapshotCacheStore(context))

    private val resolver = context.contentResolver
    private val cacheLock = Any()
    @Volatile
    private var loadedTreeUri: String? = null
    private val cacheGeneration = AtomicLong(0L)
    private val cache = ConcurrentHashMap<String, CachedPlaylist>()

    private val byPathLock = Any()
    @Volatile
    private var cachedTracksRef: List<LibraryTrack>? = null
    @Volatile
    private var cachedByPath: Map<String, LibraryTrack> = emptyMap()

    private data class CachedPlaylist(
        val displayName: String,
        val sizeBytes: Long?,
        val lastModifiedMs: Long?,
        val normalizedPaths: List<String>,
    )

    private sealed interface ReadOutcome {
        data class Parsed(val playlist: RawPlaylist) : ReadOutcome
        data class Warning(val message: String) : ReadOutcome
    }

    internal suspend fun readRaw(
        treeUri: Uri,
        documents: List<PlaylistDocument>,
        forceRead: Boolean = false,
        pruneMissing: Boolean = true,
    ): RawPlaylistScan = coroutineScope {
        val treeKey = treeUri.toString()
        val generation = ensureCacheLoaded(treeKey)
        val dirty = AtomicBoolean(false)
        if (pruneMissing) {
            val activeKeys = documents.mapTo(HashSet(documents.size)) { it.uri.toString() }
            synchronized(cacheLock) {
                if (cacheGeneration.get() == generation && loadedTreeUri == treeKey) {
                    if (cache.keys.retainAll(activeKeys)) dirty.set(true)
                }
            }
        }
        val semaphore = Semaphore(MAX_CONCURRENT_READS)
        val outcomes = documents.map { document ->
            async(Dispatchers.IO) {
                coroutineContext.ensureActive()
                val uriKey = document.uri.toString()
                val canUseMetadataCache = !forceRead && PlaylistSnapshotCacheStore.hasCacheableMetadata(document)
                if (canUseMetadataCache && cacheGeneration.get() == generation && loadedTreeUri == treeKey) {
                    val cached = cache[uriKey]
                    if (cached != null &&
                        cached.displayName == document.displayName &&
                        cached.sizeBytes == document.sizeBytes &&
                        cached.lastModifiedMs == document.lastModifiedMs
                    ) {
                        return@async ReadOutcome.Parsed(RawPlaylist(document, cached.normalizedPaths))
                    }
                }
                semaphore.withPermit {
                    coroutineContext.ensureActive()
                    readAndParseDocument(document, uriKey, treeKey, generation, dirty)
                }
            }
        }.awaitAll()

        val playlists = ArrayList<RawPlaylist>(outcomes.size)
        val warnings = mutableListOf<String>()
        outcomes.forEach { outcome ->
            when (outcome) {
                is ReadOutcome.Parsed -> playlists += outcome.playlist
                is ReadOutcome.Warning -> warnings += outcome.message
            }
        }
        if (dirty.get()) persistCache(treeKey, generation)
        RawPlaylistScan(playlists, warnings)
    }

    internal fun link(raw: RawPlaylistScan, tracks: List<LibraryTrack>): PlaylistLibraryScan {
        val byPath = trackPathMap(tracks)
        val snapshots = raw.playlists.map { playlist ->
            PlaylistSnapshot(
                document = playlist.document,
                entries = playlist.normalizedPaths.map { path ->
                    PlaylistEntry(path, byPath[path.lowercase(Locale.ROOT)])
                },
            )
        }
        return PlaylistLibraryScan(snapshots, raw.warnings)
    }

    internal fun linkSingle(
        document: PlaylistDocument,
        normalizedPaths: List<String>,
        tracks: List<LibraryTrack>,
    ): PlaylistSnapshot {
        val byPath = trackPathMap(tracks)
        return PlaylistSnapshot(
            document = document,
            entries = normalizedPaths.map { path ->
                PlaylistEntry(path, byPath[path.lowercase(Locale.ROOT)])
            },
        )
    }

    suspend fun scan(
        treeUri: Uri,
        documents: List<PlaylistDocument>,
        tracks: List<LibraryTrack>,
        forceRead: Boolean = false,
        pruneMissing: Boolean = true,
    ): PlaylistLibraryScan = link(readRaw(treeUri, documents, forceRead, pruneMissing), tracks)

    internal fun recordVerifiedPlaylist(
        treeUri: Uri,
        document: PlaylistDocument,
        normalizedPaths: List<String>,
    ) = recordVerifiedPlaylists(treeUri, listOf(document to normalizedPaths))

    internal fun recordVerifiedPlaylists(
        treeUri: Uri,
        updates: List<Pair<PlaylistDocument, List<String>>>,
    ) {
        if (updates.isEmpty()) return
        val treeKey = treeUri.toString()
        val generation = ensureCacheLoaded(treeKey)
        synchronized(cacheLock) {
            if (cacheGeneration.get() != generation || loadedTreeUri != treeKey) return
            updates.forEach { (document, normalizedPaths) ->
                val uriKey = document.uri.toString()
                if (PlaylistSnapshotCacheStore.hasCacheableMetadata(document)) {
                    cache[uriKey] = CachedPlaylist(
                        displayName = document.displayName,
                        sizeBytes = document.sizeBytes,
                        lastModifiedMs = document.lastModifiedMs,
                        normalizedPaths = normalizedPaths,
                    )
                } else {
                    cache.remove(uriKey)
                }
            }
        }
        persistCache(treeKey, generation)
    }

    internal fun evict(treeUri: Uri, documentUri: Uri) {
        val treeKey = treeUri.toString()
        val generation = ensureCacheLoaded(treeKey)
        val removed = synchronized(cacheLock) {
            if (cacheGeneration.get() != generation || loadedTreeUri != treeKey) return
            cache.remove(documentUri.toString()) != null
        }
        if (removed) {
            persistCache(treeKey, generation)
        }
    }

    internal fun clearCache() {
        synchronized(cacheLock) {
            cacheGeneration.incrementAndGet()
            loadedTreeUri = null
            cache.clear()
        }
        runCatching { cacheStore.clear() }
    }

    private fun readAndParseDocument(
        document: PlaylistDocument,
        uriKey: String,
        treeKey: String,
        generation: Long,
        dirty: AtomicBoolean,
    ): ReadOutcome {
        val parsed = try {
            resolver.openInputStream(document.uri)?.use { input ->
                val output = ByteArrayOutputStream(16 * 1024)
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(output.size() + count <= MAX_PLAYLIST_BYTES) { "playlist-too-large" }
                    output.write(buffer, 0, count)
                }
                M3uParserV1.parse(output.toByteArray(), document.displayName, preserveExtendedInfo = false)
            } ?: error("playlist-input-unavailable")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            synchronized(cacheLock) {
                if (cacheGeneration.get() == generation && loadedTreeUri == treeKey) {
                    if (cache.remove(uriKey) != null) dirty.set(true)
                }
            }
            return ReadOutcome.Warning("${document.displayName}: ${failure.javaClass.simpleName}")
        }
        return when (parsed) {
            is ParseResult.Success -> {
                val paths = parsed.records.map { it.normalizedPath }
                val updated = CachedPlaylist(
                    displayName = document.displayName,
                    sizeBytes = document.sizeBytes,
                    lastModifiedMs = document.lastModifiedMs,
                    normalizedPaths = paths,
                )
                synchronized(cacheLock) {
                    if (cacheGeneration.get() == generation && loadedTreeUri == treeKey) {
                        val previous = cache.put(uriKey, updated)
                        if (previous != updated) dirty.set(true)
                    }
                }
                ReadOutcome.Parsed(RawPlaylist(document, paths))
            }
            is ParseResult.Failure -> {
                synchronized(cacheLock) {
                    if (cacheGeneration.get() == generation && loadedTreeUri == treeKey) {
                        if (cache.remove(uriKey) != null) dirty.set(true)
                    }
                }
                ReadOutcome.Warning("${document.displayName}: ${parsed.error.code}")
            }
        }
    }

    private fun ensureCacheLoaded(treeKey: String): Long {
        val currentGen = cacheGeneration.get()
        if (loadedTreeUri == treeKey) return currentGen
        return synchronized(cacheLock) {
            if (loadedTreeUri == treeKey) return@synchronized cacheGeneration.get()
            val nextGen = cacheGeneration.incrementAndGet()
            cache.clear()
            cacheStore.load(treeKey).forEach { (uri, entry) ->
                cache[uri] = CachedPlaylist(
                    displayName = entry.displayName,
                    sizeBytes = entry.sizeBytes,
                    lastModifiedMs = entry.lastModifiedMs,
                    normalizedPaths = entry.normalizedPaths,
                )
            }
            loadedTreeUri = treeKey
            nextGen
        }
    }

    private fun persistCache(treeKey: String, expectedGeneration: Long) {
        val snapshot = synchronized(cacheLock) {
            if (cacheGeneration.get() != expectedGeneration || loadedTreeUri != treeKey) return
            cache.entries.mapNotNull { (uri, entry) ->
                val size = entry.sizeBytes ?: return@mapNotNull null
                val modified = entry.lastModifiedMs ?: return@mapNotNull null
                if (size < 0L || modified <= 0L) return@mapNotNull null
                CachedPlaylistPaths(
                    uri = uri,
                    displayName = entry.displayName,
                    sizeBytes = size,
                    lastModifiedMs = modified,
                    normalizedPaths = entry.normalizedPaths,
                )
            }
        }
        runCatching { cacheStore.save(treeKey, snapshot) }
    }

    private fun trackPathMap(tracks: List<LibraryTrack>): Map<String, LibraryTrack> {
        if (cachedTracksRef === tracks) return cachedByPath
        return synchronized(byPathLock) {
            if (cachedTracksRef === tracks) return@synchronized cachedByPath
            val map = HashMap<String, LibraryTrack>(tracks.size * 4 / 3 + 16)
            for (track in tracks) {
                val path = track.canonicalPlaylistPath ?: continue
                map[path.lowercase(Locale.ROOT)] = track
            }
            cachedByPath = map
            cachedTracksRef = tracks
            map
        }
    }

    companion object {
        private const val MAX_CONCURRENT_READS = 4
        private const val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024

        fun memberships(
            snapshots: List<PlaylistSnapshot>,
            selectedTrackIds: Set<String>,
        ): List<SelectionMembership> = snapshots.map { snapshot ->
            val resolvedIds = snapshot.resolvedTrackIds
            val presentIds = linkedSetOf<String>()
            for (id in selectedTrackIds) {
                if (id in resolvedIds) presentIds += id
            }
            if (presentIds.isEmpty()) {
                SelectionMembership(
                    snapshot = snapshot,
                    selectedCount = selectedTrackIds.size,
                    presentTrackIds = emptySet(),
                    occurrenceCount = 0,
                )
            } else {
                var occurrences = 0
                for (track in snapshot.resolvedTracks) {
                    if (track.stableId in presentIds) occurrences++
                }
                SelectionMembership(
                    snapshot = snapshot,
                    selectedCount = selectedTrackIds.size,
                    presentTrackIds = presentIds,
                    occurrenceCount = occurrences,
                )
            }
        }
    }
}
