package io.github.shmemcat.shmemplay.playlists

import android.app.Application
import android.content.Context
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
import io.github.shmemcat.shmemplay.domain.PlaylistRecipe
import io.github.shmemcat.shmemplay.domain.PlaylistRecipeEvaluatorV1
import io.github.shmemcat.shmemplay.domain.PlaylistRule
import io.github.shmemcat.shmemplay.domain.PlaylistRuleNode
import io.github.shmemcat.shmemplay.domain.RecipeEvaluation
import io.github.shmemcat.shmemplay.domain.RecipeMatch
import io.github.shmemcat.shmemplay.operations.BatchPreview
import io.github.shmemcat.shmemplay.operations.DirectBatchResult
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
import kotlinx.coroutines.withContext
import java.util.Locale

class LibraryBrowserViewModel(application: Application) : AndroidViewModel(application) {
    private val library = MediaStoreMusicLibraryRepository(application)
    private val folderSettings = LibraryFolderSettings(application)
    private val treeSettings = PlaylistTreeSettings(application)
    private val treeService = SafPlaylistTreeService(application)
    private val playlistScanner = PlaylistLibraryScanner(application)
    private val documentStorage = TreePlaylistDocumentStorageFactory(application)
    private val recipes = PlaylistRecipeStore(application)
    private val localRecipes = LocalPlaylistRecipes(application)
    private val snapshots = LibrarySnapshotStore(application)
    private var playlistsJob: Job? = null
    private val coordinator = MultiTargetOperationCoordinator(
        storageResolver = PlaylistDocumentStorageResolver(::openDiscoveredStorage),
        backups = ExactByteBackupRepository(application),
        journal = RoomMultiTargetOperationJournal(AppDatabase.get(application)),
    )
    private val mutableState = mutableStateOf(
        LibraryBrowserState(
            recipes = recipes.load(),
            localRecipes = runCatching { localRecipes.load() }.getOrDefault(emptyList()),
        ),
    )
    private var pendingPreview: BatchPreview? = null
    private var libraryJob: Job? = null
    private var revalidateJob: Job? = null
    private var recoveryChecked = false
    private var cachedAllTracks: List<LibraryTrack> = emptyList()
    private var cachedIncludedFolders: Set<String> = emptySet()
    private var cachedFilteredTracks: List<LibraryTrack> = emptyList()
    @Volatile
    private var discoveredDocuments: List<PlaylistDocument> = emptyList()

    val state: State<LibraryBrowserState> = mutableState

    init {
        mutableState.value = mutableState.value.copy(loadingLibrary = true)
        libraryJob = viewModelScope.launch {
            val audioGranted = AudioPermissionPolicy.isGranted(application)
            val grantDeferred = async(Dispatchers.IO) { treeSettings.revalidate() }
            val snapshotDeferred = async(Dispatchers.IO) { snapshots.load() }
            val rawPlaylistsDeferred = async(Dispatchers.IO) {
                if (!audioGranted) return@async null
                val treeUri = (grantDeferred.await() as? PlaylistTreeGrantState.Valid)?.treeUri
                    ?: return@async null
                treeService.discoverDirectChildren(treeUri).map { documents ->
                    playlistScanner.readRaw(treeUri, documents, forceRead = false)
                }
            }
            val cached = snapshotDeferred.await()
            val grant = grantDeferred.await()
            mutableState.value = mutableState.value.copy(grant = grant)
            if (cached == null) {
                rawPlaylistsDeferred.cancel()
                refreshLibrary()
            } else if (!audioGranted) {
                rawPlaylistsDeferred.cancel()
                mutableState.value = mutableState.value.copy(permissionRequired = true, loadingLibrary = false)
            } else {
                showTracks(cached.tracks)
                if (grant !is PlaylistTreeGrantState.Valid) {
                    updatePlaylistScan(PlaylistLibraryScan(emptyList(), emptyList()))
                    mutableState.value = mutableState.value.copy(loadingPlaylists = false)
                    refreshLivePlaylists()
                } else {
                    mutableState.value = mutableState.value.copy(loadingPlaylists = true)
                    playlistsJob = viewModelScope.launch {
                        val tracks = currentTracks()
                        val rawResult = rawPlaylistsDeferred.await()
                        val result = rawResult?.map { raw ->
                            withContext(Dispatchers.Default) { playlistScanner.link(raw, tracks) }
                        } ?: Result.success(PlaylistLibraryScan(emptyList(), emptyList()))
                        publishPlaylistScanResult(result)
                    }
                }
            }
        }
    }

    private fun currentTracks(state: LibraryBrowserState = mutableState.value): List<LibraryTrack> {
        if (state.allTracks === cachedAllTracks && state.includedFolderRoots == cachedIncludedFolders) {
            return cachedFilteredTracks
        }
        val filtered = state.allTracks.filter { it.folderRoot in state.includedFolderRoots }
        cachedAllTracks = state.allTracks
        cachedIncludedFolders = state.includedFolderRoots
        cachedFilteredTracks = filtered
        return filtered
    }

    private fun updatePlaylistScan(scan: PlaylistLibraryScan) {
        discoveredDocuments = scan.playlists.map(PlaylistSnapshot::document)
        mutableState.value = mutableState.value.copy(playlistScan = scan)
    }

    private fun showTracks(tracks: List<LibraryTrack>) {
        val roots = tracks.map(LibraryTrack::folderRoot).distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
        val included = (folderSettings.load() ?: roots.toSet()).intersect(roots.toSet())
        mutableState.value = mutableState.value.copy(
            permissionRequired = false, loadingLibrary = false, allTracks = tracks,
            availableFolderRoots = roots, includedFolderRoots = included, error = null,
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
        snapshots.invalidate()
        val generation = snapshots.generation
        mutableState.value = mutableState.value.copy(loadingLibrary = true, loadingPlaylists = false, error = null)
        libraryJob = viewModelScope.launch {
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
                    showTracks(result.tracks)
                    refreshPlaylists(forceRead = false)
                    persistSnapshot(generation)
                }
            }
        }
    }

    fun onPlaylistTreeChanged() {
        refreshPlaylists(forceRead = false)
    }

    fun acceptTreeGrant(treeUri: Uri, grantFlags: Int) {
        recoveryChecked = false
        playlistScanner.clearCache()
        viewModelScope.launch {
            val grant = withContext(Dispatchers.IO) { treeSettings.saveGrantedTree(treeUri, grantFlags) }
            mutableState.value = mutableState.value.copy(grant = grant)
            refreshPlaylists(forceRead = false, prevalidatedGrant = grant)
        }
    }

    fun setFolderIncluded(folder: String, included: Boolean) {
        val current = mutableState.value.includedFolderRoots
        val updated = if (included) current + folder else current - folder
        folderSettings.save(updated)
        mutableState.value = mutableState.value.copy(includedFolderRoots = updated)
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
            mutableState.value = mutableState.value.copy(
                grant = grant,
                loadingPlaylists = grant is PlaylistTreeGrantState.Valid,
                livePlaylists = mutableState.value.livePlaylists.map { it.copy(sourceError = "Checking source playlists…") },
                error = null,
            )
            val treeUri = (grant as? PlaylistTreeGrantState.Valid)?.treeUri
            if (treeUri == null) {
                updatePlaylistScan(PlaylistLibraryScan(emptyList(), emptyList()))
                mutableState.value = mutableState.value.copy(loadingPlaylists = false)
                refreshLivePlaylists()
                return@launch
            }
            val libraryTracks = currentTracks()
            val result = withContext(Dispatchers.IO) {
                treeService.discoverDirectChildren(treeUri).map { documents ->
                    playlistScanner.scan(treeUri, documents, libraryTracks, forceRead = forceRead)
                }
            }
            publishPlaylistScanResult(result)
        }
    }

    private fun publishPlaylistScanResult(result: Result<PlaylistLibraryScan>) {
        result.fold(
            onSuccess = { scan ->
                discoveredDocuments = scan.playlists.map(PlaylistSnapshot::document)
                mutableState.value = mutableState.value.copy(
                    playlistScan = scan,
                    loadingPlaylists = false,
                )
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

    fun createPlaylist(name: String, tracks: List<LibraryTrack>, recipe: SavedPlaylistRecipe? = null) {
        val paths = canonicalPaths(tracks, allowEmpty = true) ?: return
        createPlaylistFromPaths(name, paths, recipe)
    }

    fun createRulePlaylist(name: String, match: RecipeMatch, rules: List<PlaylistRule>) {
        val recipe = SavedPlaylistRecipe(name, match, rules)
        val matching = evaluate(recipe) ?: return
        val paths = canonicalPaths(matching, allowEmpty = true) ?: return
        createPlaylistFromPaths(name, paths, recipe)
    }

    fun rerunRecipe(recipe: SavedPlaylistRecipe) {
        val existing = mutableState.value.playlistScan.playlists.firstOrNull {
            it.document.displayName.equals(recipe.playlistName, true) ||
                it.document.displayName.substringBeforeLast('.').equals(recipe.playlistName, true)
        } ?: run {
            setError("The recipe's playlist no longer exists.")
            return
        }
        val tracks = evaluate(recipe) ?: return
        val paths = canonicalPaths(tracks, allowEmpty = true) ?: return
        mutableState.value = mutableState.value.copy(
            mutation = BrowserMutationState.Working("Rerunning rules…"),
        )
        viewModelScope.launch {
            val grant = requireWritableGrant() ?: return@launch
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val storage = documentStorage.open(grant.treeUri, existing.document)
                    val before = storage.readExact()
                    val expected = M3uWriterV1.write(paths.map(CanonicalAbsolutePrimaryPathPlan::generate))
                    try {
                        storage.overwriteExact(expected)
                        check(storage.readExact().contentEquals(expected)) { "playlist-rerun-verification-failed" }
                    } catch (failure: Throwable) {
                        runCatching { storage.overwriteExact(before) }
                        throw failure
                    }
                    val updatedDoc = runCatching { treeService.readDocument(existing.document.uri) }
                        .getOrDefault(existing.document.copy(sizeBytes = null, lastModifiedMs = null))
                    playlistScanner.recordVerifiedPlaylist(grant.treeUri, updatedDoc, paths)
                    updatedDoc
                }
            }
            result.fold(
                onSuccess = { updatedDoc ->
                    val patched = playlistScanner.linkSingle(updatedDoc, paths, currentTracks())
                    replacePlaylistSnapshot(existing.document.uri, patched)
                    mutableState.value = mutableState.value.copy(
                        mutation = BrowserMutationState.Result("Rules rerun: ${tracks.size} songs written."),
                    )
                },
                onFailure = {
                    setError(it.message ?: "Could not rerun rules.")
                    refreshPlaylists(forceRead = true)
                },
            )
        }
    }

    fun applyMembership(
        action: BatchAction,
        playlists: List<PlaylistDocument>,
        tracks: List<LibraryTrack>,
    ) {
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

    private fun renameFilePlaylist(document: PlaylistDocument, name: String) {
        val preservedPaths = mutableState.value.playlistScan.playlists
            .firstOrNull { it.document.uri == document.uri }
            ?.entries?.map(PlaylistEntry::normalizedPath)
        mutateDocument(
            message = "Renaming playlist…",
            block = { grant ->
                val renamed = treeService.renamePlaylist(grant.treeUri, document, name).getOrThrow()
                localRecipes.renameSource(document.uri.toString(), renamed.uri.toString())
                playlistScanner.evict(grant.treeUri, document.uri)
                if (preservedPaths != null) {
                    playlistScanner.recordVerifiedPlaylist(grant.treeUri, renamed, preservedPaths)
                }
                renamed
            },
            onSuccess = { renamed ->
                recipes.onRename(document, renamed)
                mutableState.value = mutableState.value.copy(recipes = recipes.load())
                if (preservedPaths != null) {
                    val updated = playlistScanner.linkSingle(renamed, preservedPaths, currentTracks())
                    replacePlaylistSnapshot(document.uri, updated, resort = true)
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
                recipes.onDelete(document)
                mutableState.value = mutableState.value.copy(recipes = recipes.load())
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
            runCatching { withContext(Dispatchers.IO) { localRecipes.remove(document.uri.schemeSpecificPart) } }
                .onSuccess { refreshLivePlaylists() }
                .onFailure { setError(it.message ?: "Could not remove live playlist.") }
        }
    }

    private fun refreshLivePlaylists() {
        viewModelScope.launch {
            val scan = mutableState.value.playlistScan
            val tracks = currentTracks()
            runCatching {
                withContext(Dispatchers.Default) {
                    val definitions = localRecipes.load()
                    definitions to LocalPlaylistRecipes.evaluate(definitions, scan, tracks)
                }
            }.onSuccess { (definitions, live) ->
                if (mutableState.value.playlistScan === scan) {
                    mutableState.value = mutableState.value.copy(localRecipes = definitions, livePlaylists = live)
                }
            }.onFailure { setError("Could not read local recipes. Saved definitions were kept: " + it.message) }
        }
    }

    fun createNestedPlaylist(
        name: String,
        rule: PlaylistRuleNode,
        live: Boolean,
        existingId: String? = null,
        excludeDuplicates: Boolean = true,
    ) {
        if (mutableState.value.busy) return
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
                    if (paths != null) createPlaylistFromPaths(name, paths, null)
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
        recipe: SavedPlaylistRecipe?,
    ) {
        mutableState.value = mutableState.value.copy(
            mutation = BrowserMutationState.Working("Creating playlist…"),
            error = null,
        )
        viewModelScope.launch {
            val grant = requireWritableGrant() ?: return@launch
            val result = withContext(Dispatchers.IO) {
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
                    recipe?.let {
                        val saved = it.copy(playlistName = created.displayName)
                        recipes.save(saved)
                        mutableState.value = mutableState.value.copy(recipes = recipes.load())
                    }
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
                "Verified ${outcome.occurrencesChanged} playlist entry change(s).",
                outcome.operationId,
            )
            is OperationOutcome.Skipped -> BrowserMutationState.Result("No changes were needed.")
            is OperationOutcome.FailedSafe -> BrowserMutationState.Error("Operation failed safely: ${outcome.reason}")
            is OperationOutcome.RecoveryRequired -> BrowserMutationState.Error("Recovery required: ${outcome.reason}")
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
    }

    private suspend fun patchChangedPlaylists(treeUri: Uri, plan: BatchOperationPlan) {
        val currentPlaylists = mutableState.value.playlistScan.playlists
        val changesByIdentity = plan.changes.associateBy(BatchTargetDecision.Change::documentIdentity)
        if (changesByIdentity.isEmpty()) return
        val tracks = currentTracks()
        val updatedByUri = withContext(Dispatchers.IO) {
            buildMap<Uri, PlaylistSnapshot> {
                currentPlaylists.forEach { snapshot ->
                    val identity = PlaylistDocumentHandle.documentIdentity(snapshot.document.uri)
                    val change = changesByIdentity[identity] ?: return@forEach
                    val updatedPaths = extractCanonicalNormalizedPaths(change.expectedBytes)
                    val updatedDoc = runCatching { treeService.readDocument(snapshot.document.uri) }
                        .getOrDefault(snapshot.document.copy(sizeBytes = null, lastModifiedMs = null))
                    playlistScanner.recordVerifiedPlaylist(treeUri, updatedDoc, updatedPaths)
                    put(snapshot.document.uri, playlistScanner.linkSingle(updatedDoc, updatedPaths, tracks))
                }
            }
        }
        if (updatedByUri.size != changesByIdentity.size) {
            refreshPlaylists(forceRead = true)
            return
        }
        val scan = mutableState.value.playlistScan
        val merged = scan.playlists.map { updatedByUri[it.document.uri] ?: it }
        updatePlaylistScan(scan.copy(playlists = merged))
        refreshLivePlaylists()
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
        val expected = expectedByIdentity[decision.documentIdentity] ?: return@any false
        when (decision) {
            is BatchTargetDecision.Ineligible -> false
            is BatchTargetDecision.Skip -> expected.expectsChange
            is BatchTargetDecision.Change -> !expected.expectsChange ||
                decision.originalOccurrenceIndexes.size != expected.originalOccurrences ||
                decision.expectedOccurrenceCount != expected.expectedOccurrences
        }
    }

    private fun evaluate(recipe: SavedPlaylistRecipe): List<LibraryTrack>? {
        val state = mutableState.value
        val tracks = currentTracks(state)
        val memberships = state.playlistScan.playlists.associate {
            it.document.uri.toString() to it.resolvedTrackIds
        }
        return when (val result = PlaylistRecipeEvaluatorV1.evaluate(
            tracks.mapTo(linkedSetOf(), LibraryTrack::stableId),
            memberships,
            PlaylistRecipe(recipe.playlistName, recipe.match, recipe.rules),
        )) {
            is RecipeEvaluation.Success -> tracks.filter { it.stableId in result.trackIdentities }
            is RecipeEvaluation.UnknownSources -> {
                setError("A source playlist could not be read. Refresh playlists and try again.")
                null
            }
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
        mutableState.value = mutableState.value.copy(mutation = BrowserMutationState.Working(message))
        viewModelScope.launch {
            val grant = requireWritableGrant() ?: return@launch
            runCatching { withContext(Dispatchers.IO) { block(grant) } }.fold(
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
            val blocked = outcomes.firstOrNull {
                it.state == io.github.shmemcat.shmemplay.operations.JournalState.RECOVERY_REQUIRED
            }
            if (blocked != null) {
                setError("Recovery is required for operation ${blocked.operationId.take(8)} before new writes.")
            }
        }
    }

    private fun openDiscoveredStorage(documentIdentity: String) =
        (treeSettings.revalidate() as? PlaylistTreeGrantState.Valid)?.let { grant ->
            discoveredDocuments
                .firstOrNull { PlaylistDocumentHandle.documentIdentity(it.uri) == documentIdentity }
                ?.let { documentStorage.open(grant.treeUri, it) }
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

private class PlaylistRecipeStore(context: Context) {
    private val preferences = context.getSharedPreferences("playlist-recipes-v1", Context.MODE_PRIVATE)

    fun load(): List<SavedPlaylistRecipe> = preferences.getStringSet(KEY, emptySet()).orEmpty()
        .mapNotNull(::decode)
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, SavedPlaylistRecipe::playlistName))

    fun save(recipe: SavedPlaylistRecipe) {
        val current = load().filterNot { it.playlistName.equals(recipe.playlistName, true) } + recipe
        preferences.edit().putStringSet(KEY, current.mapTo(linkedSetOf(), ::encode)).apply()
    }

    fun onRename(before: PlaylistDocument, after: PlaylistDocument) {
        val updated = load().map { recipe ->
            recipe.copy(
                playlistName = if (recipe.playlistName.equals(before.displayName, true)) {
                    after.displayName
                } else {
                    recipe.playlistName
                },
                rules = recipe.rules.map { rule ->
                    if (rule.playlistIdentity == before.uri.toString()) {
                        rule.copy(playlistIdentity = after.uri.toString())
                    } else {
                        rule
                    }
                },
            )
        }
        preferences.edit().putStringSet(KEY, updated.mapTo(linkedSetOf(), ::encode)).apply()
    }

    fun onDelete(document: PlaylistDocument) {
        val updated = load().filterNot { it.playlistName.equals(document.displayName, true) }
        preferences.edit().putStringSet(KEY, updated.mapTo(linkedSetOf(), ::encode)).apply()
    }

    private fun encode(recipe: SavedPlaylistRecipe): String = listOf(
        Uri.encode(recipe.playlistName),
        recipe.match.name,
        recipe.rules.joinToString(",") {
            "${Uri.encode(it.playlistIdentity)}:${if (it.mustBePresent) 1 else 0}"
        },
    ).joinToString("|")

    private fun decode(value: String): SavedPlaylistRecipe? = runCatching {
        val parts = value.split('|', limit = 3)
        SavedPlaylistRecipe(
            Uri.decode(parts[0]),
            RecipeMatch.valueOf(parts[1]),
            parts[2].split(',').filter(String::isNotBlank).map { encoded ->
                val pair = encoded.split(':', limit = 2)
                PlaylistRule(Uri.decode(pair[0]), pair[1] == "1")
            },
        )
    }.getOrNull()

    private companion object { const val KEY = "recipes" }
}
