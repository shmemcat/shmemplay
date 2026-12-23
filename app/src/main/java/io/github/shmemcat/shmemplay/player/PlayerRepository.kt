package io.github.shmemcat.shmemplay.player

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import androidx.core.net.toUri
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import io.github.shmemcat.shmemplay.tracks.MediaStoreIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

fun LibraryTrack.toQueueTrack() = QueueTrack(
    stableId,
    contentUri.toString(),
    title,
    artist,
    album,
    genre,
    durationMs,
    displayName,
    relativePath,
    identity.volumeName,
    identity.mediaId,
    albumId,
)

fun QueueTrack.toLibraryTrack() = LibraryTrack(
    MediaStoreIdentity(volume, mediaId),
    uri.toUri(),
    filename,
    relativePath,
    title,
    artist,
    album,
    genre,
    durationMs,
    albumId,
)

data class PlayerUiState(
    val book: QueueBook = QueueBook(),
    val ready: Boolean = false,
    val connected: Boolean = false,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val error: String? = null,
    val corruptStore: Boolean = false,
)

interface PlaybackEngine {
    val positionMs: Long
    val playing: Boolean
    fun apply(book: QueueBook, play: Boolean?, seek: Boolean)
    fun releaseActiveMedia() {
        apply(QueueBook(), false, false)
    }
}

private data class CheckpointSnapshot(
    val revision: Long,
    val activeId: String?,
    val viewedId: String?,
    val positions: List<Triple<String, String?, Long>>,
)

/**
 * Serialize service and UI writes to prevent competing queue updates.
 * Separate lightweight checkpoints persist cursor/position updates without rewriting
 * the full binary queue snapshot on seeks or track advances.
 */
class PlayerRepository internal constructor(
    context: Context,
    private val statsRecorder: ListeningStatsRecorder = NoOpListeningStatsRecorder,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commands = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val file = AtomicFile(File(context.filesDir, "player-queues-v1.bin"))
    private val progress = AtomicFile(File(context.filesDir, "player-positions-v1.json"))
    private val mutableState = MutableStateFlow(PlayerUiState())
    val state = mutableState.asStateFlow()
    private val mutablePositionMs = MutableStateFlow(0L)
    val positionMs = mutablePositionMs.asStateFlow()
    private val reconnectRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    internal val reconnectEvents = reconnectRequests.asSharedFlow()
    private var engine: PlaybackEngine? = null
    @Volatile
    private var restored = CompletableDeferred<Unit>()
    private val listeningTracker = ListeningSessionTracker()
    private var checkpointSeq = 0L
    private var lastCheckpoint: CheckpointSnapshot? = null

    init {
        scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { readFromDisk() }
                val activePos = loaded.active?.positionMs ?: 0L
                mutablePositionMs.value = activePos
                mutableState.value = mutableState.value.copy(
                    book = loaded,
                    ready = true,
                    positionMs = activePos,
                    corruptStore = false,
                    error = null,
                )
                engine?.apply(loaded, false, true)
                restored.complete(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                Log.w(TAG, "Saved queues could not be read", failure)
                mutableState.value = mutableState.value.copy(
                    error = "Saved queues could not be read. The original file was kept: ${failure.message}",
                    corruptStore = true,
                )
                restored.completeExceptionally(failure)
            }
            for (command in commands) {
                try {
                    command()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    Log.w(TAG, "Player command failed", failure)
                    mutableState.value = mutableState.value.copy(
                        error = "Player change failed: ${failure.message}",
                    )
                }
            }
        }
    }

    private fun readFromDisk(): QueueBook {
        var book = if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
            file.openRead().use(QueueCodec::read)
        } else {
            QueueBook()
        }
        if (progress.baseFile.exists() || File(progress.baseFile.path + ".bak").exists()) {
            runCatching {
                val saved = JSONObject(progress.openRead().bufferedReader().use { it.readText() })
                if (saved.optLong("revision", -1L) == book.revision) {
                    checkpointSeq = saved.optLong("seq", 0L).coerceAtLeast(0L)
                    val queuesObj = saved.optJSONObject("queues")
                    val restoredQueues = book.queues.map { q ->
                        val entryObj = queuesObj?.optJSONObject(q.id) ?: saved.optJSONObject(q.id)
                        if (entryObj == null) {
                            q
                        } else if (queuesObj != null) {
                            val savedEntry = if (entryObj.has("entry") && !entryObj.isNull("entry")) {
                                entryObj.optString("entry").takeIf { id -> q.entries.any { it.id == id } }
                            } else {
                                null
                            }
                            val targetEntry = if (entryObj.has("entry")) savedEntry else q.currentId
                            val targetPos = entryObj.optLong("position", q.positionMs).coerceAtLeast(0L)
                            q.copy(currentId = targetEntry, positionMs = targetPos)
                        } else if (entryObj.optString("entry") == q.currentId) {
                            q.copy(positionMs = entryObj.optLong("position").coerceAtLeast(0L))
                        } else {
                            q
                        }
                    }
                    val restoredActive = saved.optString("activeId", "")
                        .takeIf { id -> id.isNotEmpty() && restoredQueues.any { it.id == id } }
                        ?: book.activeId
                    val restoredViewed = saved.optString("viewedId", "")
                        .takeIf { id -> id.isNotEmpty() && restoredQueues.any { it.id == id } }
                        ?: book.viewedId
                    book = book.copy(
                        queues = restoredQueues,
                        activeId = restoredActive,
                        viewedId = restoredViewed,
                    )
                    lastCheckpoint = snapshotOf(book)
                }
            }.onFailure { failure ->
                Log.w(TAG, "Ignoring unreadable position checkpoint", failure)
            }
        }
        return book
    }

    fun requestReconnect() {
        reconnectRequests.tryEmit(Unit)
    }

    /** Archives a corrupt queue store file and resets the player to an empty ready state. */
    fun resetCorruptStore() {
        commands.trySend {
            if (!state.value.corruptStore) return@trySend
            withContext(Dispatchers.IO) {
                val stamp = System.currentTimeMillis()
                archiveIfExists(file.baseFile, "player-queues-v1.bin.corrupt-$stamp")
                archiveIfExists(File(file.baseFile.path + ".bak"), "player-queues-v1.bin.bak.corrupt-$stamp")
                progress.delete()
            }
            val empty = QueueBook()
            lastCheckpoint = null
            checkpointSeq = 0L
            restored = CompletableDeferred(Unit)
            mutablePositionMs.value = 0L
            mutableState.value = state.value.copy(
                book = empty,
                ready = true,
                playing = false,
                positionMs = 0L,
                corruptStore = false,
                error = null,
            )
            engine?.apply(empty, false, true)
        }
    }

    private fun archiveIfExists(source: File, targetName: String) {
        if (!source.exists()) return
        val archive = File(source.parentFile, targetName)
        if (!source.renameTo(archive)) {
            source.copyTo(archive, overwrite = true)
            source.delete()
        }
    }

    fun attach(value: PlaybackEngine) {
        engine = value
        mutableState.value = mutableState.value.copy(connected = true)
        if (state.value.ready) value.apply(state.value.book, false, true)
    }

    suspend fun awaitBook(): QueueBook {
        restored.await()
        return state.value.book
    }

    /** Captures live playback position from the audio engine for accurate local-state backups. */
    suspend fun snapshotBook(): QueueBook {
        if (state.value.corruptStore) return QueueBook()
        val readyOk = runCatching { restored.await() }.isSuccess
        if (!readyOk) return state.value.book
        var snapshot = state.value.book
        serialized {
            snapshot = capture()
        }
        return snapshot
    }

    /** Car/controller commands use the same serialization and identity-checked engine as the phone. */
    internal suspend fun selectFromController(selection: QueueMediaLibrary.Selection, positionMs: Long?) = serialized {
        val before = capture()
        val queue = before.queues.firstOrNull { it.id == selection.queueId }
            ?: error("This saved queue no longer exists")
        require(selection.entryId == null || queue.entries.any { it.id == selection.entryId && !it.unavailable }) {
            "This saved song is unavailable"
        }
        var next = before.activate(queue.id, selection.entryId)
        require(next.active?.current?.unavailable == false) { "This queue has no playable song" }
        if (positionMs != null) next = next.edit(queue.id) { it.copy(positionMs = positionMs.coerceAtLeast(0)) }
        next = next.copy(revision = before.revision + 1)
        val activePos = next.active?.positionMs ?: 0L
        mutablePositionMs.value = activePos
        mutableState.value = state.value.copy(book = next, positionMs = activePos, error = null)
        engine?.apply(next, false, true)
        withContext(Dispatchers.IO) {
            atomicWrite(file) { QueueCodec.write(next, it) }
            progress.delete()
        }
        lastCheckpoint = null
        capture()
        Unit
    }

    internal suspend fun setPlayingFromController(play: Boolean) = serialized {
        engine?.apply(capture(), play, false)
        capture()
        Unit
    }

    internal suspend fun nextFromController() = serialized {
        performNext(manual = true)
    }

    internal suspend fun previousFromController() = serialized {
        performPrevious()
    }

    internal fun resumeActiveFromReconnect(queueId: String) {
        commands.trySend {
            if (!state.value.ready) return@trySend
            val current = capture()
            val active = current.active
            if (active != null && active.id == queueId && active.current != null && !active.current!!.unavailable) {
                engine?.apply(current, true, false)
                capture()
            }
        }
    }

    internal fun syncExternalSeek() {
        commands.trySend {
            if (!state.value.ready) return@trySend
            val captured = capture()
            writeCheckpointIfChanged(captured)
        }
    }

    suspend fun pauseAndReleaseIfActive(trackId: String) {
        if (!state.value.ready) return
        serialized {
            val active = state.value.book.active
            if (active?.currentId == trackId) {
                val captured = capture()
                engine?.releaseActiveMedia()
                mutableState.value = state.value.copy(playing = false)
                writeCheckpointIfChanged(captured)
            }
        }
    }

    private suspend fun serialized(action: suspend () -> Unit) {
        restored.await()
        val completion = CompletableDeferred<Unit>()
        commands.send {
            try {
                action()
                completion.complete(Unit)
            } catch (cancelled: CancellationException) {
                completion.cancel(cancelled)
                throw cancelled
            } catch (failure: Throwable) {
                completion.completeExceptionally(failure)
            }
        }
        completion.await()
    }

    fun detach(value: PlaybackEngine) {
        if (engine !== value) return
        val captured = capture()
        engine = null
        mutableState.value = mutableState.value.copy(
            book = captured,
            connected = false,
            playing = false,
            positionMs = captured.active?.positionMs ?: 0L,
        )
        checkpoint()
    }

    private fun recordPlayAsync(event: RecordedPlayEvent) {
        scope.launch(Dispatchers.IO) {
            runCatching { statsRecorder.recordPlay(event.track, event.listenedMs) }
                .onFailure { Log.w(TAG, "Failed to record play stat for ${event.track.id}", it) }
        }
    }

    private fun recordSkipAsync(event: RecordedSkipEvent) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                statsRecorder.recordSkip(
                    track = event.track,
                    withinEarlyThreshold = event.withinEarlyThreshold,
                    withinFirstHalf = event.withinFirstHalf,
                )
            }
                .onFailure { Log.w(TAG, "Failed to record skip stat for ${event.track.id}", it) }
        }
    }

    /** Captures live engine position into QueueBook and StateFlow for commands, pause, and checkpoints. */
    private fun capture(): QueueBook {
        val book = state.value.book
        val active = book.active
        val pos = engine?.positionMs ?: active?.positionMs ?: 0L
        val captured = if (active != null && engine != null) {
            book.edit(active.id) { it.copy(positionMs = pos) }
        } else {
            book
        }
        val playing = engine?.playing == true
        val currentActive = captured.active
        val activePos = currentActive?.positionMs ?: 0L
        listeningTracker.observe(
            queueId = currentActive?.id,
            track = currentActive?.current,
            positionMs = activePos,
            playing = playing,
        )?.let(::recordPlayAsync)
        mutablePositionMs.value = activePos
        mutableState.value = state.value.copy(
            book = captured,
            playing = playing,
            positionMs = activePos,
        )
        return captured
    }

    /** High-frequency 500ms tick: updates only [positionMs] Flow and listening tracker without recomposing root UI. */
    fun tick() {
        val active = state.value.book.active
        val pos = engine?.positionMs ?: active?.positionMs ?: 0L
        val playing = engine?.playing == true
        listeningTracker.observe(
            queueId = active?.id,
            track = active?.current,
            positionMs = pos,
            playing = playing,
        )?.let(::recordPlayAsync)
        if (mutablePositionMs.value != pos) {
            mutablePositionMs.value = pos
        }
        if (state.value.playing != playing) {
            mutableState.value = state.value.copy(playing = playing, positionMs = pos)
        }
    }

    internal fun onEnginePlaybackChanged(playing: Boolean) {
        val active = state.value.book.active
        val pos = engine?.positionMs ?: active?.positionMs ?: 0L
        listeningTracker.observe(
            queueId = active?.id,
            track = active?.current,
            positionMs = pos,
            playing = playing,
        )?.let(::recordPlayAsync)
        mutablePositionMs.value = pos
        if (!playing && active != null && engine != null) {
            val captured = state.value.book.edit(active.id) { it.copy(positionMs = pos) }
            mutableState.value = state.value.copy(book = captured, playing = false, positionMs = pos)
        } else {
            mutableState.value = state.value.copy(playing = playing, positionMs = pos)
        }
    }

    fun reportError(message: String) {
        mutableState.value = state.value.copy(error = message)
    }

    fun clearError() {
        mutableState.value = state.value.copy(error = null)
    }

    fun checkpoint() {
        commands.trySend {
            if (state.value.ready) {
                val book = capture()
                writeCheckpointIfChanged(book)
            }
        }
    }

    private fun snapshotOf(book: QueueBook) = CheckpointSnapshot(
        revision = book.revision,
        activeId = book.activeId,
        viewedId = book.viewedId,
        positions = book.queues.map { Triple(it.id, it.currentId, it.positionMs) },
    )

    private suspend fun writeCheckpointIfChanged(book: QueueBook) {
        val snapshot = snapshotOf(book)
        if (snapshot == lastCheckpoint) return
        val nextSeq = ++checkpointSeq
        withContext(Dispatchers.IO) {
            val queuesJson = JSONObject()
            book.queues.forEach { q ->
                val item = JSONObject().put("position", q.positionMs)
                if (q.currentId != null) item.put("entry", q.currentId)
                queuesJson.put(q.id, item)
            }
            val json = JSONObject()
                .put("revision", book.revision)
                .put("seq", nextSeq)
                .put("queues", queuesJson)
            if (book.activeId != null) json.put("activeId", book.activeId)
            if (book.viewedId != null) json.put("viewedId", book.viewedId)
            atomicWrite(progress) { it.write(json.toString().toByteArray()) }
        }
        lastCheckpoint = snapshot
    }

    private fun change(
        play: Boolean? = null,
        seek: Boolean = false,
        errorMessage: String? = null,
        clearError: Boolean = true,
        transform: (QueueBook) -> QueueBook,
    ) {
        commands.trySend {
            if (!state.value.ready) return@trySend
            val before = capture()
            val next = withContext(Dispatchers.Default) { transform(before).copy(revision = before.revision + 1) }
            val activePos = next.active?.positionMs ?: 0L
            mutablePositionMs.value = activePos
            mutableState.value = state.value.copy(
                book = next,
                positionMs = activePos,
                error = when {
                    errorMessage != null -> errorMessage
                    clearError -> null
                    else -> state.value.error
                },
            )
            engine?.apply(next, play, seek)
            withContext(Dispatchers.IO) {
                atomicWrite(file) { QueueCodec.write(next, it) }
                // The snapshot includes all positions, so the separate checkpoint is redundant.
                progress.delete()
            }
            lastCheckpoint = null
            capture()
        }
    }

    /** Lightweight cursor/position update that applies to ExoPlayer immediately and writes only JSON checkpoint. */
    private fun changeCursor(
        play: Boolean? = null,
        seek: Boolean = false,
        transform: (QueueBook) -> QueueBook,
    ) {
        commands.trySend {
            if (!state.value.ready) return@trySend
            val before = capture()
            val next = transform(before)
            val activePos = next.active?.positionMs ?: 0L
            mutablePositionMs.value = activePos
            mutableState.value = state.value.copy(
                book = next,
                positionMs = activePos,
                error = null,
            )
            engine?.apply(next, play, seek)
            val captured = capture()
            writeCheckpointIfChanged(captured)
        }
    }

    fun create(name: String, tracks: List<LibraryTrack>, start: LibraryTrack) =
        createSnapshot(name, tracks.map { it.toQueueTrack() }, start.stableId)

    fun playAllInOrder(name: String, tracks: List<LibraryTrack>) {
        if (tracks.isEmpty()) return
        val entries = tracks.map(LibraryTrack::toQueueTrack)
        change(true, true) {
            it.create(UUID.randomUUID().toString(), name, entries, entries.first().id, shuffle = false)
        }
    }

    fun shuffleAndPlay(name: String, tracks: List<LibraryTrack>) =
        shuffleAndPlay(name, tracks, ShuffleMode.STANDARD, emptyMap())

    fun shuffleAndPlay(
        name: String,
        tracks: List<LibraryTrack>,
        mode: ShuffleMode,
        playCounts: Map<String, Int> = emptyMap(),
    ) {
        if (tracks.isEmpty()) return
        val sourceOrder = tracks.map { it.stableId }.distinct()
        val prepared = if (mode == ShuffleMode.ALBUM) {
            tracks.sortedWith(
                compareBy<LibraryTrack>(
                    { it.albumId ?: Long.MAX_VALUE },
                    { it.album.lowercase() },
                    { it.discNumber ?: Int.MAX_VALUE },
                    { it.trackNumber ?: Int.MAX_VALUE },
                ),
            ).map(LibraryTrack::toQueueTrack)
        } else {
            tracks.map(LibraryTrack::toQueueTrack)
        }
        change(true, true) {
            it.createShuffledWith(
                id = UUID.randomUUID().toString(),
                name = name,
                tracks = prepared,
                mode = mode,
                playCounts = playCounts,
                sourceOrder = sourceOrder,
            )
        }
    }

    /** Queue searches use saved queue entries, not a conversion through the current library. */
    fun playQueueMatchesInOrder(name: String, matches: List<QueueTrack>) {
        val entries = matches.filterNot(QueueTrack::unavailable)
        if (entries.isEmpty()) return
        change(true, true) {
            it.create(UUID.randomUUID().toString(), name, entries, entries.first().id, shuffle = false)
        }
    }

    fun shuffleQueueMatches(name: String, matches: List<QueueTrack>) =
        shuffleQueueMatches(name, matches, ShuffleMode.STANDARD, emptyMap())

    fun shuffleQueueMatches(
        name: String,
        matches: List<QueueTrack>,
        mode: ShuffleMode,
        playCounts: Map<String, Int> = emptyMap(),
    ) {
        val entries = matches.filterNot(QueueTrack::unavailable)
        if (entries.isEmpty()) return
        change(true, true) {
            it.createShuffledWith(UUID.randomUUID().toString(), name, entries, mode, playCounts)
        }
    }

    fun createAdditional(tracks: List<LibraryTrack>, name: String = "New queue") = change { before ->
        if (tracks.isEmpty()) {
            before
        } else {
            before.create(
                UUID.randomUUID().toString(),
                name,
                tracks.map { it.toQueueTrack() },
                tracks.first().stableId,
            ).copy(activeId = before.activeId)
        }
    }

    fun createSnapshot(name: String, tracks: List<QueueTrack>, start: String) = change(true, true) {
        it.create(UUID.randomUUID().toString(), name, tracks, start, shuffle = false)
    }

    fun view(id: String) = changeCursor { it.view(id) }

    fun resume(id: String, entry: String? = null) = changeCursor(play = true, seek = true) { it.activate(id, entry) }

    /** Re-checks MediaStore identity for an unavailable queue entry and restores/plays it if valid. */
    fun verifyAndResume(queueId: String, entryId: String) {
        commands.trySend {
            if (!state.value.ready) return@trySend
            val before = capture()
            val queue = before.queues.firstOrNull { it.id == queueId } ?: return@trySend
            val track = queue.entries.firstOrNull { it.id == entryId } ?: return@trySend
            if (!track.unavailable) {
                val next = before.activate(queueId, entryId)
                val activePos = next.active?.positionMs ?: 0L
                mutablePositionMs.value = activePos
                mutableState.value = state.value.copy(book = next, positionMs = activePos, error = null)
                engine?.apply(next, true, true)
                writeCheckpointIfChanged(capture())
                return@trySend
            }
            val matches = withContext(Dispatchers.IO) {
                runCatching { MediaStoreIdentityVerifier.matches(appContext, track) }.getOrDefault(false)
            }
            if (!matches) {
                mutableState.value = state.value.copy(
                    error = "This saved song is still unavailable or its file identity changed.",
                )
                return@trySend
            }
            val cleared = before.copy(
                queues = before.queues.map { q ->
                    q.copy(entries = q.entries.map { if (it.id == entryId) it.copy(unavailable = false) else it })
                },
            ).activate(queueId, entryId).copy(revision = before.revision + 1)
            val activePos = cleared.active?.positionMs ?: 0L
            mutablePositionMs.value = activePos
            mutableState.value = state.value.copy(book = cleared, positionMs = activePos, error = null)
            engine?.apply(cleared, true, true)
            withContext(Dispatchers.IO) {
                atomicWrite(file) { QueueCodec.write(cleared, it) }
                progress.delete()
            }
            lastCheckpoint = null
            capture()
        }
    }

    fun rename(id: String, name: String) = change {
        it.edit(id) { q -> q.copy(name = name.trim().take(120).ifBlank { q.name }) }
    }

    fun delete(id: String) = change { it.delete(id) }

    /**
     * Replaces all saved queues from a verified local-state backup, pausing active playback safely.
     * Works even if the previous queue store on disk was corrupt.
     */
    suspend fun restoreBook(restoredBook: QueueBook) {
        val completion = CompletableDeferred<Unit>()
        commands.send {
            try {
                val next = restoredBook.copy(revision = state.value.book.revision + 1)
                val activePos = next.active?.positionMs ?: 0L
                withContext(Dispatchers.IO) {
                    atomicWrite(file) { QueueCodec.write(next, it) }
                    progress.delete()
                }
                restored = CompletableDeferred(Unit)
                lastCheckpoint = null
                checkpointSeq = 0L
                mutablePositionMs.value = activePos
                mutableState.value = state.value.copy(
                    book = next,
                    ready = true,
                    playing = false,
                    positionMs = activePos,
                    corruptStore = false,
                    error = null,
                )
                engine?.apply(next, false, true)
                capture()
                completion.complete(Unit)
            } catch (cancelled: CancellationException) {
                completion.cancel(cancelled)
                throw cancelled
            } catch (failure: Throwable) {
                completion.completeExceptionally(failure)
            }
        }
        completion.await()
    }

    fun shuffle(id: String) = change { it.edit(id) { q -> q.shuffled(!q.policy.shuffle) } }

    fun shuffleWithMode(id: String, mode: ShuffleMode, playCounts: Map<String, Int> = emptyMap()) = change {
        it.edit(id) { q -> q.shuffledWith(mode, playCounts) }
    }

    fun unshuffle(id: String) = change { it.edit(id) { q -> q.shuffled(false) } }

    fun policy(id: String, policy: QueuePolicy) = change {
        it.edit(id) { q -> q.copy(policy = policy.copy(shuffle = q.policy.shuffle)) }
    }

    fun insert(id: String, tracks: List<LibraryTrack>, next: Boolean = false) = change {
        it.edit(id) { q -> q.insert(tracks.map(LibraryTrack::toQueueTrack), next) }
    }

    fun remove(id: String, entry: String) = change { it.edit(id) { q -> q.removed(setOf(entry)) } }

    fun stopAfter(id: String, entry: String) = change {
        it.edit(id) { q -> q.copy(stopAfterId = if (q.stopAfterId == entry) null else entry) }
    }

    fun reorder(id: String, order: List<String>) = change { it.edit(id) { q -> q.reordered(order) } }

    fun reorderQueues(order: List<String>) = change { it.reordered(order) }

    fun sort(id: String, key: String) = change {
        it.edit(id) { q ->
            val sorted = when (key) {
                "Artist" -> q.entries.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { t -> t.artist })
                "Album" -> q.entries.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { t -> t.album })
                "Duration" -> q.entries.sortedBy { t -> t.durationMs }
                "Reverse" -> q.entries.reversed()
                else -> q.entries.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { t -> t.title })
            }
            q.reordered(sorted.map { t -> t.id }).copy(policy = q.policy.copy(shuffle = false))
        }
    }

    fun seek(position: Long) = changeCursor(seek = true) { b ->
        b.activeId?.let { id -> b.edit(id) { it.copy(positionMs = position.coerceAtLeast(0)) } } ?: b
    }

    fun seekBy(deltaMs: Long) = changeCursor(seek = true) { b ->
        val active = b.active ?: return@changeCursor b
        val current = active.current
        val maxPos = current?.durationMs?.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = (active.positionMs + deltaMs).coerceIn(0L, maxPos)
        b.edit(active.id) { it.copy(positionMs = target) }
    }

    fun previous() {
        commands.trySend {
            if (!state.value.ready) return@trySend
            performPrevious()
        }
    }

    private suspend fun performPrevious() {
        val before = capture()
        val next = before.previous()
        val restartedSameTrack = next.activeId == before.activeId &&
            next.active?.currentId != null &&
            next.active?.currentId == before.active?.currentId
        if (restartedSameTrack) listeningTracker.onTrackRestarted()
        val activePos = next.active?.positionMs ?: 0L
        mutablePositionMs.value = activePos
        mutableState.value = state.value.copy(book = next, positionMs = activePos, error = null)
        engine?.apply(next, null, true)
        writeCheckpointIfChanged(capture())
    }

    fun playPause() {
        commands.trySend {
            if (state.value.ready) {
                val b = capture()
                engine?.apply(b, !state.value.playing, false)
                capture()
            }
        }
    }

    fun next(manual: Boolean = true) {
        commands.trySend {
            if (!state.value.ready) return@trySend
            performNext(manual)
        }
    }

    private suspend fun performNext(manual: Boolean) {
        val wasPlaying = engine?.playing == true
        val before = capture()
        val transition = withContext(Dispatchers.Default) { before.ended(manual) }
        val structural = transition.book.queues.size != before.queues.size ||
            transition.book.queues.zip(before.queues).any { (a, b) ->
                a.entries != b.entries || a.stopAfterId != b.stopAfterId
            }
        val nextBook = if (structural) {
            transition.book.copy(revision = before.revision + 1)
        } else {
            transition.book
        }
        val trackChanged = nextBook.activeId != before.activeId ||
            nextBook.active?.currentId != before.active?.currentId
        val repeated = !manual && !trackChanged && transition.play
        val events = listeningTracker.onAdvance(
            queueId = before.active?.id,
            track = before.active?.current,
            positionMs = before.active?.positionMs ?: 0L,
            playing = wasPlaying,
            manualNext = manual,
            transitioned = trackChanged || repeated,
        )
        events.recordedPlay?.let(::recordPlayAsync)
        events.recordedSkip?.let(::recordSkipAsync)
        val activePos = nextBook.active?.positionMs ?: 0L
        mutablePositionMs.value = activePos
        mutableState.value = state.value.copy(book = nextBook, positionMs = activePos)
        engine?.apply(
            nextBook,
            wasPlaying && transition.play,
            trackChanged || nextBook.active?.positionMs != before.active?.positionMs,
        )
        val captured = capture()
        if (structural) {
            withContext(Dispatchers.IO) {
                atomicWrite(file) { QueueCodec.write(captured, it) }
                progress.delete()
            }
            lastCheckpoint = null
        } else {
            writeCheckpointIfChanged(captured)
        }
    }

    fun markUnavailable(entry: String, errorMessage: String? = null, pauseIfActive: Boolean = true) {
        commands.trySend {
            if (!state.value.ready) return@trySend
            val before = capture()
            val affectsActive = before.active?.currentId == entry
            val next = withContext(Dispatchers.Default) {
                before.copy(
                    queues = before.queues.map { q ->
                        q.copy(entries = q.entries.map { if (it.id == entry) it.copy(unavailable = true) else it })
                    },
                    revision = before.revision + 1,
                )
            }
            val activePos = next.active?.positionMs ?: 0L
            mutablePositionMs.value = activePos
            mutableState.value = state.value.copy(
                book = next,
                positionMs = activePos,
                playing = if (pauseIfActive && affectsActive) false else state.value.playing,
                error = errorMessage ?: state.value.error,
            )
            if (pauseIfActive && affectsActive) {
                engine?.releaseActiveMedia()
            } else {
                engine?.apply(next, null, false)
            }
            withContext(Dispatchers.IO) {
                atomicWrite(file) { QueueCodec.write(next, it) }
                progress.delete()
            }
            lastCheckpoint = null
            capture()
        }
    }

    fun unavailable(entry: String) = markUnavailable(entry, errorMessage = null, pauseIfActive = true)

    fun updateTrackMetadata(
        trackId: String,
        title: String? = null,
        artist: String? = null,
        album: String? = null,
        genre: String? = null,
    ) = change(clearError = false) { before ->
        before.copy(
            queues = before.queues.map { q ->
                q.copy(
                    entries = q.entries.map { entry ->
                        if (entry.id != trackId) entry
                        else entry.copy(
                            title = title?.takeIf(String::isNotBlank) ?: entry.title,
                            artist = artist ?: entry.artist,
                            album = album ?: entry.album,
                            genre = genre ?: entry.genre,
                        )
                    },
                )
            },
        )
    }

    internal fun close() {
        commands.close()
        scope.cancel()
    }

    companion object {
        private const val TAG = "PlayerRepository"

        @Volatile
        private var instance: PlayerRepository? = null

        fun get(context: Context): PlayerRepository = instance ?: synchronized(this) {
            instance ?: PlayerRepository(
                context.applicationContext,
                ListeningStatsRepository.get(context.applicationContext),
            ).also { instance = it }
        }

        private fun atomicWrite(file: AtomicFile, write: (FileOutputStream) -> Unit) {
            val stream = file.startWrite()
            try {
                write(stream)
                file.finishWrite(stream)
            } catch (failure: Throwable) {
                file.failWrite(stream)
                throw failure
            }
        }
    }
}
