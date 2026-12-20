package io.github.shmemcat.shmemplay.operations

import android.content.Context
import androidx.room.Room
import io.github.shmemcat.shmemplay.domain.BatchAction
import io.github.shmemcat.shmemplay.persistence.AppDatabase
import io.github.shmemcat.shmemplay.storage.ExactByteBackupRepository
import io.github.shmemcat.shmemplay.storage.PlaylistDocumentHandle
import io.github.shmemcat.shmemplay.storage.PlaylistDocumentStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MultiTargetOperationCoordinatorTest {
    private lateinit var context: Context
    private lateinit var storages: LinkedHashMap<String, MemoryStorage>
    private lateinit var journal: MemoryMultiJournal
    private lateinit var writeEvents: MutableList<String>
    private var nextId = 0

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.noBackupFilesDir.resolve("phase6-playlist-backups").deleteRecursively()
        storages = linkedMapOf()
        journal = MemoryMultiJournal()
        writeEvents = mutableListOf()
        nextId = 0
    }

    @Test
    fun `applies ordered batch with target scoped backups and history`() = runBlocking {
        val first = storage("first", "/storage/emulated/0/Music/one.mp3\n")
        val second = storage("second", "")
        val coordinator = coordinator()
        val preview = coordinator.preview(
            BatchAction.ADD_ONE,
            "Music/song.mp3",
            listOf(first, second),
        )

        val result = coordinator.apply(preview, "track", "DIRECT_MEDIASTORE")

        assertTrue(result is OperationOutcome.Changed)
        assertEquals(
            listOf(first.handle.documentIdentity, second.handle.documentIdentity),
            storages.values.flatMap { it.writeLog },
        )
        val row = coordinator.history().single()
        assertEquals(listOf(0, 1), row.targets.map { it.targetOrder })
        assertTrue(row.targets[0].backupName!!.contains("target-0"))
        assertTrue(row.targets[1].backupName!!.contains("target-1"))
        assertEquals(JournalState.SUCCEEDED, row.state)
    }

    @Test
    fun `failure on second target restores both in reverse order`() = runBlocking {
        val originalFirst = "/storage/emulated/0/Music/one.mp3\n".toByteArray()
        val originalSecond = "/storage/emulated/0/Music/two.mp3\n".toByteArray()
        val first = storage("first", originalFirst.decodeToString())
        val second = storage("second", originalSecond.decodeToString())
        var writes = 0
        second.failWrite = {
            writes++
            if (writes == 1) error("second-write-failed")
        }
        val result = coordinator().apply(
            coordinator().preview(
                BatchAction.ADD_ONE,
                "Music/song.mp3",
                listOf(first, second),
            ),
            "track",
            "MANUAL",
        )

        assertTrue(result is OperationOutcome.FailedSafe)
        assertArrayEquals(originalFirst, first.bytes)
        assertArrayEquals(originalSecond, second.bytes)
        assertEquals(
            listOf(
                "write-${first.handle.documentIdentity}",
                "failed-${second.handle.documentIdentity}",
                "restore-${second.handle.documentIdentity}",
                "restore-${first.handle.documentIdentity}",
            ),
            writeEvents,
        )
        assertEquals(JournalState.ROLLED_BACK, journal.rows.values.single().state)
    }

    @Test
    fun `apply refuses stale confirmation without journal or write`() = runBlocking {
        val target = storage("one", "")
        val coordinator = coordinator()
        val preview = coordinator.preview(BatchAction.ADD_ONE, "Music/song.mp3", listOf(target))
        target.bytes = "/storage/emulated/0/Music/external.mp3\n".toByteArray()

        val result = coordinator.apply(preview, "track", "MANUAL")

        assertEquals(OperationOutcome.FailedSafe(null, "confirmation-stale"), result)
        assertTrue(journal.rows.isEmpty())
        assertTrue(target.writeLog.isEmpty())
    }

    @Test
    fun `undo restores exact originals only when all targets still equal result`() = runBlocking {
        val first = storage("first", "/storage/emulated/0/Music/one.mp3\n")
        val second = storage("second", "")
        val coordinator = coordinator()
        val changed = coordinator.apply(
            coordinator.preview(BatchAction.ADD_ONE, "Music/song.mp3", listOf(first, second)),
            "track",
            "MANUAL",
        ) as OperationOutcome.Changed

        val undo = coordinator.undo(changed.operationId)

        assertTrue(undo is OperationOutcome.Changed)
        assertArrayEquals("/storage/emulated/0/Music/one.mp3\n".toByteArray(), first.bytes)
        assertArrayEquals(byteArrayOf(), second.bytes)
        assertEquals(JournalState.UNDONE, journal.rows[changed.operationId]?.state)
    }

    @Test
    fun `undo refuses entire batch when one target changed concurrently`() = runBlocking {
        val first = storage("first", "")
        val second = storage("second", "")
        val coordinator = coordinator()
        val changed = coordinator.apply(
            coordinator.preview(BatchAction.ADD_ONE, "Music/song.mp3", listOf(first, second)),
            "track",
            "MANUAL",
        ) as OperationOutcome.Changed
        second.bytes += "/storage/emulated/0/Music/external.mp3\n".toByteArray()
        val firstAfterApply = first.bytes.copyOf()

        val undo = coordinator.undo(changed.operationId)

        assertEquals(OperationOutcome.UndoRefused("concurrent-change-1"), undo)
        assertArrayEquals(firstAfterApply, first.bytes)
    }

    @Test
    fun `applyManyDirect reads once before writing and once to verify`() = runBlocking {
        val first = storage("first", "/storage/emulated/0/Music/one.mp3\n")
        val second = storage("second", "")
        val coordinator = coordinator()

        val result = coordinator.applyManyDirect(
            action = BatchAction.ADD_ONE,
            canonicalNormalizedTrackPaths = listOf("Music/song.mp3"),
            targets = listOf(first, second),
            trackIdentityRedacted = "track",
            approvalSource = "LIBRARY_BROWSER",
            requiresReconfirmation = { false },
        )

        assertTrue(result is DirectBatchResult.Completed)
        val completed = result as DirectBatchResult.Completed
        assertTrue(completed.outcome is OperationOutcome.Changed)
        assertEquals(2, first.readCount) // 1 pre-write read + 1 post-write verification reread
        assertEquals(2, second.readCount)
        assertEquals(2, completed.appliedPlan?.changes?.size)
    }

    @Test
    fun `applyManyDirect pauses for reconfirmation on drift and subsequent apply rechecks freshness`() = runBlocking {
        val target = storage("one", "/storage/emulated/0/Music/one.mp3\n")
        val coordinator = coordinator()

        val direct = coordinator.applyManyDirect(
            action = BatchAction.ADD_ONE,
            canonicalNormalizedTrackPaths = listOf("Music/song.mp3"),
            targets = listOf(target),
            trackIdentityRedacted = "track",
            approvalSource = "LIBRARY_BROWSER",
            requiresReconfirmation = { true },
        )

        assertTrue(direct is DirectBatchResult.ReconfirmationRequired)
        assertTrue(journal.rows.isEmpty())
        assertTrue(target.writeLog.isEmpty())

        // External edit while reconfirmation dialog is open must still be rejected by apply().
        target.bytes = "/storage/emulated/0/Music/other.mp3\n".toByteArray()
        val applied = coordinator.apply(
            (direct as DirectBatchResult.ReconfirmationRequired).preview,
            "track",
            "LIBRARY_BROWSER",
        )
        assertEquals(OperationOutcome.FailedSafe(null, "confirmation-stale"), applied)
    }

    @Test
    fun `room journal direct updates preserve backup metadata through write intent and completion`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val roomJournal = RoomMultiTargetOperationJournal(db)
            val first = storage("first", "/storage/emulated/0/Music/one.mp3\n")
            val second = storage("second", "")
            val roomCoordinator = MultiTargetOperationCoordinator(
                storageResolver = PlaylistDocumentStorageResolver { checkNotNull(storages[it]) },
                backups = ExactByteBackupRepository(context),
                journal = roomJournal,
                clock = OperationClock { 1234L },
                operationId = { "room-batch-${++nextId}" },
            )
            val completed = roomCoordinator.applyManyDirect(
                action = BatchAction.ADD_ONE,
                canonicalNormalizedTrackPaths = listOf("Music/song.mp3"),
                targets = listOf(first, second),
                trackIdentityRedacted = "track",
                approvalSource = "LIBRARY_BROWSER",
            ) as DirectBatchResult.Completed
            val changed = completed.outcome as OperationOutcome.Changed
            val stored = checkNotNull(roomJournal.get(changed.operationId))
            assertEquals(JournalState.SUCCEEDED, stored.state)
            assertEquals(2, stored.targets.size)
            assertTrue(stored.targets.all { !it.backupName.isNullOrBlank() && !it.backupSha256.isNullOrBlank() })

            // Undo must succeed, proving backup pointers were preserved through direct SQL updates.
            val undo = roomCoordinator.undo(changed.operationId)
            assertTrue(undo is OperationOutcome.Changed)
            assertEquals(2, (undo as OperationOutcome.Changed).occurrencesChanged)
            assertArrayEquals("/storage/emulated/0/Music/one.mp3\n".toByteArray(), first.bytes)
            assertArrayEquals(byteArrayOf(), second.bytes)
            assertEquals(JournalState.UNDONE, roomJournal.get(changed.operationId)?.state)
        } finally {
            db.close()
        }
    }

    @Test
    fun `three target failure on second restores only touched targets and never writes untouched third`() = runBlocking {
        val first = storage("first", "/storage/emulated/0/Music/one.mp3\n")
        val second = storage("second", "/storage/emulated/0/Music/two.mp3\n")
        val third = storage("third", "/storage/emulated/0/Music/three.mp3\n")
        var writes = 0
        second.failWrite = {
            writes++
            if (writes == 1) error("second-write-failed")
        }
        val coordinator = coordinator()
        val result = coordinator.apply(
            coordinator.preview(BatchAction.ADD_ONE, "Music/song.mp3", listOf(first, second, third)),
            "track",
            "MANUAL",
        )

        assertTrue(result is OperationOutcome.FailedSafe)
        assertTrue("Untouched third target must never be written or restored", third.writeLog.isEmpty() && third.restoreLog.isEmpty())
        assertEquals(
            listOf(
                "write-${first.handle.documentIdentity}",
                "failed-${second.handle.documentIdentity}",
                "restore-${second.handle.documentIdentity}",
                "restore-${first.handle.documentIdentity}",
            ),
            writeEvents,
        )
    }

    @Test
    fun `recover marks pre-write PENDING interruption FAILED_SAFE without overwriting external edits`() = runBlocking {
        val first = storage("first", "/storage/emulated/0/Music/one.mp3\n")
        val second = storage("second", "/storage/emulated/0/Music/two.mp3\n")
        val externalBytes = "/storage/emulated/0/Music/edited-in-gonemad.mp3\n".toByteArray()
        val origSha1 = ExactByteBackupRepository.sha256(first.bytes)
        val origSha2 = ExactByteBackupRepository.sha256(second.bytes)
        journal.create(
            MultiTargetJournalOperation(
                operationId = "crashed-before-write",
                action = "ADD_ONE",
                state = JournalState.PENDING,
                createdAtEpochMs = 1L,
                updatedAtEpochMs = 1L,
                trackIdentityRedacted = "track",
                approvalSource = "LIBRARY_BROWSER",
                targets = listOf(
                    MultiTargetJournalTarget(
                        targetOrder = 0,
                        documentIdentity = first.handle.documentIdentity,
                        displayName = first.handle.displayName,
                        state = JournalState.BACKED_UP,
                        originalByteSha256 = origSha1,
                        originalSemanticSha256 = origSha1,
                        expectedByteSha256 = "expected1",
                        expectedSemanticSha256 = "expected1",
                        backupName = "crashed-before-write.target-0.original",
                        backupSha256 = origSha1,
                        generatedPath = "/storage/emulated/0/Music/song.mp3",
                        originalOccurrenceIndexes = emptyList(),
                        originalOccurrenceCount = 0,
                        expectedOccurrenceCount = 1,
                    ),
                    MultiTargetJournalTarget(
                        targetOrder = 1,
                        documentIdentity = second.handle.documentIdentity,
                        displayName = second.handle.displayName,
                        state = JournalState.PENDING,
                        originalByteSha256 = origSha2,
                        originalSemanticSha256 = origSha2,
                        expectedByteSha256 = "expected2",
                        expectedSemanticSha256 = "expected2",
                        backupName = null,
                        backupSha256 = null,
                        generatedPath = "/storage/emulated/0/Music/song.mp3",
                        originalOccurrenceIndexes = emptyList(),
                        originalOccurrenceCount = 0,
                        expectedOccurrenceCount = 1,
                    ),
                ),
            ),
        )
        second.bytes = externalBytes.copyOf()

        val outcomes = coordinator().recover()

        assertEquals(JournalState.FAILED_SAFE, outcomes.single().state)
        assertArrayEquals(externalBytes, second.bytes)
        assertTrue(first.restoreLog.isEmpty() && second.restoreLog.isEmpty())
        assertFalse(coordinator().hasBlockingOperation())
    }

    @Test
    fun `recover refuses to overwrite UNKNOWN bytes and user forceRestoreBackup clears lock`() = runBlocking {
        val originalBytes = "/storage/emulated/0/Music/one.mp3\n".toByteArray()
        val first = storage("first", originalBytes.decodeToString())
        val backupRepo = ExactByteBackupRepository(context)
        val published = backupRepo.publish("torn-op", 0, originalBytes)
        val tornBytes = "/storage/emulated/0/Music/truncated".toByteArray()
        first.bytes = tornBytes.copyOf()
        journal.create(
            MultiTargetJournalOperation(
                operationId = "torn-op",
                action = "ADD_ONE",
                state = JournalState.WRITE_INTENT,
                createdAtEpochMs = 1L,
                updatedAtEpochMs = 1L,
                trackIdentityRedacted = "track",
                approvalSource = "LIBRARY_BROWSER",
                targets = listOf(
                    MultiTargetJournalTarget(
                        targetOrder = 0,
                        documentIdentity = first.handle.documentIdentity,
                        displayName = first.handle.displayName,
                        state = JournalState.WRITE_INTENT,
                        originalByteSha256 = published.sha256,
                        originalSemanticSha256 = published.sha256,
                        expectedByteSha256 = "expected",
                        expectedSemanticSha256 = "expected",
                        backupName = published.name,
                        backupSha256 = published.sha256,
                        generatedPath = "/storage/emulated/0/Music/song.mp3",
                        originalOccurrenceIndexes = emptyList(),
                        originalOccurrenceCount = 0,
                        expectedOccurrenceCount = 1,
                    ),
                ),
            ),
        )

        val coordinator = coordinator()
        val recovery = coordinator.recover().single()
        assertEquals(JournalState.RECOVERY_REQUIRED, recovery.state)
        assertEquals(listOf(RecoveryClassification.UNKNOWN), recovery.classifications)
        // Automatic recovery must NOT silently overwrite unknown bytes.
        assertArrayEquals(tornBytes, first.bytes)
        assertTrue(coordinator.hasBlockingOperation())

        // Explicit user-confirmed restore recovers exact original bytes and unblocks writes.
        val restored = coordinator.forceRestoreBackup("torn-op")
        assertTrue(restored is OperationOutcome.Changed)
        assertArrayEquals(originalBytes, first.bytes)
        assertEquals(JournalState.ROLLED_BACK, journal.get("torn-op")?.state)
        assertFalse(coordinator.hasBlockingOperation())
    }

    @Test
    fun `recover updates target states on allOriginal and marks parent UNDONE on UNDO allExpected`() = runBlocking {
        val originalBytes = "/storage/emulated/0/Music/one.mp3\n".toByteArray()
        val addedBytes = "/storage/emulated/0/Music/one.mp3\n/storage/emulated/0/Music/song.mp3\n".toByteArray()
        val target = storage("first", originalBytes.decodeToString())
        val origSha = ExactByteBackupRepository.sha256(originalBytes)
        val addedSha = ExactByteBackupRepository.sha256(addedBytes)
        val origSem = io.github.shmemcat.shmemplay.domain.SemanticChecksumV1.ofNormalizedPaths(listOf("Music/one.mp3"))
        val addedSem = io.github.shmemcat.shmemplay.domain.SemanticChecksumV1.ofNormalizedPaths(listOf("Music/one.mp3", "Music/song.mp3"))

        journal.create(
            MultiTargetJournalOperation(
                operationId = "orig-op",
                action = "ADD_ONE",
                state = JournalState.SUCCEEDED,
                createdAtEpochMs = 1L,
                updatedAtEpochMs = 1L,
                trackIdentityRedacted = "track",
                approvalSource = "LIBRARY_BROWSER",
                targets = listOf(
                    MultiTargetJournalTarget(
                        targetOrder = 0,
                        documentIdentity = target.handle.documentIdentity,
                        displayName = target.handle.displayName,
                        state = JournalState.SUCCEEDED,
                        originalByteSha256 = origSha,
                        originalSemanticSha256 = origSem,
                        expectedByteSha256 = addedSha,
                        expectedSemanticSha256 = addedSem,
                        backupName = null,
                        backupSha256 = null,
                        generatedPath = "/storage/emulated/0/Music/song.mp3",
                        originalOccurrenceIndexes = emptyList(),
                        originalOccurrenceCount = 0,
                        expectedOccurrenceCount = 1,
                    ),
                ),
            ),
        )
        journal.create(
            MultiTargetJournalOperation(
                operationId = "undo-op",
                action = "UNDO",
                state = JournalState.WRITTEN,
                createdAtEpochMs = 2L,
                updatedAtEpochMs = 2L,
                trackIdentityRedacted = "track",
                approvalSource = "LIBRARY_BROWSER",
                undoOfOperationId = "orig-op",
                targets = listOf(
                    MultiTargetJournalTarget(
                        targetOrder = 0,
                        documentIdentity = target.handle.documentIdentity,
                        displayName = target.handle.displayName,
                        state = JournalState.WRITTEN,
                        originalByteSha256 = addedSha,
                        originalSemanticSha256 = addedSem,
                        expectedByteSha256 = origSha,
                        expectedSemanticSha256 = origSem,
                        backupName = null,
                        backupSha256 = null,
                        generatedPath = "/storage/emulated/0/Music/song.mp3",
                        originalOccurrenceIndexes = listOf(1),
                        originalOccurrenceCount = 1,
                        expectedOccurrenceCount = 0,
                    ),
                ),
            ),
        )

        val outcomes = coordinator().recover()
        assertEquals(JournalState.SUCCEEDED, outcomes.single().state)
        assertEquals(JournalState.UNDONE, journal.get("orig-op")?.state)
        assertEquals(JournalState.SUCCEEDED, journal.get("undo-op")?.targets?.single()?.state)
    }

    @Test
    fun `documentIdentity uses SHA-256 avoiding 32-bit hashCode collisions and applyManyDirect catches bad paths`() = runBlocking {
        // "Aa" and "BB" have identical 32-bit Java String.hashCode() == 2112.
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertNotEquals(
            PlaylistDocumentHandle.documentIdentity("Aa"),
            PlaylistDocumentHandle.documentIdentity("BB"),
        )
        assertEquals(64, PlaylistDocumentHandle.documentIdentity("Aa").length)

        val target = storage("one", "")
        val result = coordinator().applyManyDirect(
            action = BatchAction.ADD_ONE,
            canonicalNormalizedTrackPaths = listOf("Music/bad\nline.mp3"),
            targets = listOf(target),
            trackIdentityRedacted = "track",
            approvalSource = "LIBRARY_BROWSER",
        )
        assertTrue(result is DirectBatchResult.Completed)
        assertTrue((result as DirectBatchResult.Completed).outcome is OperationOutcome.FailedSafe)
    }

    @Test
    fun `undo reads each target once before write and prunes undone backups`() = runBlocking {
        val target = storage("one", "/storage/emulated/0/Music/one.mp3\n")
        val coordinator = coordinator()
        val applied = coordinator.apply(
            coordinator.preview(BatchAction.ADD_ONE, "Music/song.mp3", listOf(target)),
            "track",
            "MANUAL",
        ) as OperationOutcome.Changed
        val readsBeforeUndo = target.readCount

        val undone = coordinator.undo(applied.operationId) as OperationOutcome.Changed

        assertEquals(1, undone.occurrencesChanged)
        // 1 pre-write read + 1 post-write verification reread (not 3).
        assertEquals(2, target.readCount - readsBeforeUndo)
        val backupDir = context.noBackupFilesDir.resolve("phase6-playlist-backups")
        val remainingBackups = backupDir.listFiles()?.map { it.name }.orEmpty()
        assertTrue("Undone operation's backup should be pruned, found: $remainingBackups", remainingBackups.isEmpty())
    }

    private fun storage(identity: String, content: String) =
        MemoryStorage(identity, content.toByteArray(), writeEvents).also {
            storages[it.handle.documentIdentity] = it
        }

    private fun coordinator() = MultiTargetOperationCoordinator(
        storageResolver = PlaylistDocumentStorageResolver { checkNotNull(storages[it]) },
        backups = ExactByteBackupRepository(context),
        journal = journal,
        clock = OperationClock { 1234L },
        operationId = { "batch-${++nextId}" },
    )

    private class MemoryStorage(
        identity: String,
        initial: ByteArray,
        private val writeEvents: MutableList<String>,
    ) : PlaylistDocumentStorage {
        override val handle = PlaylistDocumentHandle(
            "tree",
            "document-$identity",
            identity,
            "$identity.m3u",
        )
        var bytes = initial
        var failWrite: (() -> Unit)? = null
        val writeLog = mutableListOf<String>()
        val restoreLog = mutableListOf<String>()
        var readCount = 0
        private var successfulWrites = 0
        private var attempts = 0

        override fun readExact(): ByteArray {
            readCount++
            return bytes.copyOf()
        }

        override fun overwriteExact(bytes: ByteArray) {
            attempts++
            try {
                failWrite?.invoke()
            } catch (failure: Throwable) {
                writeEvents += "failed-${handle.documentIdentity}"
                throw failure
            }
            val restoring = successfulWrites > 0 || attempts > 1
            if (restoring) {
                restoreLog += handle.documentIdentity
                writeEvents += "restore-${handle.documentIdentity}"
            } else {
                writeLog += handle.documentIdentity
                writeEvents += "write-${handle.documentIdentity}"
            }
            successfulWrites++
            this.bytes = bytes.copyOf()
        }
    }

    private class MemoryMultiJournal : MultiTargetOperationJournal {
        val rows = linkedMapOf<String, MultiTargetJournalOperation>()

        override suspend fun create(operation: MultiTargetJournalOperation) {
            check(rows.put(operation.operationId, operation) == null)
        }

        override suspend fun updateOperation(
            operationId: String,
            state: JournalState,
            now: Long,
            errorCode: String?,
        ) {
            val row = checkNotNull(rows[operationId])
            rows[operationId] = row.copy(
                state = state,
                updatedAtEpochMs = now,
                errorCode = errorCode,
            )
        }

        override suspend fun updateTarget(
            operationId: String,
            targetOrder: Int,
            state: JournalState,
            backupName: String?,
            backupSha256: String?,
            errorCode: String?,
        ) {
            val row = checkNotNull(rows[operationId])
            rows[operationId] = row.copy(
                targets = row.targets.map {
                    if (it.targetOrder != targetOrder) it else it.copy(
                        state = state,
                        backupName = backupName ?: it.backupName,
                        backupSha256 = backupSha256 ?: it.backupSha256,
                        errorCode = errorCode,
                    )
                },
            )
        }

        override suspend fun get(operationId: String) = rows[operationId]

        override suspend fun nonTerminal() = rows.values.filter {
            it.state !in setOf(
                JournalState.SUCCEEDED,
                JournalState.SKIPPED,
                JournalState.ROLLED_BACK,
                JournalState.UNDONE,
                JournalState.FAILED_SAFE,
            )
        }

        override suspend fun history() = rows.values.toList().asReversed()

        override suspend fun hasBlockingOperation() = nonTerminal().isNotEmpty()
    }
}
