package io.github.shmemcat.shmemplay.player

import android.content.ContextWrapper
import android.os.Looper
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
@LooperMode(LooperMode.Mode.PAUSED)
class PlayerRepositoryTest {
    @Test fun deletingActiveResumesPreviousQueueAtItsOwnPositionAndPreservesPlayState() {
        for (playing in listOf(true, false)) {
            val directory = Files.createTempDirectory("queue-delete-test").toFile()
            val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) { override fun getFilesDir() = directory }
            val saved = QueueBook().create("one", "One", listOf(QueueTrack("a", "content://a", "A")), "a")
                .edit("one") { it.copy(positionMs = 12345) }
                .create("two", "Two", listOf(QueueTrack("b", "content://b", "B")), "b")
            File(directory, "player-queues-v1.bin").outputStream().use { QueueCodec.write(saved, it) }
            val repository = PlayerRepository(context)
            try {
                waitUntil { repository.state.value.ready }
                val engine = Engine(); repository.attach(engine)
                engine.playing = playing; engine.positionMs = 45678
                repository.delete("two")
                waitUntil { engine.queue == "one" }
                assertEquals("a", engine.current)
                assertEquals(12345, engine.positionMs)
                assertEquals(playing, engine.playing)
                assertEquals("one", File(directory, "player-queues-v1.bin").inputStream().use(QueueCodec::read).activeId)
                repository.delete("one")
                waitUntil { repository.state.value.book.queues.isEmpty() }
                assertNull(engine.current)
                assertFalse(engine.playing)
            } finally { repository.close(); directory.deleteRecursively() }
        }
    }
    @Test fun controllerSelectionAndPlayAreSerializedAndPersistTheSameQueue() {
        val directory = Files.createTempDirectory("car-queue-test").toFile()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) { override fun getFilesDir() = directory }
        val saved = QueueBook().create("one", "One", listOf(QueueTrack("a", "content://a", "A")), "a")
            .edit("one") { it.copy(positionMs = 12345) }
            .create("two", "Two", listOf(QueueTrack("a", "content://a", "A"), QueueTrack("b", "content://b", "B")), "a")
        File(directory, "player-queues-v1.bin").outputStream().use { QueueCodec.write(saved, it) }
        val repository = PlayerRepository(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val engine = Engine(); repository.attach(engine)
            // Issue commands before disk restoration finishes, as a cold car/headset connection does.
            val selection = scope.async { repository.selectFromController(QueueMediaLibrary.Selection("one", null), null) }
            val play = scope.async { repository.setPlayingFromController(true) }
            waitUntil { selection.isCompleted && play.isCompleted }
            runBlocking { selection.await(); play.await() }
            assertTrue(engine.playing)
            assertEquals("one", engine.queue)
            assertEquals(12345, engine.positionMs)
            assertEquals(2, repository.state.value.book.queues.size)
            val next = scope.async { repository.selectFromController(QueueMediaLibrary.Selection("two", "b"), null) }
            waitUntil { next.isCompleted }; runBlocking { next.await() }
            assertFalse(engine.playing) // prepare-from-ID must not start audio itself.
            assertEquals("b", engine.current)
            assertEquals(0, engine.positionMs)
            assertEquals(12345, repository.state.value.book.queues.first().positionMs)
            val revision = repository.state.value.book.revision
            val invalid = scope.async { runCatching { repository.selectFromController(QueueMediaLibrary.Selection("two", "gone"), null) } }
            waitUntil { invalid.isCompleted }
            assertTrue(runBlocking { invalid.await() }.isFailure)
            assertEquals(revision, repository.state.value.book.revision)
            assertEquals("two", File(directory, "player-queues-v1.bin").inputStream().use(QueueCodec::read).activeId)
        } finally { scope.cancel(); repository.close(); directory.deleteRecursively() }
    }
    private class Engine:PlaybackEngine {
        override var positionMs=0L
        override var playing=false
        var queue:String?=null
        var current:String?=null
        var starts=0
        override fun apply(book:QueueBook,play:Boolean?,seek:Boolean) {
            if(queue!=book.activeId || current!=book.active?.currentId || seek) {starts++;positionMs=book.active?.positionMs?:0}
            queue=book.activeId;current=book.active?.currentId
            if(play!=null)playing=play
            if(current==null)playing=false
        }
    }
    private fun waitUntil(check:()->Boolean) {
        val deadline=System.currentTimeMillis()+10000
        while(!check() && System.currentTimeMillis()<deadline){shadowOf(Looper.getMainLooper()).idle();Thread.sleep(10)}
        assertTrue("Timed out waiting for queue repository",check())
    }
    @Test fun diskRestoreIsPausedAndBrowsingNeverRestartsAudio() {
        val directory=Files.createTempDirectory("queue-store-test").toFile()
        val context=object:ContextWrapper(RuntimeEnvironment.getApplication()) {override fun getFilesDir()=directory}
        val repository=PlayerRepository(context)
        try {
            waitUntil{repository.state.value.ready}
            val engine=Engine();repository.attach(engine)
            repository.createSnapshot("One",listOf(QueueTrack("A","content://a","A"),QueueTrack("B","content://b","B")),"A")
            waitUntil{repository.state.value.book.queues.size==1 && engine.playing}
            engine.positionMs=12345
            repository.createSnapshot("Two",listOf(QueueTrack("C","content://c","C")),"C")
            waitUntil{repository.state.value.book.queues.size==2}
            val first=repository.state.value.book.queues.first();val second=repository.state.value.book.activeId
            val starts=engine.starts
            repository.view(first.id)
            waitUntil{repository.state.value.book.viewedId==first.id}
            assertEquals(second,repository.state.value.book.activeId);assertEquals(starts,engine.starts)
            assertEquals(12345,repository.state.value.book.viewed!!.positionMs)
            repository.checkpoint()
            waitUntil{File(directory,"player-positions-v1.json").exists()}
            repository.close()
            val restored=PlayerRepository(context)
            try {
                waitUntil{restored.state.value.ready}
                val after=Engine();restored.attach(after)
                assertFalse(after.playing)
                assertEquals(first.id,restored.state.value.book.viewedId)
                assertEquals(second,restored.state.value.book.activeId)
                restored.resume(first.id)
                waitUntil{after.queue==first.id && after.playing}
                assertEquals(12345,after.positionMs)
            } finally {restored.close()}
        } finally {repository.close();directory.deleteRecursively()}
    }
    @Test fun shuffleAndPlayPersistsANewQueueAndStartsItsFirstRandomEntry() {
        val directory = Files.createTempDirectory("shuffle-play-test").toFile()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) { override fun getFilesDir() = directory }
        val repository = PlayerRepository(context)
        try {
            waitUntil { repository.state.value.ready }
            val engine = Engine(); repository.attach(engine)
            repository.createSnapshot("Original", listOf(QueueTrack("A", "content://a", "A")), "A")
            waitUntil { repository.state.value.book.queues.size == 1 }
            val source = (1L..4L).map { id -> io.github.shmemcat.shmemplay.tracks.LibraryTrack(
                io.github.shmemcat.shmemplay.tracks.MediaStoreIdentity("external_primary", id),
                android.net.Uri.parse("content://fixture/" + id), "Track" + id + ".mp3", "Music/",
                "Track " + id, "", "", "", 60000, null) }
            repository.shuffleAndPlay("Playlist", source + source.first())
            waitUntil { repository.state.value.book.queues.size == 2 && engine.playing }
            val queue = repository.state.value.book.active!!
            assertTrue(queue.policy.shuffle)
            assertEquals(4, queue.entries.size)
            assertEquals(queue.entries.first().id, engine.current)
            assertEquals(source.map { it.stableId }, queue.shuffled(false).entries.map { it.id })
            assertEquals("Original", repository.state.value.book.queues.first().name)
            val saved = File(directory, "player-queues-v1.bin").inputStream().use(QueueCodec::read)
            assertEquals(queue.id, saved.activeId)
            assertTrue(saved.active!!.policy.shuffle)
        } finally { repository.close(); directory.deleteRecursively() }
    }
    @Test fun queueSearchActionsCreateNewQueuesFromPlayableMatchesWithoutChangingSource() {
        val directory = Files.createTempDirectory("queue-search-play-test").toFile()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) { override fun getFilesDir() = directory }
        val sourceEntries = listOf(
            QueueTrack("A", "content://a", "Saved A", unavailable = true),
            QueueTrack("B", "content://b", "Saved B", artist = "Old Artist"),
            QueueTrack("C", "content://c", "Saved C"),
        )
        val source = QueueBook().create("source", "Source", sourceEntries, "B", shuffle = true)
        File(directory, "player-queues-v1.bin").outputStream().use { QueueCodec.write(source, it) }
        val repository = PlayerRepository(context)
        try {
            waitUntil { repository.state.value.ready }
            val engine = Engine(); repository.attach(engine)
            val matches = listOf(sourceEntries[0], sourceEntries[2], sourceEntries[1])
            repository.playQueueMatchesInOrder("Search - saved", matches)
            waitUntil { repository.state.value.book.queues.size == 2 && engine.playing }
            val ordered = repository.state.value.book.active!!
            assertEquals(listOf(sourceEntries[2], sourceEntries[1]), ordered.entries)
            assertEquals("C", ordered.currentId)
            assertFalse(ordered.policy.shuffle)
            assertEquals(source.queues.single(), repository.state.value.book.queues.first())

            repository.shuffleQueueMatches("Search - saved", matches)
            waitUntil { repository.state.value.book.queues.size == 3 }
            val shuffled = repository.state.value.book.active!!
            assertTrue(shuffled.policy.shuffle)
            assertEquals(listOf(sourceEntries[2], sourceEntries[1]), shuffled.shuffled(false).entries)
            assertEquals(shuffled.entries.first().id, shuffled.currentId)
            assertEquals(source.queues.single(), repository.state.value.book.queues.first())
        } finally { repository.close(); directory.deleteRecursively() }
    }
    @Test fun corruptSavedQueuesAreRetainedAndBlockMutations() {
        val directory=Files.createTempDirectory("queue-corrupt-test").toFile()
        val file=File(directory,"player-queues-v1.bin");val bytes=byteArrayOf(1,2,3,4);file.writeBytes(bytes)
        val context=object:ContextWrapper(RuntimeEnvironment.getApplication()) {override fun getFilesDir()=directory}
        val repository=PlayerRepository(context)
        try {
            waitUntil{repository.state.value.error!=null}
            assertFalse(repository.state.value.ready)
            repository.createSnapshot("A",listOf(QueueTrack("A","content://a","A")),"A")
            shadowOf(Looper.getMainLooper()).idle()
            assertArrayEquals(bytes,file.readBytes())
        } finally {repository.close();directory.deleteRecursively()}
    }
    @Test fun staleCheckpointCannotUndoANewerSeek() {
        val directory=Files.createTempDirectory("queue-generation-test").toFile()
        val book=QueueBook().create("q","Queue",listOf(QueueTrack("a","content://a","A")),"a").copy(revision=2)
        File(directory,"player-queues-v1.bin").outputStream().use{QueueCodec.write(book,it)}
        File(directory,"player-positions-v1.json").writeText("""{"revision":1,"q":{"entry":"a","position":99999}}""")
        val context=object:ContextWrapper(RuntimeEnvironment.getApplication()) {override fun getFilesDir()=directory}
        val repository=PlayerRepository(context)
        try{waitUntil{repository.state.value.ready};assertEquals(0,repository.state.value.book.active!!.positionMs)}finally{repository.close();directory.deleteRecursively()}
    }
    @Test fun recordsEarlySkipsAndRepeatPlaysThroughRepository() {
        val directory = Files.createTempDirectory("listening-stats-repo-test").toFile()
        val tracks = listOf(
            QueueTrack("a", "content://a", "Song A", "Artist A", "Album A", durationMs = 10_000L, filename = "a.mp3", relativePath = "Music/"),
            QueueTrack("b", "content://b", "Song B", "Artist B", "Album B", durationMs = 100_000L, filename = "b.mp3", relativePath = "Music/"),
            QueueTrack("c", "content://c", "Song C", "Artist C", "Album C", durationMs = 100_000L, filename = "c.mp3", relativePath = "Music/"),
            QueueTrack("d", "content://d", "Song D", "Artist D", "Album D", durationMs = 100_000L, filename = "d.mp3", relativePath = "Music/"),
        )
        val book = QueueBook().create("q", "Queue", tracks, "a")
        File(directory, "player-queues-v1.bin").outputStream().use { QueueCodec.write(book, it) }
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) { override fun getFilesDir() = directory }
        val recordedPlays = java.util.Collections.synchronizedList(mutableListOf<String>())
        val recordedSkips = java.util.Collections.synchronizedList(mutableListOf<Triple<String, Boolean, Boolean>>())
        val recorder = object : ListeningStatsRecorder {
            override suspend fun recordPlay(track: QueueTrack, listenedMs: Long, nowEpochMs: Long) { recordedPlays += track.id }
            override suspend fun recordSkip(
                track: QueueTrack,
                withinEarlyThreshold: Boolean,
                withinFirstHalf: Boolean,
                nowEpochMs: Long,
            ) {
                recordedSkips += Triple(track.id, withinEarlyThreshold, withinFirstHalf)
            }
        }
        val repository = PlayerRepository(context, recorder)
        try {
            waitUntil { repository.state.value.ready }
            val engine = Engine(); repository.attach(engine)
            engine.playing = true

            // Rapid skip on track A at 0ms -> counts as both <=10s and <50%.
            engine.positionMs = 0L
            repository.next(manual = true)
            waitUntil { engine.current == "b" && recordedSkips.size == 1 }
            assertEquals(listOf(Triple("a", true, true)), recordedSkips.toList())

            // Listen to 70% of track B (70s of 100s) -> counts play #1.
            var pos = 0L
            repeat(70) {
                pos += 1_000L
                engine.positionMs = pos
                repository.tick()
            }
            waitUntil { recordedPlays.size == 1 }
            assertEquals(listOf("b"), recordedPlays.toList())

            // Hit Previous to restart track B, then listen to 70% again -> counts play #2!
            repository.previous()
            waitUntil { engine.positionMs == 0L }
            pos = 0L
            repeat(70) {
                pos += 1_000L
                engine.positionMs = pos
                repository.tick()
            }
            waitUntil { recordedPlays.size == 2 }
            assertEquals(listOf("b", "b"), recordedPlays.toList())

            // Manual next on track B at 70s (past 50% and play recorded) -> does NOT count as skip.
            repository.next(manual = true)
            waitUntil { engine.current == "c" }
            assertEquals(listOf(Triple("a", true, true)), recordedSkips.toList())

            // Listen to 30s of track C (100s duration: >10s, <50%) and hit Next -> first-half skip only.
            pos = 0L
            repeat(30) {
                pos += 1_000L
                engine.positionMs = pos
                repository.tick()
            }
            repository.next(manual = true)
            waitUntil { recordedSkips.size == 2 }
            assertEquals(
                listOf(Triple("a", true, true), Triple("c", false, true)),
                recordedSkips.toList(),
            )
        } finally {
            repository.close()
            directory.deleteRecursively()
        }
    }

    @Test fun markUnavailablePreservesErrorMessageAndReleasesActiveEngine() {
        val directory = Files.createTempDirectory("unavailable-error-test").toFile()
        val tracks = listOf(QueueTrack("a", "content://a", "Song A", durationMs = 60_000L))
        File(directory, "player-queues-v1.bin").outputStream().use { QueueCodec.write(QueueBook().create("q", "Queue", tracks, "a"), it) }
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) { override fun getFilesDir() = directory }
        val repository = PlayerRepository(context)
        try {
            waitUntil { repository.state.value.ready }
            val engine = Engine(); repository.attach(engine)
            engine.playing = true
            repository.markUnavailable("a", "Saved song missing", pauseIfActive = true)
            waitUntil { repository.state.value.book.active!!.entries.single().unavailable }
            assertEquals("Saved song missing", repository.state.value.error)
            assertFalse(engine.playing)
        } finally {
            repository.close()
            directory.deleteRecursively()
        }
    }

    @Test fun seekByAccumulatesRapidTapsAndTickDoesNotReemitUiState() {
        val directory = Files.createTempDirectory("seekby-tick-test").toFile()
        val tracks = listOf(QueueTrack("a", "content://a", "Song A", durationMs = 120_000L))
        File(directory, "player-queues-v1.bin").outputStream().use { QueueCodec.write(QueueBook().create("q", "Queue", tracks, "a"), it) }
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) { override fun getFilesDir() = directory }
        val repository = PlayerRepository(context)
        try {
            waitUntil { repository.state.value.ready }
            val engine = Engine(); repository.attach(engine)
            engine.playing = true
            val initialBinMod = File(directory, "player-queues-v1.bin").lastModified()
            val initialRevision = repository.state.value.book.revision
            repository.seekBy(10_000L)
            repository.seekBy(10_000L)
            repository.seekBy(10_000L)
            waitUntil { engine.positionMs == 30_000L }
            assertEquals(30_000L, repository.positionMs.value)
            assertEquals(initialRevision, repository.state.value.book.revision)
            assertEquals(initialBinMod, File(directory, "player-queues-v1.bin").lastModified())
            assertTrue(File(directory, "player-positions-v1.json").exists())

            val beforeState = repository.state.value
            engine.positionMs = 31_500L
            repository.tick()
            assertEquals(31_500L, repository.positionMs.value)
            assertSame(beforeState, repository.state.value)
        } finally {
            repository.close()
            directory.deleteRecursively()
        }
    }

    @Test fun resetCorruptStoreArchivesFileAndUnlocksRepository() {
        val directory = Files.createTempDirectory("corrupt-reset-test").toFile()
        val corruptBytes = byteArrayOf(9, 8, 7, 6)
        File(directory, "player-queues-v1.bin").writeBytes(corruptBytes)
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) { override fun getFilesDir() = directory }
        val repository = PlayerRepository(context)
        try {
            waitUntil { repository.state.value.corruptStore }
            assertFalse(repository.state.value.ready)
            repository.resetCorruptStore()
            waitUntil { repository.state.value.ready && !repository.state.value.corruptStore }
            assertNull(repository.state.value.error)
            val archived = directory.listFiles()?.firstOrNull { it.name.startsWith("player-queues-v1.bin.corrupt-") }
            assertNotNull(archived)
            assertArrayEquals(corruptBytes, archived!!.readBytes())
        } finally {
            repository.close()
            directory.deleteRecursively()
        }
    }

    @Test fun sortClearsShuffleAndMetadataUpdatePropagatesToSavedQueues() {
        val directory = Files.createTempDirectory("sort-meta-test").toFile()
        val tracks = listOf(
            QueueTrack("b", "content://b", "Beta"),
            QueueTrack("a", "content://a", "Alpha"),
        )
        val book = QueueBook().create("q", "Queue", tracks, "b", shuffle = true)
        File(directory, "player-queues-v1.bin").outputStream().use { QueueCodec.write(book, it) }
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) { override fun getFilesDir() = directory }
        val repository = PlayerRepository(context)
        try {
            waitUntil { repository.state.value.ready }
            repository.sort("q", "Title")
            waitUntil { !repository.state.value.book.active!!.policy.shuffle }
            assertEquals(listOf("a", "b"), repository.state.value.book.active!!.entries.map { it.id })

            repository.updateTrackMetadata("a", title = "Alpha Edited", artist = "New Artist")
            waitUntil { repository.state.value.book.active!!.entries.first { it.id == "a" }.title == "Alpha Edited" }
            assertEquals("New Artist", repository.state.value.book.active!!.entries.first { it.id == "a" }.artist)
        } finally {
            repository.close()
            directory.deleteRecursively()
        }
    }
}

