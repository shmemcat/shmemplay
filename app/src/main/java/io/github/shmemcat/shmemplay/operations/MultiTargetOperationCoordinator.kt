package io.github.shmemcat.shmemplay.operations

import io.github.shmemcat.shmemplay.domain.BatchAction
import io.github.shmemcat.shmemplay.domain.BatchOperationPlan
import io.github.shmemcat.shmemplay.domain.BatchOperationPlannerV1
import io.github.shmemcat.shmemplay.domain.BatchTargetDecision
import io.github.shmemcat.shmemplay.domain.BatchTargetInput
import io.github.shmemcat.shmemplay.domain.CanonicalGoneMadProfileV1
import io.github.shmemcat.shmemplay.domain.M3uParserV1
import io.github.shmemcat.shmemplay.domain.ManyTrackBatchOperationPlannerV2
import io.github.shmemcat.shmemplay.domain.PRIMARY_STORAGE_ROOT
import io.github.shmemcat.shmemplay.domain.ParseResult
import io.github.shmemcat.shmemplay.domain.SemanticChecksumV1
import io.github.shmemcat.shmemplay.storage.ExactByteBackupRepository
import io.github.shmemcat.shmemplay.storage.PlaylistDocumentStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.UUID

fun interface OperationClock {
    fun nowEpochMillis(): Long
}

enum class FailurePoint {
    BEFORE_JOURNAL,
    AFTER_JOURNAL,
    BEFORE_BACKUP,
    AFTER_BACKUP,
    BEFORE_WRITE_INTENT,
    AFTER_WRITE_INTENT,
    BEFORE_WRITE,
    AFTER_WRITE,
    BEFORE_REREAD,
    AFTER_REREAD,
    BEFORE_VERIFY,
    AFTER_VERIFY,
    BEFORE_ROLLBACK,
    AFTER_ROLLBACK_INTENT,
    BEFORE_RESTORE,
    AFTER_RESTORE,
    BEFORE_RESTORE_VERIFY,
    AFTER_RESTORE_VERIFY,
}

fun interface FailureController {
    fun hit(point: FailurePoint)

    companion object {
        val NONE = FailureController { }
    }
}

class DeterministicFailureController(
    private val failAt: FailurePoint?,
    private val failure: () -> Throwable = { InjectedOperationFailure(checkNotNull(failAt)) },
) : FailureController {
    override fun hit(point: FailurePoint) {
        if (point == failAt) throw failure()
    }
}

class InjectedOperationFailure(val point: FailurePoint) :
    RuntimeException("injected-${point.name.lowercase()}")

sealed interface OperationOutcome {
    data class Changed(val operationId: String, val occurrencesChanged: Int) : OperationOutcome
    data class Skipped(val reason: String) : OperationOutcome
    data class FailedSafe(val operationId: String?, val reason: String) : OperationOutcome
    data class RecoveryRequired(val operationId: String, val reason: String) : OperationOutcome
    data class UndoRefused(val reason: String) : OperationOutcome
}

enum class RecoveryClassification { ORIGINAL, EXPECTED, MISSING, UNKNOWN }

fun interface PlaylistDocumentStorageResolver {
    fun open(documentIdentity: String): PlaylistDocumentStorage
}

data class BatchPreview(
    val plan: BatchOperationPlan,
    val snapshotByteSha256: Map<String, String>,
    val requestedCanonicalPaths: List<String> = listOf(
        plan.generatedPath.removePrefix("/storage/emulated/0/"),
    ),
)

data class BatchConfirmation(
    val preview: BatchPreview,
    val requiresReconfirmation: Boolean,
)

sealed interface DirectBatchResult {
    data class ReconfirmationRequired(val preview: BatchPreview) : DirectBatchResult
    data class Completed(
        val outcome: OperationOutcome,
        val appliedPlan: BatchOperationPlan? = null,
    ) : DirectBatchResult
}

data class MultiTargetRecoveryOutcome(
    val operationId: String,
    val state: JournalState,
    val classifications: List<RecoveryClassification>,
)

/**
 * Back up every target before writing so a partial batch can be compensated in reverse order.
 * Unresolved recovery blocks further mutation to avoid compounding an incomplete rollback.
 */
class MultiTargetOperationCoordinator(
    private val storageResolver: PlaylistDocumentStorageResolver,
    private val backups: ExactByteBackupRepository,
    private val journal: MultiTargetOperationJournal,
    private val clock: OperationClock = OperationClock(System::currentTimeMillis),
    private val failures: FailureController = FailureController.NONE,
    private val operationId: () -> String = { UUID.randomUUID().toString() },
) {
    private val mutex = Mutex()

    suspend fun preview(
        action: BatchAction,
        canonicalNormalizedTrackPath: String,
        targets: List<PlaylistDocumentStorage>,
    ): BatchPreview {
        val inputs = targets.map {
            BatchTargetInput(
                it.handle.documentIdentity,
                it.handle.displayName,
                it.readExact(),
            )
        }
        val plan = BatchOperationPlannerV1.plan(action, canonicalNormalizedTrackPath, inputs)
        return BatchPreview(
            plan,
            inputs.associate { it.documentIdentity to ExactByteBackupRepository.sha256(it.originalBytes) },
            listOf(canonicalNormalizedTrackPath),
        )
    }

    suspend fun previewMany(
        action: BatchAction,
        canonicalNormalizedTrackPaths: List<String>,
        targets: List<PlaylistDocumentStorage>,
    ): BatchPreview {
        val inputs = targets.map {
            BatchTargetInput(
                it.handle.documentIdentity,
                it.handle.displayName,
                it.readExact(),
            )
        }
        val plan = ManyTrackBatchOperationPlannerV2.plan(
            action,
            canonicalNormalizedTrackPaths,
            inputs,
        )
        return BatchPreview(
            plan,
            inputs.associate { it.documentIdentity to ExactByteBackupRepository.sha256(it.originalBytes) },
            canonicalNormalizedTrackPaths,
        )
    }

    suspend fun confirm(preview: BatchPreview): BatchConfirmation {
        val refreshedInputs = preview.plan.targets.map { decision ->
            val storage = storageResolver.open(decision.documentIdentity)
            BatchTargetInput(
                decision.documentIdentity,
                decision.displayName,
                storage.readExact(),
            )
        }
        val refreshed = ManyTrackBatchOperationPlannerV2.plan(
            preview.plan.action,
            preview.requestedCanonicalPaths,
            refreshedInputs,
        )
        val refreshedPreview = BatchPreview(
            refreshed,
            refreshedInputs.associate {
                it.documentIdentity to ExactByteBackupRepository.sha256(it.originalBytes)
            },
            preview.requestedCanonicalPaths,
        )
        return BatchConfirmation(
            refreshedPreview,
            materialSignature(preview.plan) != materialSignature(refreshed),
        )
    }

    /**
     * Reads each selected target once under the operation mutex, plans the batch, and executes
     * immediately unless [requiresReconfirmation] flags a material change since the UI snapshot.
     * If reconfirmation is required, the lock is released and confirmation later runs [apply],
     * which still rereads every target fresh under the mutex.
     */
    suspend fun applyManyDirect(
        action: BatchAction,
        canonicalNormalizedTrackPaths: List<String>,
        targets: List<PlaylistDocumentStorage>,
        trackIdentityRedacted: String,
        approvalSource: String,
        requiresReconfirmation: (BatchOperationPlan) -> Boolean = { false },
    ): DirectBatchResult = mutex.withLock {
        if (journal.hasBlockingOperation()) {
            return@withLock DirectBatchResult.Completed(
                OperationOutcome.FailedSafe(null, "recovery-blocks-writes"),
            )
        }
        val openedStorages = linkedMapOf<String, PlaylistDocumentStorage>()
        targets.forEach { openedStorages[it.handle.documentIdentity] = it }
        val inputs = try {
            if (targets.size <= 1) {
                targets.map { storage ->
                    BatchTargetInput(
                        storage.handle.documentIdentity,
                        storage.handle.displayName,
                        storage.readExact(),
                    )
                }
            } else {
                coroutineScope {
                    val semaphore = Semaphore(MAX_CONCURRENT_READS)
                    targets.map { storage ->
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                BatchTargetInput(
                                    storage.handle.documentIdentity,
                                    storage.handle.displayName,
                                    storage.readExact(),
                                )
                            }
                        }
                    }.awaitAll()
                }
            }
        } catch (failure: Throwable) {
            return@withLock DirectBatchResult.Completed(
                OperationOutcome.FailedSafe(null, code(failure)),
            )
        }
        val plan = try {
            ManyTrackBatchOperationPlannerV2.plan(
                action,
                canonicalNormalizedTrackPaths,
                inputs,
            )
        } catch (failure: Throwable) {
            return@withLock DirectBatchResult.Completed(
                OperationOutcome.FailedSafe(null, code(failure)),
            )
        }
        if (requiresReconfirmation(plan)) {
            val preview = BatchPreview(
                plan,
                inputs.associate { it.documentIdentity to ExactByteBackupRepository.sha256(it.originalBytes) },
                canonicalNormalizedTrackPaths,
            )
            return@withLock DirectBatchResult.ReconfirmationRequired(preview)
        }
        if (plan.changes.isEmpty()) {
            return@withLock DirectBatchResult.Completed(OperationOutcome.Skipped("no-eligible-changes"))
        }
        val outcome = execute(plan, trackIdentityRedacted, approvalSource, null, openedStorages)
        DirectBatchResult.Completed(outcome, plan)
    }

    suspend fun apply(
        confirmed: BatchPreview,
        trackIdentityRedacted: String,
        approvalSource: String,
    ): OperationOutcome = mutex.withLock {
        if (journal.hasBlockingOperation()) {
            return@withLock OperationOutcome.FailedSafe(null, "recovery-blocks-writes")
        }
        val changes = confirmed.plan.changes
        if (changes.isEmpty()) return@withLock OperationOutcome.Skipped("no-eligible-changes")

        val openedStorages = linkedMapOf<String, PlaylistDocumentStorage>()
        val current = try {
            changes.associate { change ->
                val storage = storageResolver.open(change.documentIdentity)
                openedStorages[change.documentIdentity] = storage
                change.documentIdentity to storage.readExact()
            }
        } catch (failure: Throwable) {
            return@withLock OperationOutcome.FailedSafe(null, code(failure))
        }
        if (changes.any { change ->
                ExactByteBackupRepository.sha256(checkNotNull(current[change.documentIdentity])) !=
                    confirmed.snapshotByteSha256[change.documentIdentity]
            }
        ) {
            return@withLock OperationOutcome.FailedSafe(null, "confirmation-stale")
        }
        execute(confirmed.plan, trackIdentityRedacted, approvalSource, null, openedStorages)
    }

    suspend fun undo(operationId: String): OperationOutcome = mutex.withLock {
        if (journal.hasBlockingOperation()) {
            return@withLock OperationOutcome.UndoRefused("recovery-blocks-writes")
        }
        val original = journal.get(operationId)
            ?: return@withLock OperationOutcome.UndoRefused("operation-not-found")
        if (original.state != JournalState.SUCCEEDED || original.action == "UNDO") {
            return@withLock OperationOutcome.UndoRefused("operation-not-undoable")
        }
        val openedStorages = linkedMapOf<String, PlaylistDocumentStorage>()
        val currentByIdentity = linkedMapOf<String, ByteArray>()
        val desired = mutableListOf<BatchTargetInput>()
        try {
            original.targets.forEach { target ->
                val storage = storageResolver.open(target.documentIdentity)
                val current = storage.readExact()
                if (ExactByteBackupRepository.sha256(current) != target.expectedByteSha256) {
                    return@withLock OperationOutcome.UndoRefused(
                        "concurrent-change-${target.targetOrder}",
                    )
                }
                val backup = backups.readVerified(
                    target.backupName ?: return@withLock OperationOutcome.UndoRefused("backup-missing"),
                    target.backupSha256
                        ?: return@withLock OperationOutcome.UndoRefused("backup-integrity-missing"),
                )
                openedStorages[target.documentIdentity] = storage
                currentByIdentity[target.documentIdentity] = current
                desired += BatchTargetInput(target.documentIdentity, target.displayName, backup)
            }
        } catch (failure: Throwable) {
            return@withLock OperationOutcome.UndoRefused(code(failure))
        }
        val undoPlan = BatchOperationPlan(
            BatchAction.REMOVE_ALL,
            original.targets.first().generatedPath,
            original.targets.mapIndexed { index, target ->
                val current = checkNotNull(currentByIdentity[target.documentIdentity])
                BatchTargetDecision.Change(
                    target.documentIdentity,
                    target.displayName,
                    current,
                    desired[index].originalBytes,
                    target.generatedPath,
                    List(target.expectedOccurrenceCount) { it },
                    target.originalOccurrenceCount,
                )
            },
        )
        execute(undoPlan, original.trackIdentityRedacted, original.approvalSource, operationId, openedStorages)
    }

    suspend fun recover(): List<MultiTargetRecoveryOutcome> = mutex.withLock {
        val outcomes = journal.nonTerminal().map { recoverOne(it) }
        pruneBackupsSafely()
        outcomes
    }

    /**
     * Explicit user-confirmed recovery action when automatic recovery stopped at RECOVERY_REQUIRED
     * (e.g., after a torn write left UNKNOWN bytes). Restores every possibly-written target from
     * its verified exact-byte backup and verifies byte-for-byte restoration.
     */
    suspend fun forceRestoreBackup(operationId: String): OperationOutcome = mutex.withLock {
        val operation = journal.get(operationId)
            ?: return@withLock OperationOutcome.FailedSafe(null, "operation-not-found")
        if (operation.state != JournalState.RECOVERY_REQUIRED) {
            return@withLock OperationOutcome.FailedSafe(operationId, "operation-not-awaiting-recovery")
        }
        val toRestore = operation.targets.filter { it.state in POSSIBLY_WRITTEN_STATES }
            .ifEmpty { operation.targets }
        if (toRestore.any { it.backupName == null || it.backupSha256 == null }) {
            return@withLock OperationOutcome.RecoveryRequired(operationId, "backup-missing")
        }
        try {
            toRestore.asReversed().forEach { target ->
                val original = backups.readVerified(
                    checkNotNull(target.backupName),
                    checkNotNull(target.backupSha256),
                )
                val storage = storageResolver.open(target.documentIdentity)
                storage.overwriteExact(original)
                check(storage.readExact().contentEquals(original)) { "restoration-byte-mismatch" }
                journal.updateTarget(operationId, target.targetOrder, JournalState.ROLLED_BACK)
            }
            journal.updateOperation(operationId, JournalState.ROLLED_BACK, clock.nowEpochMillis())
            pruneBackupsSafely()
            OperationOutcome.Changed(operationId, toRestore.size)
        } catch (failure: Throwable) {
            journal.updateOperation(
                operationId,
                JournalState.RECOVERY_REQUIRED,
                clock.nowEpochMillis(),
                "restore-${code(failure)}",
            )
            OperationOutcome.RecoveryRequired(operationId, code(failure))
        }
    }

    suspend fun hasBlockingOperation(): Boolean = journal.hasBlockingOperation()

    suspend fun blockingOperations(): List<MultiTargetJournalOperation> = journal.nonTerminal()

    suspend fun history(): List<MultiTargetJournalOperation> = journal.history()

    private suspend fun execute(
        plan: BatchOperationPlan,
        trackIdentityRedacted: String,
        approvalSource: String,
        undoOf: String?,
        openedStorages: Map<String, PlaylistDocumentStorage> = emptyMap(),
    ): OperationOutcome {
        val id = operationId()
        val now = clock.nowEpochMillis()
        val changes = plan.changes
        val operation = MultiTargetJournalOperation(
            id,
            if (undoOf == null) plan.action.name else "UNDO",
            JournalState.PENDING,
            now,
            now,
            trackIdentityRedacted,
            approvalSource,
            changes.mapIndexed { order, change ->
                MultiTargetJournalTarget(
                    targetOrder = order,
                    documentIdentity = change.documentIdentity,
                    displayName = change.displayName,
                    state = JournalState.PENDING,
                    originalByteSha256 = ExactByteBackupRepository.sha256(change.originalBytes),
                    originalSemanticSha256 = semanticSha(change.originalBytes, change.displayName)
                        ?: return OperationOutcome.FailedSafe(null, "original-semantic-invalid"),
                    expectedByteSha256 = ExactByteBackupRepository.sha256(change.expectedBytes),
                    expectedSemanticSha256 = semanticSha(change.expectedBytes, change.displayName)
                        ?: return OperationOutcome.FailedSafe(null, "expected-semantic-invalid"),
                    generatedPath = change.generatedPath,
                    originalOccurrenceIndexes = change.originalOccurrenceIndexes,
                    originalOccurrenceCount = change.originalOccurrenceIndexes.size,
                    expectedOccurrenceCount = change.expectedOccurrenceCount,
                )
            },
            undoOfOperationId = undoOf,
        )
        try {
            failures.hit(FailurePoint.BEFORE_JOURNAL)
            journal.create(operation)
            failures.hit(FailurePoint.AFTER_JOURNAL)
            val publishedBackups = ArrayList<Triple<Int, String, String>>(operation.targets.size)
            operation.targets.forEach { target ->
                failures.hit(FailurePoint.BEFORE_BACKUP)
                val backup = backups.publish(
                    id,
                    target.targetOrder,
                    changes[target.targetOrder].originalBytes,
                    precomputedSha256 = target.originalByteSha256,
                )
                publishedBackups += Triple(target.targetOrder, backup.name, backup.sha256)
                failures.hit(FailurePoint.AFTER_BACKUP)
            }
            journal.markBackedUp(id, publishedBackups, clock.nowEpochMillis())
            changes.forEachIndexed { order, change ->
                failures.hit(FailurePoint.BEFORE_WRITE_INTENT)
                journal.markWriteIntent(
                    id,
                    order,
                    clock.nowEpochMillis(),
                    updateOperationRow = order == 0,
                )
                failures.hit(FailurePoint.AFTER_WRITE_INTENT)
                val storage = openedStorages[change.documentIdentity]
                    ?: storageResolver.open(change.documentIdentity)
                failures.hit(FailurePoint.BEFORE_WRITE)
                storage.overwriteExact(change.expectedBytes)
                failures.hit(FailurePoint.AFTER_WRITE)
                failures.hit(FailurePoint.BEFORE_REREAD)
                val reread = storage.readExactAfterWrite()
                failures.hit(FailurePoint.AFTER_REREAD)
                failures.hit(FailurePoint.BEFORE_VERIFY)
                verifyExpected(reread, change.expectedBytes)
                failures.hit(FailurePoint.AFTER_VERIFY)
            }
            journal.completeSucceeded(id, changes.size, undoOf, clock.nowEpochMillis())
            if (undoOf != null || backups.hasExcessBackups(MAX_RETAINED_BACKUP_OPERATIONS)) {
                pruneBackupsSafely()
            }
            return OperationOutcome.Changed(
                id,
                changes.sumOf {
                    kotlin.math.abs(it.expectedOccurrenceCount - it.originalOccurrenceIndexes.size)
                },
            )
        } catch (failure: Throwable) {
            return withContext(NonCancellable) {
                compensate(id, failure).also { pruneBackupsSafely() }
            }
        }
    }

    private suspend fun compensate(id: String, failure: Throwable): OperationOutcome {
        val current = journal.get(id)
            ?: return OperationOutcome.FailedSafe(null, code(failure))
        val possiblyWritten = current.targets.filter { it.state in POSSIBLY_WRITTEN_STATES }
        if (possiblyWritten.isEmpty()) {
            current.targets.forEach { target ->
                journal.updateTarget(id, target.targetOrder, JournalState.FAILED_SAFE, errorCode = code(failure))
            }
            journal.updateOperation(id, JournalState.FAILED_SAFE, clock.nowEpochMillis(), code(failure))
            return OperationOutcome.FailedSafe(id, code(failure))
        }
        val missingBackup = possiblyWritten.any { it.backupName == null || it.backupSha256 == null }
        if (missingBackup) {
            journal.updateOperation(id, JournalState.RECOVERY_REQUIRED, clock.nowEpochMillis(), code(failure))
            return OperationOutcome.RecoveryRequired(id, code(failure))
        }
        return try {
            failures.hit(FailurePoint.BEFORE_ROLLBACK)
            journal.updateOperation(id, JournalState.ROLLBACK_INTENT, clock.nowEpochMillis(), code(failure))
            possiblyWritten.asReversed().forEach { target ->
                journal.updateTarget(id, target.targetOrder, JournalState.ROLLBACK_INTENT)
                val original = backups.readVerified(
                    checkNotNull(target.backupName),
                    checkNotNull(target.backupSha256),
                )
                failures.hit(FailurePoint.BEFORE_RESTORE)
                storageResolver.open(target.documentIdentity).overwriteExact(original)
                failures.hit(FailurePoint.AFTER_RESTORE)
                failures.hit(FailurePoint.BEFORE_RESTORE_VERIFY)
                check(storageResolver.open(target.documentIdentity).readExact().contentEquals(original)) {
                    "restoration-byte-mismatch"
                }
                failures.hit(FailurePoint.AFTER_RESTORE_VERIFY)
                journal.updateTarget(id, target.targetOrder, JournalState.ROLLED_BACK)
            }
            journal.updateOperation(id, JournalState.ROLLED_BACK, clock.nowEpochMillis(), code(failure))
            OperationOutcome.FailedSafe(id, code(failure))
        } catch (rollbackFailure: Throwable) {
            journal.updateOperation(
                id,
                JournalState.RECOVERY_REQUIRED,
                clock.nowEpochMillis(),
                "rollback-${code(rollbackFailure)}",
            )
            OperationOutcome.RecoveryRequired(id, code(rollbackFailure))
        }
    }

    private suspend fun recoverOne(
        operation: MultiTargetJournalOperation,
    ): MultiTargetRecoveryOutcome {
        val anyPossiblyWritten = operation.state !in setOf(JournalState.PENDING, JournalState.BACKED_UP) ||
            operation.targets.any { it.state in POSSIBLY_WRITTEN_STATES }
        if (!anyPossiblyWritten) {
            operation.targets.forEach { target ->
                journal.updateTarget(operation.operationId, target.targetOrder, JournalState.FAILED_SAFE)
            }
            journal.updateOperation(operation.operationId, JournalState.FAILED_SAFE, clock.nowEpochMillis())
            return MultiTargetRecoveryOutcome(
                operation.operationId,
                JournalState.FAILED_SAFE,
                operation.targets.map { RecoveryClassification.ORIGINAL },
            )
        }
        val classifications = operation.targets.map { target ->
            val bytes = runCatching {
                storageResolver.open(target.documentIdentity).readExact()
            }.getOrNull()
            when {
                bytes == null -> RecoveryClassification.MISSING
                ExactByteBackupRepository.sha256(bytes) == target.originalByteSha256 ->
                    RecoveryClassification.ORIGINAL
                ExactByteBackupRepository.sha256(bytes) == target.expectedByteSha256 ->
                    RecoveryClassification.EXPECTED
                else -> RecoveryClassification.UNKNOWN
            }
        }
        val allExpected = classifications.all { it == RecoveryClassification.EXPECTED }
        val allOriginal = classifications.all { it == RecoveryClassification.ORIGINAL }
        val hasMissingOrUnknown = classifications.any {
            it == RecoveryClassification.MISSING || it == RecoveryClassification.UNKNOWN
        }
        val state = try {
            when {
                allExpected -> {
                    operation.targets.forEach { target ->
                        val bytes = storageResolver.open(target.documentIdentity).readExact()
                        check(ExactByteBackupRepository.sha256(bytes) == target.expectedByteSha256) {
                            "recovery-expected-byte-mismatch"
                        }
                        check(CanonicalGoneMadProfileV1.validate(bytes).writable) {
                            "profile-verification-failed"
                        }
                        check(semanticSha(bytes, target.displayName) == target.expectedSemanticSha256) {
                            "semantic-verification-failed"
                        }
                        journal.updateTarget(
                            operation.operationId,
                            target.targetOrder,
                            JournalState.SUCCEEDED,
                        )
                    }
                    JournalState.SUCCEEDED
                }
                allOriginal -> {
                    operation.targets.forEach { target ->
                        journal.updateTarget(
                            operation.operationId,
                            target.targetOrder,
                            JournalState.ROLLED_BACK,
                        )
                    }
                    JournalState.ROLLED_BACK
                }
                hasMissingOrUnknown -> JournalState.RECOVERY_REQUIRED
                else -> {
                    // Partial clean batch: every target is either EXPECTED or ORIGINAL; restore only EXPECTED targets.
                    operation.targets.indices.reversed().forEach { index ->
                        val target = operation.targets[index]
                        if (classifications[index] == RecoveryClassification.EXPECTED) {
                            val original = backups.readVerified(
                                checkNotNull(target.backupName),
                                checkNotNull(target.backupSha256),
                            )
                            storageResolver.open(target.documentIdentity).overwriteExact(original)
                            check(
                                storageResolver.open(target.documentIdentity)
                                    .readExact()
                                    .contentEquals(original),
                            )
                        }
                        journal.updateTarget(
                            operation.operationId,
                            target.targetOrder,
                            JournalState.ROLLED_BACK,
                        )
                    }
                    JournalState.ROLLED_BACK
                }
            }
        } catch (_: Throwable) {
            JournalState.RECOVERY_REQUIRED
        }
        if (state == JournalState.SUCCEEDED && operation.undoOfOperationId != null) {
            journal.completeUndo(operation.operationId, operation.undoOfOperationId, clock.nowEpochMillis())
        } else {
            journal.updateOperation(operation.operationId, state, clock.nowEpochMillis())
        }
        return MultiTargetRecoveryOutcome(operation.operationId, state, classifications)
    }

    private suspend fun pruneBackupsSafely() {
        runCatching {
            val all = journal.history()
            val protected = hashSetOf<String>()
            var retainedSucceeded = 0
            for (op in all) {
                val keep = when (op.state) {
                    JournalState.SUCCEEDED -> {
                        if (op.action != "UNDO" && retainedSucceeded < MAX_RETAINED_BACKUP_OPERATIONS) {
                            retainedSucceeded++
                            true
                        } else {
                            false
                        }
                    }
                    JournalState.SKIPPED, JournalState.ROLLED_BACK, JournalState.FAILED_SAFE, JournalState.UNDONE -> false
                    else -> true // Always retain backups for non-terminal and RECOVERY_REQUIRED operations.
                }
                if (keep) {
                    op.targets.mapNotNullTo(protected) { it.backupName }
                }
            }
            backups.pruneExcept(protected)
        }
    }

    private fun materialSignature(plan: BatchOperationPlan): List<String> = plan.targets.map {
        when (it) {
            is BatchTargetDecision.Change ->
                "${it.documentIdentity}:change:${it.originalOccurrenceIndexes}:${it.expectedOccurrenceCount}"
            is BatchTargetDecision.Skip -> "${it.documentIdentity}:skip:${it.reason}"
            is BatchTargetDecision.Ineligible ->
                "${it.documentIdentity}:ineligible:${it.reasons.joinToString(",")}"
        }
    }

    private fun semanticSha(bytes: ByteArray, displayName: String): String? {
        if (bytes.isEmpty()) return SemanticChecksumV1.ofNormalizedPaths(emptyList())
        // Fast path for already-canonical GoneMAD UTF-8 LF files: avoid full M3uRecord/NFC allocations.
        val canonicalPaths = extractCanonicalNormalizedPathsOrNull(bytes)
        if (canonicalPaths != null) return SemanticChecksumV1.ofNormalizedPaths(canonicalPaths)
        return (M3uParserV1.parse(bytes, displayName, preserveExtendedInfo = false) as? ParseResult.Success)?.records
            ?.map { it.normalizedPath }
            ?.let(SemanticChecksumV1::ofNormalizedPaths)
    }

    private fun extractCanonicalNormalizedPathsOrNull(bytes: ByteArray): List<String>? {
        val profile = CanonicalGoneMadProfileV1.validate(bytes)
        if (!profile.writable) return null
        return profile.paths.map { it.substring(PRIMARY_STORAGE_ROOT.length) }
    }

    private fun verifyExpected(
        actual: ByteArray,
        expected: ByteArray,
    ) {
        // Expected bytes were already produced and validated before writing; byte-for-byte
        // equality proves profile and semantic equivalence without re-parsing the playlist.
        check(actual.contentEquals(expected)) { "exact-byte-verification-failed" }
    }

    private fun code(failure: Throwable): String =
        failure.message?.take(80) ?: failure.javaClass.simpleName

    private companion object {
        const val MAX_CONCURRENT_READS = 4
        const val MAX_RETAINED_BACKUP_OPERATIONS = 20
        val POSSIBLY_WRITTEN_STATES = setOf(
            JournalState.WRITE_INTENT,
            JournalState.WRITTEN,
            JournalState.VERIFYING,
            JournalState.SUCCEEDED,
            JournalState.ROLLBACK_INTENT,
        )
    }
}
