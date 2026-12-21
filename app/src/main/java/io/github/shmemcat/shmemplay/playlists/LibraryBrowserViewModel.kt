package io.github.shmemcat.shmemplay.playlists

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.shmemcat.shmemplay.domain.BatchAction
import io.github.shmemcat.shmemplay.domain.BatchOperationPlan
import io.github.shmemcat.shmemplay.domain.BatchTargetDecision
import io.github.shmemcat.shmemplay.domain.CanonicalAbsolutePrimaryPathPlan
import io.github.shmemcat.shmemplay.domain.M3uWriterV1
import io.github.shmemcat.shmemplay.domain.NestedPlaylistRules
import io.github.shmemcat.shmemplay.domain.PRIMARY_STORAGE_ROOT
import io.github.shmemcat.shmemplay.domain.PlaylistRuleNode
import io.github.shmemcat.shmemplay.domain.RecipeEvaluation
import io.github.shmemcat.shmemplay.operations.BatchPreview
import io.github.shmemcat.shmemplay.operations.DirectBatchResult
import io.github.shmemcat.shmemplay.operations.JournalState
import io.github.shmemcat.shmemplay.operations.MultiTargetOperationCoordinator
import io.github.shmemcat.shmemplay.operations.OperationOutcome
import io.github.shmemcat.shmemplay.operations.PlaylistDocumentStorageResolver
import io.github.shmemcat.shmemplay.operations.RoomMultiTargetOperationJournal
import io.github.shmemcat.shmemplay.persistence.AppDatabase
import io.github.shmemcat.shmemplay.settings.LibraryFolderSettings
import io.github.shmemcat.shmemplay.storage.ExactByteBackupRepository
import io.github.shmemcat.shmemplay.storage.PlaylistDocumentHandle
import io.github.shmemcat.shmemplay.storage.TreePlaylistDocumentStorageFactory
import io.github.shmemcat.shmemplay.tracks.AudioPermissionPolicy
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import io.github.shmemcat.shmemplay.tracks.MediaStoreMusicLibraryRepository
import io.github.shmemcat.shmemplay.tracks.MusicLibraryResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class LibraryBrowserViewModel(application: Application) : AndroidViewModel(application) {
    private val library = MediaStoreMusicLibraryRepository(application)
    private val folderSettings = LibraryFolderSettings(application)
    private val treeSettings = PlaylistTreeSettings(application)
    private val treeService = SafPlaylistTreeService(application)
    private val playlistScanner = PlaylistLibraryScanner(application)
    private val documentStorage = TreePlaylistDocumentStorageFactory(application)
    private val localRecipes = LocalPlaylistRecipes(application)
    private val snapshots = LibrarySnapshotStore(application)
    private var playlistsJob: Job? = null
    private var livePlaylistsJob: Job? = null
    private val cacheSyncMutex = Mutex()
    private val latestVerifiedByUri = ConcurrentHashMap<Uri, Pair<List<String>, Long>>()
    private val coordinator = MultiTargetOperationCoordinator(
        storageResolver = PlaylistDocumentStorageResolver(::openDiscoveredStorage),
        backups = ExactByteBackupRepository(application),
        journal = RoomMultiTargetOperationJournal(AppDatabase.get(application)),
    )
    private val mutableState = mutableStateOf(LibraryBrowserState())
    private var pendingPreview: BatchPreview? = null
    private var libraryJob: Job? = null
    private var revalidateJob: Job? = null
    private var recoveryChecked = false
    @Volatile
    private var discoveredDocuments: List<PlaylistDocument> = emptyList()

    val state: State<LibraryBrowserState> = mutableState

    init {
        mutableState.value = mutableState.value.copy(loadingLibrary = true)
        libraryJob = viewModelScope.launch {
            val audioGranted = AudioPermissionPolicy.isGranted(application)
            val grantDeferred = async(Dispatchers.IO) { treeSettings.revalidate() }
            val snapshotDeferred = async(Dispatchers.IO) { snapshots.load() }
            val foldersDeferred = async(Dispatchers.IO) { folderSettings.load() }
            val recipesDeferred = async(Dispatchers.IO) {
                runCatching { localRecipes.load() }.getOrDefault(emptyList())
            }
            val cached = snapshotDeferred.await()
            val grant = grantDeferred.await()
            val savedFolders = foldersDeferred.await()
            val loadedRecipes = recipesDeferred.await()
            mutableState.value = mutableState.value.copy(
                grant = grant,
                localRecipes = loadedRecipes,
            )
            refreshOperationJournalState()
            if (cached == null) {
                runLibraryScan()
            } else if (!audioGranted) {
                mutableState.value = mutableState.value.copy(permissionRequired = true, loadingLibrary = false)
            } else {
                showTracks(cached.tracks, savedFolders)
                refreshPlaylists(forceRead = false, prevalidatedGrant = grant)
            }
        }
    }

    override fun onCleared() {
        localRecipes.clearEvaluationCache()
        super.onCleared()
    }

    private fun currentTracks(state: LibraryBrowserState = mutableState.value): List<LibraryTrack> =
        state.tracks

    private fun updatePlaylistScan(
        scan: PlaylistLibraryScan,
        allDiscovered: List<PlaylistDocument>? = null,
    ) {
        if (allDiscovered != null) {
            discoveredDocuments = allDiscovered
        } else {
            val scanByUri = scan.playlists.associateBy { it.document.uri }
            val merged = discoveredDocuments.map { scanByUri[it.uri]?.document ?: it }
            val existingUris = merged.mapTo(hashSetOf(), PlaylistDocument::uri)
            discoveredDocuments = merged + scan.playlists.map(PlaylistSnapshot::document)
                .filter { it.uri !in existingUris }
        }
        mutableState.value = mutableState.value.withPlaylistScan(scan)
    }

    private fun showTracks(tracks: List<LibraryTrack>, savedFolders: Set<String>?) {
        val roots = tracks.map(LibraryTrack::folderRoot).distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
        val included = (savedFolders ?: roots.toSet()).intersect(roots.toSet())
        mutableState.value = mutableState.value.withLibraryTracks(
            allTracks = tracks,
            availableFolderRoots = roots,
            includedFolderRoots = included,
        )
    }

    /** Preload M3U membership on return; the song index only changes on explicit rescans. */
    fun revalidateAccess() {
        val permissionRequired = !AudioPermissionPolicy.isGranted(getApplication())
        val previous = mutableState.value
        mutableState.value = previous.copy(permissionRequired = permissionRequired)
        if (previous.permissionRequired && !permissionRequired) {
            refreshLibrary()
            return
        }
        revalidateJob?.cancel()
        revalidateJob = viewModelScope.launch {
            val grant = withContext(Dispatchers.IO) { treeSettings.revalidate() }
            val current = mutableState.value
            mutableState.value = current.copy(grant = grant)
            if (!permissionRequired && !current.loadingLibrary && current.mutation !is BrowserMutationState.Working) {
                refreshPlaylists(forceRead = false, prevalidatedGrant = grant)
            }
        }
    }

    fun refreshLibrary() {
        libraryJob?.cancel()
        playlistsJob?.cancel()
        revalidateJob?.cancel()
        mutableState.value = mutableState.value.copy(loadingLibrary = true, loadingPlaylists = false, error = null)
        libraryJob = viewModelScope.launch { runLibraryScan() }
    }

    private suspend fun runLibraryScan() {
        val generation = withContext(Dispatchers.IO) {
            snapshots.invalidate()
            snapshots.generation
        }
        when (val result = library.loadAll()) {
            MusicLibraryResult.PermissionRequired -> mutableState.value = mutableState.value.copy(
                permissionRequired = true,
                loadingLibrary = false,
            )
            is MusicLibraryResult.Failed -> mutableState.value = mutableState.value.copy(
                loadingLibrary = false,
                error = result.reason,
            )
            is MusicLibraryResult.Success -> {
                val savedFolders = withContext(Dispatchers.IO) { folderSettings.load() }
                showTracks(result.tracks, savedFolders)
                refreshPlaylists(forceRead = false)
                persistSnapshot(generation)
            }
        }
    }

    fun onPlaylistTreeChanged() {
        refreshPlaylists(forceRead = false)
    }

    fun acceptTreeGrant(treeUri: Uri, grantFlags: Int) {
        recoveryChecked = false
        viewModelScope.launch {
            val grant = withContext(Dispatchers.IO) {
                playlistScanner.clearCache()
                treeSettings.saveGrantedTree(treeUri, grantFlags)
            }
            mutableState.value = mutableState.value.copy(grant = grant)
            refreshPlaylists(forceRead = false, prevalidatedGrant = grant)
        }
    }

    fun setFolderIncluded(folder: String, included: Boolean) {
        val current = mutableState.value.includedFolderRoots
        val updated = if (included) current + folder else current - folder
        mutableState.value = mutableState.value.withIncludedFolders(updated)
        viewModelScope.launch(Dispatchers.IO) { folderSettings.save(updated) }
        rescanLoadedPlaylists()
    }

    fun refreshPlaylists() = refreshPlaylists(forceRead = true, prevalidatedGrant = null)

    private fun refreshPlaylists(
        forceRead: Boolean,
        prevalidatedGrant: PlaylistTreeGrantState? = null,
    ) {
        playlistsJob?.cancel()
        playlistsJob = viewModelScope.launch {
            val grant = prevalidatedGrant ?: withContext(Dispatchers.IO) { treeSettings.revalidate() }
            mutableState.value = mutableState.value
                .withLivePlaylists(
                    mutableState.value.livePlaylists.map { it.copy(sourceError = "Checking source playlists…") },
                )
                .copy(
                    grant = grant,
                    loadingPlaylists = grant is PlaylistTreeGrantState.Valid,
                    error = null,
                )
            val treeUri = (grant as? PlaylistTreeGrantState.Valid)?.treeUri
            if (treeUri == null) {
                updatePlaylistScan(PlaylistLibraryScan(emptyList(), emptyList()), emptyList())
                mutableState.value = mutableState.value.copy(loadingPlaylists = false)
                refreshLivePlaylists()
                return@launch
            }
            val libraryTracks = currentTracks()
            val result = withContext(Dispatchers.IO) {
                treeService.discoverDirectChildren(treeUri).map { documents ->
                    documents to playlistScanner.scan(treeUri, documents, libraryTracks, forceRead = forceRead)
                }
            }
            publishPlaylistScanResult(result)
        }
    }

    private fun publishPlaylistScanResult(result: Result<Pair<List<PlaylistDocument>, PlaylistLibraryScan>>) {
        result.fold(
            onSuccess = { (allDocuments, scan) ->
                // Preserve ALL discovered documents (including unparseable/corrupted ones) so recovery can open them.
                discoveredDocuments = allDocuments
                mutableState.value = mutableState.value.withPlaylistScan(scan, loadingPlaylists = false)
                refreshLivePlaylists()
                recoverIfNeeded()
            },
            onFailure = { failure ->
                mutableState.value = mutableState.value.copy(
                    loadingPlaylists = false,
                    error = failure.message ?: failure.javaClass.simpleName,
                )
            },
        )
    }

    private suspend fun persistSnapshot(generation: Long) {
        val current = mutableState.value
        if (current.loadingLibrary || current.permissionRequired) return
        val snapshot = LibrarySnapshot(current.allTracks)
        runCatching { withContext(Dispatchers.IO) { snapshots.save(snapshot, generation) } }
            .onFailure {
                if (it is CancellationException) throw it
                mutableState.value = mutableState.value.copy(error = "Could not save the library cache: ${it.message}")
            }
    }

    fun createPlaylist(name: String, tracks: List<LibraryTrack>) {
        if (mutableState.value.busy) {
            setError("Another operation is in progress. Try again in a moment.")
            return
        }
        val paths = canonicalPaths(tracks, allowEmpty = true) ?: return
        createPlaylistFromPaths(name, paths)
    }

    fun applyMembership(
        action: BatchAction,
        playlists: List<PlaylistDocument>,
        tracks: List<LibraryTrack>,
    ) {
        if (mutableState.value.busy) {
            setError("Another operation is in progress. Try again in a moment.")
            return
        }
        val paths = canonicalPaths(tracks) ?: return
        val expectedByIdentity = expectedMembershipByIdentity(action, playlists, paths)
        mutableState.value = mutableState.value.copy(
            mutation = BrowserMutationState.Working("Writing and verifying playlists…"),
            error = null,
        )
        viewModelScope.launch {
            val grant = requireWritableGrant() ?: return@launch
            runCatching {
                withContext(Dispatchers.IO) {
                    val storages = playlists.map { documentStorage.open(grant.treeUri, it) }
                    coordinator.applyManyDirect(
                        action = action,
                        canonicalNormalizedTrackPaths = paths,
                        targets = storages,
                        trackIdentityRedacted = "library-selection",
                        approvalSource = "LIBRARY_BROWSER",
                        requiresReconfirmation = { plan ->
                            hasMaterialMembershipDrift(plan, expectedByIdentity)
                        },
                    )
                }
            }.fold(
                onSuccess = { direct ->
                    when (direct) {
                        is DirectBatchResult.ReconfirmationRequired -> {
                            pendingPreview = direct.preview
                            mutableState.value = mutableState.value.copy(
                                mutation = BrowserMutationState.ReconfirmationRequired(direct.preview),
                            )
                        }
                        is DirectBatchResult.Completed -> {
                            handleBatchOutcome(grant.treeUri, direct.outcome, direct.appliedPlan)
                        }
                    }
                },
                onFailure = { setError(it.message ?: "Could not prepare playlist changes.") },
            )
        }
    }

    fun confirmPendingMutation() {
        val preview = pendingPreview ?: return
        pendingPreview = null
        applyConfirmed(preview)
    }

    fun retryRecovery() {
        if (mutableState.value.busy) return
        recoveryChecked = false
        mutableState.value = mutableState.value.copy(
            mutation = BrowserMutationState.Working("Checking interrupted playlist operations…"),
            error = null,
        )
        viewModelScope.launch {
            val outcomes = withContext(Dispatchers.IO) { coordinator.recover() }
            refreshOperationJournalState()
            val blocked = outcomes.firstOrNull { it.state == JournalState.RECOVERY_REQUIRED }
            if (blocked != null) {
                setError("Recovery is still required for operation ${blocked.operationId.take(8)}. Use Restore saved backup in Settings.")
            } else {
                recoveryChecked = true
                mutableState.value = mutableState.value.copy(
                    mutation = BrowserMutationState.Result("Playlist recovery check complete."),
                )
                refreshPlaylists(forceRead = true)
            }
        }
    }

    fun forceRestoreBlockedOperation(operationId: String) {
        if (mutableState.value.busy) return
        mutableState.value = mutableState.value.copy(
            mutation = BrowserMutationState.Working("Restoring playlist backup…"),
            error = null,
        )
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { coordinator.forceRestoreBackup(operationId) }
            refreshOperationJournalState()
            when (outcome) {
                is OperationOutcome.Changed -> {
                    recoveryChecked = true
                    mutableState.value = mutableState.value.copy(
                        mutation = BrowserMutationState.Result("Restored ${outcome.occurrencesChanged} playlist backup(s) and cleared recovery lock."),
                    )
                    refreshPlaylists(forceRead = true)
                }
                is OperationOutcome.RecoveryRequired -> {
                    recoveryChecked = false
                    setError("Could not verify backup restoration: ${outcome.reason}")
                }
                is OperationOutcome.FailedSafe -> setError("Restore skipped: ${outcome.reason}")
                else -> setError("Could not restore backup.")
            }
        }
    }

    fun undoOperation(operationId: String) {
        if (mutableState.value.busy) return
        mutableState.value = mutableState.value.copy(
            mutation = BrowserMutationState.Working("Undoing playlist edit…"),
            error = null,
        )
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { coordinator.undo(operationId) }
            refreshOperationJournalState()
            val treeUri = (mutableState.value.grant as? PlaylistTreeGrantState.Valid)?.treeUri
            handleBatchOutcome(treeUri, outcome, null)
        }
    }

    private fun renameFilePlaylist(document: PlaylistDocument, name: String) {
        mutateDocument(
            message = "Renaming playlist…",
            block = { grant ->
                val renamed = treeService.renamePlaylist(grant.treeUri, document, name).getOrThrow()
                localRecipes.renameSource(document.uri.toString(), renamed.uri.toString())
                playlistScanner.evict(grant.treeUri, document.uri)
                val rescanned = playlistScanner.scan(
                    grant.treeUri,
                    listOf(renamed),
                    currentTracks(),
                    forceRead = true,
                    pruneMissing = false,
                )
                val updatedSnapshots = mutableState.value.playlistScan.playlists.map {
                    if (it.document.uri == document.uri) {
                        rescanned.playlists.singleOrNull() ?: it.copy(document = renamed)
                    } else {
                        it
                    }
                }
                mirrorRecipesToPlaylistFolder(mutableState.value.playlistScan.copy(playlists = updatedSnapshots))
                renamed to rescanned.playlists.singleOrNull()
            },
            onSuccess = { (renamed, freshSnapshot) ->
                if (freshSnapshot != null) {
                    discoveredDocuments = discoveredDocuments.map { if (it.uri == document.uri) renamed else it }
                    replacePlaylistSnapshot(document.uri, freshSnapshot, resort = true)
                } else {
                    refreshPlaylists(forceRead = true)
                }
            },
        )
    }

    private fun deleteFilePlaylist(document: PlaylistDocument) =
        mutateDocument(
            message = "Deleting playlist…",
            block = { grant ->
                treeService.deletePlaylist(grant.treeUri, document).getOrThrow()
                playlistScanner.evict(grant.treeUri, document.uri)
            },
            onSuccess = {
                discoveredDocuments = discoveredDocuments.filterNot { it.uri == document.uri }
                removePlaylistSnapshot(document.uri)
            },
        )

    fun renamePlaylist(document: PlaylistDocument, name: String) {
        if (document.uri.scheme != "shmemplay-live") {
            renameFilePlaylist(document, name)
            return
        }
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val recipe = localRecipes.load().first { it.id == document.uri.schemeSpecificPart }
                    require(name.isNotBlank()) { "Enter a playlist name." }
                    localRecipes.save(recipe.copy(name = name.trim()))
                    mirrorRecipesToPlaylistFolder(mutableState.value.playlistScan)
                }
            }.onSuccess { refreshLivePlaylists() }
                .onFailure { setError(it.message ?: "Could not rename live playlist.") }
        }
    }

    fun deletePlaylist(document: PlaylistDocument) {
        if (document.uri.scheme != "shmemplay-live") {
            deleteFilePlaylist(document)
            return
        }
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    localRecipes.remove(document.uri.schemeSpecificPart)
                    mirrorRecipesToPlaylistFolder(mutableState.value.playlistScan)
                }
            }
                .onSuccess { refreshLivePlaylists() }
                .onFailure { setError(it.message ?: "Could not remove live playlist.") }
        }
    }

    private fun refreshLivePlaylists() {
        livePlaylistsJob?.cancel()
        livePlaylistsJob = viewModelScope.launch {
            val scan = mutableState.value.playlistScan
            val tracks = currentTracks()
            runCatching {
                val definitions = withContext(Dispatchers.IO) {
                    syncRecipesWithPlaylistFolder(scan)
                }
                val live = withContext(Dispatchers.Default) {
                    localRecipes.evaluate(definitions, scan, tracks)
                }
                definitions to live
            }.onSuccess { (definitions, live) ->
                if (mutableState.value.playlistScan === scan) {
                    mutableState.value = mutableState.value.withLivePlaylists(live, definitions)
                }
            }.onFailure {
                if (it is CancellationException) throw it
                setError("Could not read local recipes. Saved definitions were kept: " + it.message)
            }
        }
    }

    private fun syncRecipesWithPlaylistFolder(scan: PlaylistLibraryScan): List<LocalPlaylistRecipe> {
        val local = localRecipes.load()
        val grant = mutableState.value.grant as? PlaylistTreeGrantState.Valid ?: return local
        val sidecarBytes = treeService.readSidecarFile(grant.treeUri, LiveRecipeSyncStore.SIDECAR_FILE_NAME)
            .getOrNull()
        if (sidecarBytes == null) {
            if (local.isNotEmpty()) {
                val encoded = LiveRecipeSyncStore.encodePortable(local, scan.playlists)
                treeService.writeSidecarFile(grant.treeUri, LiveRecipeSyncStore.SIDECAR_FILE_NAME, encoded)
            }
            return local
        }
        val remoteDoc = runCatching {
            LiveRecipeSyncStore.decodePortableDocument(sidecarBytes, scan.playlists)
        }.getOrNull() ?: return local
        val merged = LiveRecipeSyncStore.merge(local, remoteDoc.recipes, authoritative = remoteDoc.authoritative)
        if (merged.localChanged) {
            localRecipes.replaceAll(merged.merged)
        }
        if (merged.shouldWriteSidecar) {
            val origins = remoteDoc.recipes.associate { it.recipe.id to it.origin }
            val encoded = LiveRecipeSyncStore.encodePortable(merged.merged, scan.playlists, originsById = origins)
            treeService.writeSidecarFile(grant.treeUri, LiveRecipeSyncStore.SIDECAR_FILE_NAME, encoded)
        }
        return merged.merged
    }

    private fun mirrorRecipesToPlaylistFolder(scan: PlaylistLibraryScan) {
        val grant = mutableState.value.grant as? PlaylistTreeGrantState.Valid ?: return
        val recipes = localRecipes.load()
        val encoded = LiveRecipeSyncStore.encodePortable(recipes, scan.playlists)
        treeService.writeSidecarFile(grant.treeUri, LiveRecipeSyncStore.SIDECAR_FILE_NAME, encoded)
    }

    fun createNestedPlaylist(
        name: String,
        rule: PlaylistRuleNode,
        live: Boolean,
        existingId: String? = null,
        excludeDuplicates: Boolean = true,
    ) {
        if (mutableState.value.busy) {
            setError("Another operation is in progress. Wait a moment and try again.")
            return
        }
        val sources = NestedPlaylistRules.sources(rule)
        val tracks = currentTracks()
        mutableState.value = mutableState.value.copy(mutation = BrowserMutationState.Working("Checking playlist rules…"), error = null)
        viewModelScope.launch {
            val checked = runCatching {
                withContext(Dispatchers.IO) {
                    val grant = if (sources.isNotEmpty() || !live) treeSettings.revalidate() as? PlaylistTreeGrantState.Valid else null
                    check((sources.isEmpty() && live) || grant != null) { "Choose the playlist folder first." }
                    require(name.isNotBlank()) { "Enter a playlist name." }
                    val checkedScan = if (sources.isEmpty()) {
                        PlaylistLibraryScan(emptyList(), emptyList())
                    } else {
                        val treeUri = requireNotNull(grant).treeUri
                        val firstDocs = treeService.discoverDirectChildren(treeUri).getOrThrow()
                            .filter { it.uri.toString() in sources }
                        val first = playlistScanner.scan(treeUri, firstDocs, tracks, forceRead = true, pruneMissing = false)
                        delay(350)
                        val secondDocs = treeService.discoverDirectChildren(treeUri).getOrThrow()
                            .filter { it.uri.toString() in sources }
                        val second = playlistScanner.scan(treeUri, secondDocs, tracks, forceRead = true, pruneMissing = false)
                        fun signature(scan: PlaylistLibraryScan) = scan.playlists
                            .filter { it.document.uri.toString() in sources }
                            .associate { it.document.uri.toString() to it.entries.map { e -> e.normalizedPath } }
                        check(signature(first) == signature(second)) {
                            "Source files are changing. Wait for copying to finish and try again."
                        }
                        second
                    }
                    val result = RuleLibraryIndex(tracks).evaluate(rule, checkedScan.playlists, excludeDuplicates)
                    check(result is RecipeEvaluation.Success) {
                        "A source is missing or unreadable. Refresh or repair the rules first."
                    }
                    val selected = tracks.filter { it.stableId in result.trackIdentities }
                    if (live) {
                        localRecipes.save(
                            LocalPlaylistRecipe(
                                existingId ?: java.util.UUID.randomUUID().toString(),
                                name.trim(),
                                rule,
                                excludeDuplicates = excludeDuplicates,
                            ),
                        )
                        mirrorRecipesToPlaylistFolder(mutableState.value.playlistScan)
                    }
                    selected
                }
            }
            checked.onSuccess { selected ->
                if (live) {
                    mutableState.value = mutableState.value.copy(mutation = BrowserMutationState.Result("Live playlist saved locally."))
                    refreshLivePlaylists()
                } else {
                    val paths = canonicalPaths(selected, allowEmpty = true)
                    if (paths != null) createPlaylistFromPaths(name, paths)
                }
            }.onFailure { setError(it.message ?: "Could not create playlist.") }
        }
    }

    fun clearMutationMessage() {
        if (mutableState.value.mutation !is BrowserMutationState.Working) {
            mutableState.value = mutableState.value.copy(
                mutation = BrowserMutationState.Idle,
                error = null,
            )
        }
    }

    private fun createPlaylistFromPaths(
        name: String,
        paths: List<String>,
    ) {
        mutableState.value = mutableState.value.copy(
            mutation = BrowserMutationState.Working("Creating playlist…"),
            error = null,
        )
        viewModelScope.launch {
            val grant = requireWritableGrant() ?: return@launch
            val result = withContext(Dispatchers.IO) {
                if (coordinator.hasBlockingOperation()) {
                    return@withContext Result.failure(
                        IllegalStateException("Resolve pending playlist recovery in Settings before creating playlists."),
                    )
                }
                treeService.createPlaylist(
                    grant.treeUri,
                    name,
                    M3uWriterV1.write(paths.map(CanonicalAbsolutePrimaryPathPlan::generate)),
                ).onSuccess { created ->
                    playlistScanner.recordVerifiedPlaylist(grant.treeUri, created, paths)
                }
            }
            result.fold(
                onSuccess = { created ->
                    val snapshot = playlistScanner.linkSingle(created, paths, currentTracks())
                    insertPlaylistSnapshot(snapshot)
                    mutableState.value = mutableState.value.copy(
                        mutation = BrowserMutationState.Result(
                            "${created.displayName} created with ${paths.size} song${if (paths.size == 1) "" else "s"}.",
                        ),
                    )
                },
                onFailure = { setError(it.message ?: "Could not create playlist.") },
            )
        }
    }

    private fun applyConfirmed(preview: BatchPreview) {
        mutableState.value = mutableState.value.copy(
            mutation = BrowserMutationState.Working("Writing and verifying playlists…"),
        )
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                coordinator.apply(preview, "library-selection", "LIBRARY_BROWSER")
            }
            val treeUri = (mutableState.value.grant as? PlaylistTreeGrantState.Valid)?.treeUri
            handleBatchOutcome(treeUri, outcome, preview.plan)
        }
    }

    private suspend fun handleBatchOutcome(
        treeUri: Uri?,
        outcome: OperationOutcome,
        plan: BatchOperationPlan?,
    ) {
        val result = when (outcome) {
            is OperationOutcome.Changed -> BrowserMutationState.Result(
                formatChangedSummary(outcome.occurrencesChanged, plan),
                outcome.operationId,
            )
            is OperationOutcome.Skipped -> BrowserMutationState.Result(formatSkippedSummary(plan))
            is OperationOutcome.FailedSafe -> BrowserMutationState.Error("Operation failed safely: ${outcome.reason}")
            is OperationOutcome.RecoveryRequired -> {
                recoveryChecked = false
                BrowserMutationState.Error("Recovery required: ${outcome.reason}. Open Settings to restore.")
            }
            is OperationOutcome.UndoRefused -> BrowserMutationState.Error("Operation refused: ${outcome.reason}")
        }
        when {
            outcome is OperationOutcome.Changed && treeUri != null && plan != null -> {
                patchChangedPlaylists(treeUri, plan)
                mutableState.value = mutableState.value.copy(mutation = result)
            }
            outcome is OperationOutcome.Skipped -> {
                mutableState.value = mutableState.value.copy(mutation = result)
            }
            else -> {
                mutableState.value = mutableState.value.copy(mutation = result)
                refreshPlaylists(forceRead = true)
            }
        }
        viewModelScope.launch { refreshOperationJournalState() }
    }

    private fun formatChangedSummary(occurrencesChanged: Int, plan: BatchOperationPlan?): String {
        val base = "Verified $occurrencesChanged playlist entry change(s)."
        if (plan == null) return base
        val skipped = plan.targets.count { it is BatchTargetDecision.Skip }
        val ineligible = plan.targets.filterIsInstance<BatchTargetDecision.Ineligible>()
        val parts = mutableListOf(base)
        if (skipped > 0) parts += "$skipped skipped (no change needed)."
        if (ineligible.isNotEmpty()) {
            val names = ineligible.joinToString(", ") { it.displayName }
            parts += "${ineligible.size} ineligible (non-canonical): $names."
        }
        return parts.joinToString(" ")
    }

    private fun formatSkippedSummary(plan: BatchOperationPlan?): String {
        val ineligible = plan?.targets?.filterIsInstance<BatchTargetDecision.Ineligible>().orEmpty()
        return if (ineligible.isNotEmpty()) {
            val names = ineligible.joinToString(", ") { it.displayName }
            "No eligible changes. ${ineligible.size} playlist(s) ineligible (non-canonical): $names."
        } else {
            "No changes were needed."
        }
    }

    private suspend fun patchChangedPlaylists(treeUri: Uri, plan: BatchOperationPlan) {
        val currentPlaylists = mutableState.value.playlistScan.playlists
        val changesByIdentity = plan.changes.associateBy(BatchTargetDecision.Change::documentIdentity)
        if (changesByIdentity.isEmpty()) return
        val tracks = currentTracks()
        val (updatedByUri, cacheTargets) = withContext(Dispatchers.Default) {
            val snapshots = linkedMapOf<Uri, PlaylistSnapshot>()
            val pendingCache = mutableListOf<Triple<PlaylistDocument, List<String>, Long>>()
            currentPlaylists.forEach { snapshot ->
                val change = changesByIdentity.entries.firstOrNull { (identity, _) ->
                    PlaylistDocumentHandle.matchesIdentity(snapshot.document.uri, identity)
                }?.value ?: return@forEach
                val updatedPaths = extractCanonicalNormalizedPaths(change.expectedBytes)
                val expectedSize = change.expectedBytes.size.toLong()
                val optimisticDoc = snapshot.document.copy(sizeBytes = expectedSize, lastModifiedMs = null)
                snapshots[snapshot.document.uri] = playlistScanner.linkSingle(optimisticDoc, updatedPaths, tracks)
                pendingCache += Triple(snapshot.document, updatedPaths, expectedSize)
            }
            snapshots to pendingCache
        }
        if (updatedByUri.size != changesByIdentity.size || currentTracks() !== tracks) {
            refreshPlaylists(forceRead = true)
            return
        }
        cacheTargets.forEach { (doc, paths, expectedSize) ->
            latestVerifiedByUri[doc.uri] = paths to expectedSize
        }
        val scan = mutableState.value.playlistScan
        val merged = scan.playlists.map { updatedByUri[it.document.uri] ?: it }
        updatePlaylistScan(scan.copy(playlists = merged))
        refreshLivePlaylists()
        // Refresh SAF size/mtime metadata and persist the display cache once in the background
        // so the playlist dialog closes immediately after verified writes complete.
        viewModelScope.launch(Dispatchers.IO) {
            cacheSyncMutex.withLock {
                val updates = mutableListOf<Pair<PlaylistDocument, List<String>>>()
                cacheTargets.forEach { (doc, paths, expectedSize) ->
                    if (latestVerifiedByUri[doc.uri]?.first !== paths) return@forEach
                    val freshDoc = runCatching { treeService.readDocument(doc.uri) }.getOrNull()
                    if (freshDoc != null && freshDoc.sizeBytes == expectedSize) {
                        updates += freshDoc to paths
                    } else {
                        updates += doc.copy(sizeBytes = null, lastModifiedMs = null) to paths
                    }
                }
                if (updates.isNotEmpty()) {
                    playlistScanner.recordVerifiedPlaylists(treeUri, updates)
                }
            }
        }
    }

    private fun extractCanonicalNormalizedPaths(bytes: ByteArray): List<String> {
        if (bytes.isEmpty()) return emptyList()
        return bytes.toString(Charsets.UTF_8)
            .removeSuffix("\n")
            .split('\n')
            .map { it.removePrefix(PRIMARY_STORAGE_ROOT) }
    }

    private fun insertPlaylistSnapshot(snapshot: PlaylistSnapshot) {
        val scan = mutableState.value.playlistScan
        val updated = (scan.playlists.filterNot { it.document.uri == snapshot.document.uri } + snapshot)
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.document.displayName })
        updatePlaylistScan(scan.copy(playlists = updated))
        refreshLivePlaylists()
    }

    private fun replacePlaylistSnapshot(
        oldUri: Uri,
        replacement: PlaylistSnapshot,
        resort: Boolean = false,
    ) {
        val scan = mutableState.value.playlistScan
        val mapped = scan.playlists.map { if (it.document.uri == oldUri) replacement else it }
        val updated = if (resort) {
            mapped.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.document.displayName })
        } else {
            mapped
        }
        updatePlaylistScan(scan.copy(playlists = updated))
        refreshLivePlaylists()
    }

    private fun removePlaylistSnapshot(uri: Uri) {
        val scan = mutableState.value.playlistScan
        val updated = scan.playlists.filterNot { it.document.uri == uri }
        updatePlaylistScan(scan.copy(playlists = updated))
        refreshLivePlaylists()
    }

    private data class ExpectedTargetOutcome(
        val expectsChange: Boolean,
        val originalOccurrences: Int,
        val expectedOccurrences: Int,
    )

    private fun expectedMembershipByIdentity(
        action: BatchAction,
        playlists: List<PlaylistDocument>,
        canonicalPaths: List<String>,
    ): Map<String, ExpectedTargetOutcome> {
        val selectedKeys = canonicalPaths.mapTo(hashSetOf()) { it.lowercase(Locale.ROOT) }
        val snapshotsByUri = mutableState.value.playlistScan.playlists.associateBy { it.document.uri }
        return playlists.mapNotNull { document ->
            val snapshot = snapshotsByUri[document.uri] ?: return@mapNotNull null
            val identity = PlaylistDocumentHandle.documentIdentity(document.uri)
            var occurrences = 0
            val present = hashSetOf<String>()
            snapshot.entries.forEach { entry ->
                val key = entry.normalizedPath.lowercase(Locale.ROOT)
                if (key in selectedKeys) {
                    occurrences++
                    present += key
                }
            }
            val expected = when (action) {
                BatchAction.ADD_ONE -> {
                    val missing = selectedKeys.size - present.size
                    ExpectedTargetOutcome(
                        expectsChange = missing > 0,
                        originalOccurrences = occurrences,
                        expectedOccurrences = occurrences + missing,
                    )
                }
                BatchAction.REMOVE_ALL -> ExpectedTargetOutcome(
                    expectsChange = occurrences > 0,
                    originalOccurrences = occurrences,
                    expectedOccurrences = 0,
                )
            }
            identity to expected
        }.toMap()
    }

    private fun hasMaterialMembershipDrift(
        plan: BatchOperationPlan,
        expectedByIdentity: Map<String, ExpectedTargetOutcome>,
    ): Boolean = plan.targets.any { decision ->
        val expected = expectedByIdentity[decision.documentIdentity] ?: return@any true
        when (decision) {
            is BatchTargetDecision.Ineligible -> true
            is BatchTargetDecision.Skip -> expected.expectsChange
            is BatchTargetDecision.Change -> !expected.expectsChange ||
                decision.originalOccurrenceIndexes.size != expected.originalOccurrences ||
                decision.expectedOccurrenceCount != expected.expectedOccurrences
        }
    }

    private fun canonicalPaths(tracks: List<LibraryTrack>, allowEmpty: Boolean = false): List<String>? {
        val uniqueTracks = tracks.distinctBy(LibraryTrack::stableId)
        val paths = uniqueTracks.mapNotNull(LibraryTrack::canonicalPlaylistPath)
        if (paths.size != uniqueTracks.size) {
            setError("One or more selected songs do not have a safe primary-storage playlist path.")
            return null
        }
        if (paths.isEmpty() && !allowEmpty) {
            setError("Select at least one song.")
            return null
        }
        return paths
    }

    private suspend fun requireWritableGrant(): PlaylistTreeGrantState.Valid? {
        val grant = withContext(Dispatchers.IO) { treeSettings.revalidate() } as? PlaylistTreeGrantState.Valid
        if (grant == null || !grant.canWrite) {
            setError("Choose a writable playlist folder in Settings first.")
            return null
        }
        return grant
    }

    private fun <T> mutateDocument(
        message: String,
        block: suspend (PlaylistTreeGrantState.Valid) -> T,
        onSuccess: (T) -> Unit = {},
    ) {
        if (mutableState.value.busy) {
            setError("Another operation is in progress. Try again in a moment.")
            return
        }
        mutableState.value = mutableState.value.copy(mutation = BrowserMutationState.Working(message))
        viewModelScope.launch {
            val grant = requireWritableGrant() ?: return@launch
            runCatching {
                withContext(Dispatchers.IO) {
                    check(!coordinator.hasBlockingOperation()) {
                        "Resolve pending playlist recovery in Settings before renaming or deleting playlists."
                    }
                    block(grant)
                }
            }.fold(
                onSuccess = { result ->
                    onSuccess(result)
                    mutableState.value = mutableState.value.copy(
                        mutation = BrowserMutationState.Result(message.removeSuffix("…") + " complete."),
                    )
                },
                onFailure = { setError(it.message ?: "Playlist operation failed.") },
            )
        }
    }

    private fun rescanLoadedPlaylists() {
        val before = mutableState.value
        val tracks = currentTracks(before)
        viewModelScope.launch {
            val scan = withContext(Dispatchers.Default) { LibrarySnapshotStore.resolve(before.playlistScan, tracks) }
            if (mutableState.value.playlistScan === before.playlistScan && mutableState.value.includedFolderRoots == before.includedFolderRoots) {
                updatePlaylistScan(scan)
                refreshLivePlaylists()
            }
        }
    }

    private fun recoverIfNeeded() {
        if (recoveryChecked) return
        recoveryChecked = true
        viewModelScope.launch {
            val outcomes = withContext(Dispatchers.IO) { coordinator.recover() }
            refreshOperationJournalState()
            val blocked = outcomes.firstOrNull { it.state == JournalState.RECOVERY_REQUIRED }
            if (blocked != null) {
                recoveryChecked = false
                setError("Recovery is required for operation ${blocked.operationId.take(8)} before new writes. Open Settings to restore.")
            }
        }
    }

    private suspend fun refreshOperationJournalState() {
        val (blocking, recent) = withContext(Dispatchers.IO) {
            runCatching {
                val blockingOps = coordinator.blockingOperations()
                val recentOps = coordinator.history()
                    .filter { it.state == JournalState.SUCCEEDED && it.action != "UNDO" }
                    .take(10)
                blockingOps to recentOps
            }.getOrDefault(emptyList<io.github.shmemcat.shmemplay.operations.MultiTargetJournalOperation>() to emptyList())
        }
        mutableState.value = mutableState.value.copy(
            blockingOperations = blocking,
            recentOperations = recent,
        )
    }

    private fun openDiscoveredStorage(documentIdentity: String) =
        (treeSettings.revalidate() as? PlaylistTreeGrantState.Valid)?.let { grant ->
            val cached = discoveredDocuments.firstOrNull {
                PlaylistDocumentHandle.matchesIdentity(it.uri, documentIdentity)
            }
            val matched = cached ?: treeService.discoverDirectChildren(grant.treeUri).getOrNull()?.let { fresh ->
                discoveredDocuments = fresh
                fresh.firstOrNull { PlaylistDocumentHandle.matchesIdentity(it.uri, documentIdentity) }
            }
            matched?.let { documentStorage.open(grant.treeUri, it) }
        } ?: error("playlist-document-not-discovered")

    private fun setError(message: String) {
        mutableState.value = mutableState.value.copy(
            mutation = BrowserMutationState.Error(message),
            error = message,
            loadingLibrary = false,
            loadingPlaylists = false,
        )
    }
}
