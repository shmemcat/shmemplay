package io.github.shmemcat.shmemplay.operations

import androidx.room.withTransaction
import io.github.shmemcat.shmemplay.persistence.AppDatabase
import io.github.shmemcat.shmemplay.persistence.PlaylistOperationEntity
import io.github.shmemcat.shmemplay.persistence.PlaylistOperationTargetEntity

enum class JournalState {
    PENDING,
    BACKED_UP,
    WRITE_INTENT,
    WRITTEN,
    VERIFYING,
    SUCCEEDED,
    SKIPPED,
    ROLLBACK_INTENT,
    ROLLED_BACK,
    RECOVERY_REQUIRED,
    FAILED_SAFE,
    UNDONE,
}

data class MultiTargetJournalOperation(
    val operationId: String,
    val action: String,
    val state: JournalState,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val trackIdentityRedacted: String,
    val approvalSource: String,
    val targets: List<MultiTargetJournalTarget>,
    val errorCode: String? = null,
    val undoOfOperationId: String? = null,
)

data class MultiTargetJournalTarget(
    val targetId: Long = 0,
    val targetOrder: Int,
    val documentIdentity: String,
    val displayName: String,
    val state: JournalState,
    val originalExisted: Boolean = true,
    val originalByteSha256: String,
    val originalSemanticSha256: String,
    val expectedByteSha256: String,
    val expectedSemanticSha256: String,
    val backupName: String? = null,
    val backupSha256: String? = null,
    val generatedPath: String,
    val originalOccurrenceIndexes: List<Int>,
    val originalOccurrenceCount: Int,
    val expectedOccurrenceCount: Int,
    val errorCode: String? = null,
)

interface MultiTargetOperationJournal {
    suspend fun create(operation: MultiTargetJournalOperation)
    suspend fun updateOperation(
        operationId: String,
        state: JournalState,
        now: Long,
        errorCode: String? = null,
    )
    suspend fun updateTarget(
        operationId: String,
        targetOrder: Int,
        state: JournalState,
        backupName: String? = null,
        backupSha256: String? = null,
        errorCode: String? = null,
    )
    suspend fun markBackedUp(
        operationId: String,
        targetBackups: List<Triple<Int, String, String>>,
        now: Long,
    ) {
        targetBackups.forEach { (order, backupName, backupSha256) ->
            updateTarget(operationId, order, JournalState.BACKED_UP, backupName, backupSha256)
        }
        updateOperation(operationId, JournalState.BACKED_UP, now)
    }
    suspend fun markWriteIntent(
        operationId: String,
        targetOrder: Int,
        now: Long,
        updateOperationRow: Boolean = true,
    ) {
        updateTarget(operationId, targetOrder, JournalState.WRITE_INTENT)
        if (updateOperationRow) updateOperation(operationId, JournalState.WRITE_INTENT, now)
    }
    suspend fun completeSucceeded(
        operationId: String,
        targetCount: Int,
        undoOfOperationId: String?,
        now: Long,
    ) {
        for (order in 0 until targetCount) {
            updateTarget(operationId, order, JournalState.SUCCEEDED)
        }
        if (undoOfOperationId != null) {
            completeUndo(operationId, undoOfOperationId, now)
        } else {
            updateOperation(operationId, JournalState.SUCCEEDED, now)
        }
    }
    suspend fun completeUndo(
        undoOperationId: String,
        originalOperationId: String,
        now: Long,
    ) {
        updateOperation(undoOperationId, JournalState.SUCCEEDED, now)
        updateOperation(originalOperationId, JournalState.UNDONE, now)
    }
    suspend fun get(operationId: String): MultiTargetJournalOperation?
    suspend fun nonTerminal(): List<MultiTargetJournalOperation>
    suspend fun history(): List<MultiTargetJournalOperation>
    suspend fun hasBlockingOperation(): Boolean
}

class RoomMultiTargetOperationJournal(private val database: AppDatabase) :
    MultiTargetOperationJournal {
    private val dao = database.playlistOperationDao()

    override suspend fun create(operation: MultiTargetJournalOperation) =
        database.withTransaction {
            require(operation.targets.isNotEmpty()) { "operation-requires-targets" }
            require(operation.targets.map { it.targetOrder } == operation.targets.indices.toList()) {
                "targets-must-be-contiguous-and-ordered"
            }
            dao.insertOperation(operation.toEntity())
            operation.targets.forEach { dao.insertTarget(it.toEntity(operation.operationId)) }
        }

    override suspend fun updateOperation(
        operationId: String,
        state: JournalState,
        now: Long,
        errorCode: String?,
    ) {
        val updated = dao.updateOperationState(operationId, state.name, now, errorCode)
        check(updated == 1) { "journal-operation-missing" }
    }

    override suspend fun updateTarget(
        operationId: String,
        targetOrder: Int,
        state: JournalState,
        backupName: String?,
        backupSha256: String?,
        errorCode: String?,
    ) {
        val updated = dao.updateTargetState(
            operationId = operationId,
            targetOrder = targetOrder,
            state = state.name,
            backupName = backupName,
            backupSha256 = backupSha256,
            errorCode = errorCode,
        )
        check(updated == 1) { "journal-target-missing" }
    }

    override suspend fun markBackedUp(
        operationId: String,
        targetBackups: List<Triple<Int, String, String>>,
        now: Long,
    ) = database.withTransaction {
        targetBackups.forEach { (order, backupName, backupSha256) ->
            val updated = dao.updateTargetState(
                operationId = operationId,
                targetOrder = order,
                state = JournalState.BACKED_UP.name,
                backupName = backupName,
                backupSha256 = backupSha256,
                errorCode = null,
            )
            check(updated == 1) { "journal-target-missing" }
        }
        val opUpdated = dao.updateOperationState(
            operationId = operationId,
            state = JournalState.BACKED_UP.name,
            updatedAtEpochMs = now,
            errorCode = null,
        )
        check(opUpdated == 1) { "journal-operation-missing" }
    }

    override suspend fun markWriteIntent(
        operationId: String,
        targetOrder: Int,
        now: Long,
        updateOperationRow: Boolean,
    ) = database.withTransaction {
        val targetUpdated = dao.updateTargetState(
            operationId = operationId,
            targetOrder = targetOrder,
            state = JournalState.WRITE_INTENT.name,
            backupName = null,
            backupSha256 = null,
            errorCode = null,
        )
        check(targetUpdated == 1) { "journal-target-missing" }
        if (updateOperationRow) {
            val opUpdated = dao.updateOperationState(
                operationId = operationId,
                state = JournalState.WRITE_INTENT.name,
                updatedAtEpochMs = now,
                errorCode = null,
            )
            check(opUpdated == 1) { "journal-operation-missing" }
        }
    }

    override suspend fun completeSucceeded(
        operationId: String,
        targetCount: Int,
        undoOfOperationId: String?,
        now: Long,
    ) = database.withTransaction {
        for (order in 0 until targetCount) {
            val updated = dao.updateTargetState(
                operationId = operationId,
                targetOrder = order,
                state = JournalState.SUCCEEDED.name,
                backupName = null,
                backupSha256 = null,
                errorCode = null,
            )
            check(updated == 1) { "journal-target-missing" }
        }
        val opUpdated = dao.updateOperationState(
            operationId = operationId,
            state = JournalState.SUCCEEDED.name,
            updatedAtEpochMs = now,
            errorCode = null,
        )
        check(opUpdated == 1) { "journal-operation-missing" }
        if (undoOfOperationId != null) {
            val originalUpdated = dao.updateOperationState(
                operationId = undoOfOperationId,
                state = JournalState.UNDONE.name,
                updatedAtEpochMs = now,
                errorCode = null,
            )
            check(originalUpdated == 1) { "journal-operation-missing" }
        }
    }

    override suspend fun completeUndo(
        undoOperationId: String,
        originalOperationId: String,
        now: Long,
    ) = database.withTransaction {
        val undoUpdated = dao.updateOperationState(
            operationId = undoOperationId,
            state = JournalState.SUCCEEDED.name,
            updatedAtEpochMs = now,
            errorCode = null,
        )
        check(undoUpdated == 1) { "journal-operation-missing" }
        val originalUpdated = dao.updateOperationState(
            operationId = originalOperationId,
            state = JournalState.UNDONE.name,
            updatedAtEpochMs = now,
            errorCode = null,
        )
        check(originalUpdated == 1) { "journal-operation-missing" }
    }

    override suspend fun get(operationId: String): MultiTargetJournalOperation? =
        dao.get(operationId)?.let { row -> row.operation.toModel(row.targets) }

    override suspend fun nonTerminal(): List<MultiTargetJournalOperation> =
        dao.nonTerminal().map { row -> row.operation.toModel(row.targets) }

    override suspend fun history(): List<MultiTargetJournalOperation> =
        dao.historyWithTargets().map { row -> row.operation.toModel(row.targets) }

    override suspend fun hasBlockingOperation(): Boolean = dao.blockingCount() != 0

    private fun MultiTargetJournalOperation.toEntity() = PlaylistOperationEntity(
        operationId = operationId,
        action = action,
        state = state.name,
        createdAtEpochMs = createdAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        trackIdentityRedacted = trackIdentityRedacted,
        approvalSource = approvalSource,
        errorCode = errorCode,
        undoOfOperationId = undoOfOperationId,
    )

    private fun MultiTargetJournalTarget.toEntity(operationId: String) =
        PlaylistOperationTargetEntity(
            targetId = targetId,
            operationId = operationId,
            targetOrder = targetOrder,
            documentIdentity = documentIdentity,
            displayName = displayName,
            state = state.name,
            originalExisted = originalExisted,
            originalByteSha256 = originalByteSha256,
            originalSemanticSha256 = originalSemanticSha256,
            expectedByteSha256 = expectedByteSha256,
            expectedSemanticSha256 = expectedSemanticSha256,
            backupName = backupName,
            backupSha256 = backupSha256,
            generatedPath = generatedPath,
            originalOccurrenceIndexes = originalOccurrenceIndexes.joinToString(","),
            originalOccurrenceCount = originalOccurrenceCount,
            expectedOccurrenceCount = expectedOccurrenceCount,
            errorCode = errorCode,
        )

    private fun PlaylistOperationEntity.toModel(
        targets: List<PlaylistOperationTargetEntity>,
    ) = MultiTargetJournalOperation(
        operationId = operationId,
        action = action,
        state = JournalState.valueOf(state),
        createdAtEpochMs = createdAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        trackIdentityRedacted = trackIdentityRedacted,
        approvalSource = approvalSource,
        errorCode = errorCode,
        undoOfOperationId = undoOfOperationId,
        targets = targets.sortedBy { it.targetOrder }.map { it.toModel() },
    )

    private fun PlaylistOperationTargetEntity.toModel() = MultiTargetJournalTarget(
        targetId = targetId,
        targetOrder = targetOrder,
        documentIdentity = documentIdentity,
        displayName = displayName,
        state = JournalState.valueOf(state),
        originalExisted = originalExisted,
        originalByteSha256 = originalByteSha256,
        originalSemanticSha256 = originalSemanticSha256,
        expectedByteSha256 = expectedByteSha256,
        expectedSemanticSha256 = expectedSemanticSha256,
        backupName = backupName,
        backupSha256 = backupSha256,
        generatedPath = generatedPath,
        originalOccurrenceIndexes = originalOccurrenceIndexes.split(',')
            .filter(String::isNotEmpty)
            .map(String::toInt),
        originalOccurrenceCount = originalOccurrenceCount,
        expectedOccurrenceCount = expectedOccurrenceCount,
        errorCode = errorCode,
    )
}
