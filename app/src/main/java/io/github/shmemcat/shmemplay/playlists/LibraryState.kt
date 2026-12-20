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
    val tracks: List<LibraryTrack> = allTracks.filter { it.folderRoot in includedFolderRoots },
    val browserPlaylists: List<PlaylistSnapshot> = playlistScan.playlists + livePlaylists,
) {
    val busy: Boolean get() = loadingLibrary || loadingPlaylists || mutation is BrowserMutationState.Working

    fun withLibraryTracks(
        allTracks: List<LibraryTrack>,
        availableFolderRoots: List<String>,
        includedFolderRoots: Set<String>,
    ): LibraryBrowserState {
        val filtered = allTracks.filter { it.folderRoot in includedFolderRoots }
        return copy(
            permissionRequired = false,
            loadingLibrary = false,
            allTracks = allTracks,
            availableFolderRoots = availableFolderRoots,
            includedFolderRoots = includedFolderRoots,
            tracks = if (filtered == tracks) tracks else filtered,
            error = null,
        )
    }

    fun withIncludedFolders(includedFolderRoots: Set<String>): LibraryBrowserState {
        val filtered = allTracks.filter { it.folderRoot in includedFolderRoots }
        return copy(
            includedFolderRoots = includedFolderRoots,
            tracks = if (filtered == tracks) tracks else filtered,
        )
    }

    fun withPlaylistScan(
        playlistScan: PlaylistLibraryScan,
        loadingPlaylists: Boolean = this.loadingPlaylists,
    ): LibraryBrowserState {
        val combined = playlistScan.playlists + livePlaylists
        return copy(
            playlistScan = playlistScan,
            loadingPlaylists = loadingPlaylists,
            browserPlaylists = if (combined == browserPlaylists) browserPlaylists else combined,
        )
    }

    fun withLivePlaylists(
        livePlaylists: List<PlaylistSnapshot>,
        localRecipes: List<LocalPlaylistRecipe> = this.localRecipes,
    ): LibraryBrowserState {
        val combined = playlistScan.playlists + livePlaylists
        return copy(
            localRecipes = localRecipes,
            livePlaylists = livePlaylists,
            browserPlaylists = if (combined == browserPlaylists) browserPlaylists else combined,
        )
    }
}

