package io.github.shmemcat.shmemplay.playlists

import io.github.shmemcat.shmemplay.operations.BatchPreview
import io.github.shmemcat.shmemplay.operations.MultiTargetJournalOperation
import io.github.shmemcat.shmemplay.tracks.LibraryTrack

sealed interface BrowserMutationState {
    data object Idle : BrowserMutationState
    data class Working(val message: String) : BrowserMutationState
    data class ReconfirmationRequired(val preview: BatchPreview) : BrowserMutationState
    data class Result(val message: String, val operationId: String? = null) : BrowserMutationState
    data class Error(val message: String) : BrowserMutationState
}

data class LibraryBrowserState(
    val permissionRequired: Boolean = false,
    val loadingLibrary: Boolean = false,
    val loadingPlaylists: Boolean = false,
    val allTracks: List<LibraryTrack> = emptyList(),
    val availableFolderRoots: List<String> = emptyList(),
    val includedFolderRoots: Set<String> = emptySet(),
    val grant: PlaylistTreeGrantState = PlaylistTreeGrantState.NotConfigured,
    val playlistScan: PlaylistLibraryScan = PlaylistLibraryScan(emptyList(), emptyList()),
    val localRecipes: List<LocalPlaylistRecipe> = emptyList(),
    val livePlaylists: List<PlaylistSnapshot> = emptyList(),
    val blockingOperations: List<MultiTargetJournalOperation> = emptyList(),
    val recentOperations: List<MultiTargetJournalOperation> = emptyList(),
    val mutation: BrowserMutationState = BrowserMutationState.Idle,
    val error: String? = null,
) {
    val browserPlaylists: List<PlaylistSnapshot> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        playlistScan.playlists + livePlaylists
    }
    val tracks: List<LibraryTrack> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        allTracks.filter { it.folderRoot in includedFolderRoots }
    }
    val busy: Boolean get() = loadingLibrary || loadingPlaylists || mutation is BrowserMutationState.Working
}

