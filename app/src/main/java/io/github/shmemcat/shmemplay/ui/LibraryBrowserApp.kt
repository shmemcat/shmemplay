package io.github.shmemcat.shmemplay.ui

import io.github.shmemcat.shmemplay.R
import io.github.shmemcat.shmemplay.player.ListeningStatsRepository
import io.github.shmemcat.shmemplay.player.PlayerRepository
import io.github.shmemcat.shmemplay.player.PlayerUiState
import io.github.shmemcat.shmemplay.player.ShuffleMode
import io.github.shmemcat.shmemplay.player.ShuffleStrategies
import io.github.shmemcat.shmemplay.player.toLibraryTrack
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.shmemcat.shmemplay.domain.BatchAction
import io.github.shmemcat.shmemplay.playlists.BrowserMutationState
import io.github.shmemcat.shmemplay.playlists.LibraryBrowserState
import io.github.shmemcat.shmemplay.playlists.PlaylistDocument
import io.github.shmemcat.shmemplay.playlists.PlaylistLibraryScanner
import io.github.shmemcat.shmemplay.playlists.PlaylistSnapshot
import io.github.shmemcat.shmemplay.playlists.PlaylistTreeGrantState
import io.github.shmemcat.shmemplay.tracks.LibrarySearch
import io.github.shmemcat.shmemplay.tracks.LibrarySelection
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import io.github.shmemcat.shmemplay.tracks.FastScrollIndex
import io.github.shmemcat.shmemplay.tracks.FastScrollTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

data class LibraryBrowserActions(
    val requestAudioPermission: () -> Unit = {},
    val selectPlaylistFolder: () -> Unit = {},
    val refreshLibrary: () -> Unit = {},
    val refreshPlaylists: () -> Unit = {},
    val setFolderIncluded: (String, Boolean) -> Unit = { _, _ -> },
    val applyMembership: (BatchAction, List<PlaylistDocument>, List<LibraryTrack>) -> Unit = { _, _, _ -> },
    val confirmMutation: () -> Unit = {},
    val createPlaylist: (String, List<LibraryTrack>) -> Unit = { _, _ -> },
    val createNestedPlaylist: (String, io.github.shmemcat.shmemplay.domain.PlaylistRuleNode, Boolean, String?, Boolean) -> Unit = { _, _, _, _, _ -> },
    val renamePlaylist: (PlaylistDocument, String) -> Unit = { _, _ -> },
    val deletePlaylist: (PlaylistDocument) -> Unit = {},
    val retryRecovery: () -> Unit = {},
    val forceRestoreBlockedOperation: (String) -> Unit = {},
    val undoOperation: (String) -> Unit = {},
    val clearMutationMessage: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryBrowserApp(
    state: LibraryBrowserState,
    actions: LibraryBrowserActions,
    playerRepository: PlayerRepository? = null,
) {
    val playerState = playerRepository?.state?.collectAsState()?.value ?: PlayerUiState()
    val appContext = LocalContext.current.applicationContext
    val playCountTotals by remember(appContext) {
        runCatching { ListeningStatsRepository.get(appContext).observeAllTimePlayTotals() }.getOrNull()
    }?.collectAsState(initial = emptyMap()) ?: remember { mutableStateOf(emptyMap<String, Int>()) }
    var addSelectionToQueue by remember { mutableStateOf(false) }
    var sectionName by rememberSaveable { mutableStateOf(BrowserSection.NOW_PLAYING.name) }
    var detailKind by rememberSaveable { mutableStateOf<String?>(null) }
    var detailKey by rememberSaveable { mutableStateOf<String?>(null) }
    var trackSortName by rememberSaveable(detailKind, detailKey) { mutableStateOf(TrackSort.DEFAULT.name) }
    var query by rememberSaveable { mutableStateOf("") }
    var queueQuery by rememberSaveable { mutableStateOf("") }
    var selectedIds by rememberSaveable { mutableStateOf(listOf<String>()) }
    var editorTrackIds by rememberSaveable { mutableStateOf(listOf<String>()) }
    var membershipSubmitted by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showStats by rememberSaveable { mutableStateOf(false) }
    var showRules by rememberSaveable { mutableStateOf(false) }
    var showNewPlaylist by rememberSaveable { mutableStateOf(false) }
    var editingRecipeId by rememberSaveable { mutableStateOf<String?>(null) }
    var builderDraft by rememberSaveable { mutableStateOf<String?>(null) }
    val editingRecipe = state.localRecipes.firstOrNull { it.id == editingRecipeId }
    var playlistFilter by rememberSaveable { mutableStateOf("All") }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var optionsExpanded by rememberSaveable { mutableStateOf(false) }
    var playlistMenuExpanded by rememberSaveable { mutableStateOf(false) }
    var renameDocumentUri by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteDocumentUri by rememberSaveable { mutableStateOf<String?>(null) }

    if (showRules) {
        PlaylistBuilderScreen(state, actions, editingRecipe, builderDraft,
            onDraftChange = { builderDraft = it }, onDismiss = { showRules = false },
            onSaved = {
                showRules = false; builderDraft = null; editingRecipeId = null
                sectionName = BrowserSection.PLAYLISTS.name; detailKind = null; detailKey = null
            })
        return
    }

    val section = BrowserSection.valueOf(sectionName)
    val playerSection = section == BrowserSection.QUEUES || section == BrowserSection.NOW_PLAYING
    val detail = detailKind?.let { kind -> detailKey?.let { BrowserDetail(DetailKind.valueOf(kind), it) } }
    val trackSort = TrackSort.valueOf(trackSortName)
    val songsScrollState = rememberLazyListState()
    val albumsScrollState = rememberLazyListState()
    val artistsScrollState = rememberLazyListState()
    val genresScrollState = rememberLazyListState()
    val playlistsScrollState = rememberLazyListState()
    val detailScrollState = remember(detail?.kind, detail?.key) { LazyListState() }
    val scrollScope = rememberCoroutineScope()
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    fun rootScrollState(destination: BrowserSection): LazyListState = when (destination) {
        BrowserSection.QUEUES, BrowserSection.NOW_PLAYING -> songsScrollState
        BrowserSection.SONGS -> songsScrollState
        BrowserSection.ALBUMS -> albumsScrollState
        BrowserSection.ARTISTS -> artistsScrollState
        BrowserSection.GENRES -> genresScrollState
        BrowserSection.PLAYLISTS -> playlistsScrollState
    }
    // Selection changes frequently. Keep library-wide filtering, indexing, and sorting out of that hot path.
    // Remember by value so produceState keys (==) and index reference checks (===) can never diverge.
    val tracks = remember(state.tracks) { state.tracks }
    val playlists = remember(state.browserPlaylists) { state.browserPlaylists }
    val tracksById by produceState<Map<String, LibraryTrack>>(emptyMap(), tracks) {
        value = withContext(Dispatchers.Default) { tracks.associateBy(LibraryTrack::stableId) }
    }
    val queueTracksById = remember(playerState.book.queues, selectedIds, editorTrackIds) {
        val needed = (selectedIds + editorTrackIds).toHashSet()
        if (needed.isEmpty()) emptyMap() else playerState.book.queues.asSequence().flatMap { it.entries.asSequence() }
            .filter { it.id in needed }.associate { it.id to it.toLibraryTrack() }
    }
    val editorTracks = remember(editorTrackIds, tracksById, queueTracksById) { editorTrackIds.mapNotNull { tracksById[it] ?: queueTracksById[it] } }
    val selectedTracks = remember(selectedIds, tracksById, queueTracksById) { selectedIds.mapNotNull { tracksById[it] ?: queueTracksById[it] } }
    val selectedSet = remember(selectedIds) { selectedIds.toHashSet() }
    val libraryIndex by produceState<BrowserLibraryIndex?>(null, tracks) {
        val browse = withContext(Dispatchers.Default) {
            val context = coroutineContext
            BrowserLibraryIndex.browse(tracks) { context.ensureActive() }
        }
        value = browse
        value = withContext(Dispatchers.Default) {
            val context = coroutineContext
            browse.withSearch { context.ensureActive() }
        }
    }
    val playlistIndex by produceState<BrowserPlaylistIndex?>(null, playlists) {
        val prior = value
        value = withContext(Dispatchers.Default) {
            val context = coroutineContext
            BrowserPlaylistIndex(playlists, previous = prior) { context.ensureActive() }
        }
    }
    val viewedEntries = if (section == BrowserSection.QUEUES) playerState.book.viewed?.entries.orEmpty() else emptyList()
    val queueEntries = remember(viewedEntries) { viewedEntries }
    // Map equality ignores order, so dragging/sorting does not restart indexing or searching.
    val queueContent = remember(queueEntries) { queueEntries.associateBy { it.id } }
    val queueIndex by produceState<BrowserQueueIndex?>(null, queueContent) {
        value = withContext(Dispatchers.Default) {
            val context = coroutineContext
            BrowserQueueIndex(queueContent.values.toList()) { context.ensureActive() }
        }
    }
    val sourceQuery = when (section) { BrowserSection.QUEUES -> queueQuery; BrowserSection.NOW_PLAYING -> ""; else -> query }
    val request = BrowserSearchRequest(
        libraryIndex?.takeIf { !playerSection && it.tracks === tracks },
        playlistIndex?.takeIf { (section == BrowserSection.PLAYLISTS || detail?.kind == DetailKind.PLAYLIST) && it.snapshots === playlists },
        queueIndex?.takeIf { section == BrowserSection.QUEUES && it.matchesContent(queueContent) }, section, detail, sourceQuery, playlistFilter, trackSort,
    )
    val searchResult by produceState<Pair<BrowserSearchRequest, BrowserProjection>?>(null, request) {
        value = withContext(Dispatchers.Default) {
            val context = coroutineContext
            request to searchBrowser(request) { context.ensureActive() }
        }
    }
    val completedProjection = searchResult?.takeIf { it.first == request }?.second
    // Unfiltered queues must never lose their rows while changed content is indexed.
    // Keeping stable row keys present also preserves the list's scroll anchor.
    val directProjection = remember(section, detail, sourceQuery, tracks, queueEntries) {
        projectionWhileIndexing(section, detail, sourceQuery, tracks, queueEntries)
    }
    val projection = remember(section, sourceQuery, directProjection, completedProjection, queueEntries) {
        when {
            section == BrowserSection.QUEUES && sourceQuery.isBlank() -> directProjection
            section == BrowserSection.QUEUES -> completedProjection?.inQueueOrder(queueEntries) ?: directProjection
            else -> completedProjection ?: directProjection
        }
    }
    val currentTracks = projection.tracks
    val currentUnique = currentTracks
    val currentTrackIds = projection.trackIds
    val currentSelected = remember(currentTrackIds, selectedSet) { currentTrackIds.count(selectedSet::contains) }
    val headerStats = projection.stats
    val openPlaylist = detail?.takeIf { it.kind == DetailKind.PLAYLIST }?.let { current ->
        playlists.firstOrNull { it.document.uri.toString() == current.key }
    }
    val searchQueueName = sourceQuery.trim().takeIf(String::isNotEmpty)?.let { "Search - $it" }
    val showSearchPlayback = showsSearchPlaybackActions(section, detail, sourceQuery)
    val hasPlayableSearchResults = remember(section, projection.loading, projection.queueRows, currentTracks) {
        !projection.loading && if (section == BrowserSection.QUEUES) projection.queueRows.any { !it.unavailable }
        else currentTracks.isNotEmpty()
    }
    val canPlaySearchResults = playerRepository != null && hasPlayableSearchResults
    val viewedQueue = playerState.book.viewed
    val remainingSearchRows = remember(section, projection.loading, projection.queueRows, viewedQueue?.entries, viewedQueue?.currentId) {
        if (section == BrowserSection.QUEUES && !projection.loading) remainingQueueMatches(viewedQueue, projection.queueRows)
        else emptyList()
    }
    val canPlayPlaylist = playerRepository != null && openPlaylist?.sourceError == null && currentTracks.isNotEmpty()
    val playlistQueueName = openPlaylist?.let { snapshot ->
        searchQueueName ?: if (snapshot.live) snapshot.document.displayName else snapshot.document.displayName.substringBeforeLast('.')
    }
    val showTopBrowseShuffle = !showSearchPlayback && openPlaylist == null && playerRepository != null && !projection.loading &&
        currentTracks.isNotEmpty() && (
            (detail == null && section == BrowserSection.SONGS) ||
                detail?.kind in setOf(DetailKind.ARTIST, DetailKind.GENRE, DetailKind.ALBUM)
            )
    val canAlbumShuffleCurrent = remember(section, detail?.kind, currentTracks, projection.queueRows) {
        if (detail?.kind == DetailKind.ALBUM) {
            false
        } else if (section == BrowserSection.QUEUES) {
            ShuffleStrategies.canAlbumShuffle(projection.queueRows)
        } else {
            hasMultipleAlbums(currentTracks)
        }
    }
    val canSmartShuffleCurrent = remember(section, currentTracks, projection.queueRows) {
        if (section == BrowserSection.QUEUES) {
            ShuffleStrategies.canSmartShuffle(projection.queueRows)
        } else {
            currentTracks.size >= 2
        }
    }

    fun openNowPlaying() {
        sectionName = BrowserSection.NOW_PLAYING.name
        detailKind = null
        detailKey = null
    }

    LaunchedEffect(tracks) {
        if (selectedIds.isNotEmpty()) {
            val available = withContext(Dispatchers.Default) { tracks.mapTo(hashSetOf(), LibraryTrack::stableId) }
            selectedIds = selectedIds.filter { it in available || it in queueTracksById }
        }
    }
    LaunchedEffect(query, trackSort) {
        songsScrollState.scrollToItem(0)
        albumsScrollState.scrollToItem(0)
        artistsScrollState.scrollToItem(0)
        genresScrollState.scrollToItem(0)
        playlistsScrollState.scrollToItem(0)
        detailScrollState.scrollToItem(0)
    }
    LaunchedEffect(selectedIds) {
        if (selectedIds.isEmpty()) {
            advancedExpanded = false
            optionsExpanded = false
        }
    }

    BackHandler(enabled = editorTrackIds.isNotEmpty() || detail != null || selectedIds.isNotEmpty()) {
        when {
            editorTrackIds.isNotEmpty() -> if (!membershipSubmitted) editorTrackIds = emptyList()
            detail != null -> {
                detailKind = null
                detailKey = null
            }
            else -> selectedIds = emptyList()
        }
    }

    val songPlayback = playerRepository?.let { repository -> SongPlaybackActions(repository, queueName = searchQueueName ?: "New queue", navigate = { kind, key ->
        showStats = false
        sectionName = when(kind) { "Album" -> BrowserSection.ALBUMS.name; "Artist" -> BrowserSection.ARTISTS.name; else -> BrowserSection.GENRES.name }
        detailKind = when(kind) { "Album" -> DetailKind.ALBUM.name; "Artist" -> DetailKind.ARTIST.name; else -> DetailKind.GENRE.name }
        detailKey = key
    }) { track ->
        showStats = false
        repository.create(searchQueueName ?: detailTitle(detail, state) ?: section.label, currentTracks, track)
        sectionName = BrowserSection.NOW_PLAYING.name
        detailKind = null
        detailKey = null
    } }
    CompositionLocalProvider(LocalSongPlayback provides songPlayback, LocalLibraryRefresh provides actions.refreshLibrary) {
    if (showStats) {
        ListeningStatsScreen(
            tracks = state.allTracks,
            playlists = playlists,
            playerRepository = playerRepository,
            onEditPlaylists = { editorTrackIds = listOf(it.stableId) },
            onOpenArtist = { artist ->
                showStats = false
                sectionName = BrowserSection.ARTISTS.name
                detailKind = DetailKind.ARTIST.name
                detailKey = artist
            },
            onNavigateToNowPlaying = {
                showStats = false
                sectionName = BrowserSection.NOW_PLAYING.name
                detailKind = null
                detailKey = null
            },
            onDismiss = { showStats = false },
        )
    } else Scaffold(
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).imePadding(),
        topBar = {
            Column {
                BrowserTopBar(
                    title = if (playerSection) section.label else detailTitle(detail, state) ?: section.label,
                    stats = if (playerSection) "" else headerStats,
                    canGoBack = detail != null,
                    onBack = {
                        detailKind = null
                        detailKey = null
                    },
                    onSettings = { showSettings = true },
                    showSearchPlayback = showSearchPlayback,
                    showTopBrowseShuffle = showTopBrowseShuffle,
                    showRemainingOptions = section == BrowserSection.QUEUES,
                    canPlaySearchResults = canPlaySearchResults,
                    canPlayRemaining = playerRepository != null && remainingSearchRows.isNotEmpty(),
                    canAlbumShuffle = canAlbumShuffleCurrent,
                    canSmartShuffle = canSmartShuffleCurrent,
                    onPlaySearchResults = {
                        if (section == BrowserSection.QUEUES) {
                            playerRepository?.playQueueMatchesInOrder(searchQueueName ?: section.label, projection.queueRows)
                        } else {
                            playerRepository?.playAllInOrder(searchQueueName ?: section.label, currentTracks)
                        }
                        openNowPlaying()
                    },
                    onShuffleSearchResults = { mode ->
                        if (section == BrowserSection.QUEUES) {
                            playerRepository?.shuffleQueueMatches(
                                searchQueueName ?: section.label,
                                projection.queueRows,
                                mode,
                                playCountTotals,
                            )
                        } else {
                            playerRepository?.shuffleAndPlay(
                                searchQueueName ?: detailTitle(detail, state) ?: section.label,
                                currentTracks,
                                mode,
                                playCountTotals,
                            )
                        }
                        openNowPlaying()
                    },
                    onPlayRemaining = {
                        playerRepository?.playQueueMatchesInOrder(searchQueueName ?: section.label, remainingSearchRows)
                        openNowPlaying()
                    },
                    onShuffleRemaining = { mode ->
                        playerRepository?.shuffleQueueMatches(
                            searchQueueName ?: section.label,
                            remainingSearchRows,
                            mode,
                            playCountTotals,
                        )
                        openNowPlaying()
                    },
                    onRules = {
                        val id = openPlaylist?.takeIf { it.live }?.document?.uri?.schemeSpecificPart
                        if (editingRecipeId != id) builderDraft = null
                        editingRecipeId = id; actions.clearMutationMessage(); showRules = true
                    },
                    showRules = section == BrowserSection.PLAYLISTS && detail == null,
                    onNewPlaylist = { showNewPlaylist = true },
                    albumSort = trackSort.takeIf { detail?.kind == DetailKind.ALBUM },
                    onSort = { trackSortName = it.name },
                )
                if (openPlaylist != null) PlaylistActionBar(
                    playlist = openPlaylist,
                    sort = trackSort,
                    onSort = { trackSortName = it.name },
                    menuExpanded = playlistMenuExpanded,
                    onMenuExpanded = { playlistMenuExpanded = it },
                    canPlay = canPlayPlaylist,
                    canAlbumShuffle = canAlbumShuffleCurrent,
                    canSmartShuffle = canSmartShuffleCurrent,
                    onPlay = {
                        playlistQueueName?.let { playerRepository?.playAllInOrder(it, currentTracks) }
                        openNowPlaying()
                    },
                    onShuffle = { mode ->
                        playlistQueueName?.let { playerRepository?.shuffleAndPlay(it, currentTracks, mode, playCountTotals) }
                        openNowPlaying()
                    },
                    onRules = {
                        val id = openPlaylist.takeIf { it.live }?.document?.uri?.schemeSpecificPart
                        if (editingRecipeId != id) builderDraft = null
                        editingRecipeId = id; actions.clearMutationMessage(); showRules = true
                    },
                    onRename = { renameDocumentUri = openPlaylist.document.uri.toString() },
                    onDelete = { deleteDocumentUri = openPlaylist.document.uri.toString() },
                    onSelectAll = {
                        selectedIds = LibrarySelection.selectAll(selectedIds, currentTrackIds)
                    },
                )
            }
        },
        bottomBar = {
            Column {
                if (selectedIds.isNotEmpty() && section != BrowserSection.NOW_PLAYING) {
                    SelectionBar(
                        selectedTracks = selectedTracks,
                        currentSelected = currentSelected,
                        optionsExpanded = optionsExpanded,
                        advancedExpanded = advancedExpanded,
                        rangeAvailable = currentSelected >= 2,
                        canUseActiveQueue = playerState.book.activeId != null,
                        canAddToQueue = playerRepository != null,
                        onOptionsExpanded = { optionsExpanded = it },
                        onQueue = { optionsExpanded = false; addSelectionToQueue = true },
                        onPlayNext = { optionsExpanded = false; playerState.book.activeId?.let { playerRepository?.insert(it, selectedTracks, true) } },
                        onAppendToActiveQueue = { optionsExpanded = false; playerState.book.activeId?.let { playerRepository?.insert(it, selectedTracks) } },
                        onAdvancedExpanded = { advancedExpanded = it },
                        onPlaylist = {
                            optionsExpanded = false
                            editorTrackIds = selectedIds
                        },
                        onSelectAll = {
                            selectedIds = LibrarySelection.selectAll(
                                selectedIds,
                                currentTrackIds,
                            )
                        },
                        onDeselectAll = {
                            selectedIds = LibrarySelection.deselectAll(
                                selectedIds,
                                currentTrackIds,
                            )
                        },
                        onSelectBetween = {
                            selectedIds = LibrarySelection.selectBetween(
                                selectedIds,
                                currentTrackIds,
                            )
                        },
                        onInvert = {
                            selectedIds = LibrarySelection.invert(
                                selectedIds,
                                currentTrackIds,
                            )
                        },
                        onCancel = { selectedIds = emptyList() },
                    )
                }
                if (section == BrowserSection.QUEUES) SearchBar(queueQuery, { queueQuery = it }, { queueQuery = "" })
                else if (!playerSection) SearchBar(query = query, onQueryChange = { query = it }, onClear = { query = "" })
                if (keyboardVisible) {
                    Spacer(Modifier.height(6.dp))
                } else {
                    Surface(tonalElevation = 3.dp) {
                        Row(Modifier.fillMaxWidth().navigationBarsPadding().height(56.dp).padding(horizontal = 4.dp).selectableGroup()) {
                            BrowserSection.entries.forEach { destination ->
                                Box(
                                    Modifier.weight(1f).fillMaxHeight()
                                        .background(if (section == destination) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                        .selectable(
                                        selected = section == destination, role = Role.Tab,
                                        onClick = {
                                            if (section != destination) scrollScope.launch { rootScrollState(destination).scrollToItem(0) }
                                            sectionName = destination.name
                                            detailKind = null
                                            detailKey = null
                                        },
                                    ), contentAlignment = Alignment.Center,
                                ) {
                                    PlayerIcon(sectionIcon(destination), destination.label)
                                }
                            }
                        }
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                playerSection && playerRepository != null -> {
                    when {
                        playerState.corruptStore -> PlayerStartupRecovery(
                            message = playerState.error ?: "Saved playback queues could not be read.",
                            actionLabel = "Archive corrupt file & reset queues",
                            onAction = playerRepository::resetCorruptStore,
                        )
                        (!playerState.ready || !playerState.connected) && playerState.error != null -> PlayerStartupRecovery(
                            message = playerState.error,
                            actionLabel = "Retry connection",
                            onAction = playerRepository::requestReconnect,
                        )
                        !playerState.ready || !playerState.connected -> Loading("Connecting player…")
                        section == BrowserSection.NOW_PLAYING -> NowPlayingScreen(playerState, playerRepository) { editorTrackIds = listOf(it.stableId) }
                        else -> QueuesScreen(playerState, playerRepository, { editorTrackIds = listOf(it.stableId) }, actions.createPlaylist,
                            queueQuery, projection.queueRows, projection.loading, selectedSet, { id -> selectedIds = if (id in selectedSet) selectedIds - id else selectedIds + id },
                            { id -> if (id !in selectedSet) selectedIds = selectedIds + id })
                    }
                }
                state.permissionRequired -> PermissionRequired(actions.requestAudioPermission)
                state.loadingLibrary && state.allTracks.isEmpty() -> Loading("Scanning music…")
                state.error != null && state.allTracks.isEmpty() -> EmptyMessage(state.error)
                else -> BrowserContent(
                    state = state,
                    playlistFilter = playlistFilter,
                    onPlaylistFilter = { playlistFilter = it },
                    tracks = tracks,
                    currentTracks = currentUnique,
                    projection = projection,
                    rootScrollState = rootScrollState(section),
                    detailScrollState = detailScrollState,
                    section = section,
                    detail = detail,
                    query = query,
                    selected = selectedSet,
                    selectionMode = selectedIds.isNotEmpty(),
                    onOpenDetail = { next ->
                        detailKind = next.kind.name
                        detailKey = next.key
                    },
                    onLongPress = { track ->
                        if (track.stableId !in selectedSet) selectedIds = selectedIds + track.stableId
                    },
                    onToggle = { track ->
                        selectedIds = if (track.stableId in selectedSet) {
                            selectedIds - track.stableId
                        } else {
                            selectedIds + track.stableId
                        }
                    },
                    onPlaylist = { track -> editorTrackIds = listOf(track.stableId) },
                )
            }
            if ((state.loadingLibrary || state.mutation is BrowserMutationState.Working) && state.allTracks.isNotEmpty() && !membershipSubmitted) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            }
        }
    }

    LaunchedEffect(state.mutation, membershipSubmitted) {
        if (membershipSubmitted) when (state.mutation) {
            is BrowserMutationState.Result -> {
                actions.clearMutationMessage()
                editorTrackIds = emptyList()
                // Clearing the message is asynchronous; releasing suppression here would flash the success dialog.
            }
            is BrowserMutationState.Error, BrowserMutationState.Idle -> membershipSubmitted = false
            else -> Unit
        }
    }
    if (editorTrackIds.isNotEmpty()) {
        Dialog(onDismissRequest = { if (!membershipSubmitted) editorTrackIds = emptyList() }) {
            Surface(Modifier.fillMaxWidth().fillMaxHeight(.86f), shape = RoundedCornerShape(20.dp)) {
                MembershipEditor(state, editorTracks, actions, membershipSubmitted, { membershipSubmitted = true }) { if (!membershipSubmitted) editorTrackIds = emptyList() }
            }
        }
    }
    if (addSelectionToQueue && playerRepository != null) AddToQueueDialog(selectedTracks, playerRepository) { addSelectionToQueue = false }
    if (playerState.error != null && playerState.ready) AlertDialog(onDismissRequest = { playerRepository?.clearError() },
        title = { Text("Player") }, text = { Text(playerState.error) }, confirmButton = { TextButton(onClick = { playerRepository?.clearError() }) { Text("OK") } })
    if (showSettings) {
        SettingsSheet(
            state = state,
            actions = actions,
            playerRepository = playerRepository,
            onOpenListeningStats = {
                showSettings = false
                showStats = true
            },
            onDismiss = { showSettings = false },
        )
    }
    renameDocumentUri?.let { uri ->
        val document = state.browserPlaylists.firstOrNull { it.document.uri.toString() == uri }?.document
        if (document != null) NameDialog(
            title = "Rename playlist",
            initialName = document.displayName.substringBeforeLast('.'),
            confirmLabel = "Rename",
            supportingText = null,
            onDismiss = { renameDocumentUri = null },
            onConfirm = {
                actions.renamePlaylist(document, it)
                renameDocumentUri = null
                detailKind = null
                detailKey = null
            },
        ) else renameDocumentUri = null
    }
    deleteDocumentUri?.let { uri ->
        val document = state.browserPlaylists.firstOrNull { it.document.uri.toString() == uri }?.document
        if (document != null) AlertDialog(
            onDismissRequest = { deleteDocumentUri = null },
            title = { Text("Delete ${document.displayName}?") },
            text = { Text(if(document.uri.scheme == "shmemplay-live") "This removes the local rule definition. Audio and M3U files stay on your phone." else "This deletes the playlist file. The audio files stay on your phone.") },
            confirmButton = {
                TextButton(onClick = {
                    actions.deletePlaylist(document)
                    deleteDocumentUri = null
                    detailKind = null
                    detailKey = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleteDocumentUri = null }) { Text("Cancel") } },
        ) else deleteDocumentUri = null
    }
    if (showNewPlaylist) NameDialog("New playlist", "", "Create", "Start with an empty playlist.",
        { showNewPlaylist = false }) { name ->
        actions.createPlaylist(name, emptyList())
        showNewPlaylist = false
    }
    MutationDialogs(state, actions, suppressSuccess = membershipSubmitted)
    }
}

@Composable
private fun BrowserTopBar(
    title: String,
    stats: String,
    canGoBack: Boolean,
    onBack: () -> Unit,
    onSettings: () -> Unit,
    showSearchPlayback: Boolean,
    showTopBrowseShuffle: Boolean,
    showRemainingOptions: Boolean,
    canPlaySearchResults: Boolean,
    canPlayRemaining: Boolean,
    canAlbumShuffle: Boolean,
    canSmartShuffle: Boolean,
    onPlaySearchResults: () -> Unit,
    onShuffleSearchResults: (ShuffleMode) -> Unit,
    onPlayRemaining: () -> Unit,
    onShuffleRemaining: (ShuffleMode) -> Unit,
    showRules: Boolean,
    onRules: () -> Unit,
    onNewPlaylist: () -> Unit,
    albumSort: TrackSort?,
    onSort: (TrackSort) -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
        Row(
            modifier = Modifier.fillMaxWidth().statusBarsPadding().height(68.dp).padding(start = if (canGoBack) 0.dp else 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                if (canGoBack) {
                    BackChevronButton(onClick = onBack)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        modifier = Modifier.semantics { testTag = "app-title" },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (stats.isNotBlank()) Text(
                        stats,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (albumSort != null) TrackSortButton("album", albumSort, onSort)
                if (showRules) {
                    var creationMenu by remember { mutableStateOf(false) }
                    Box {
                        PlayerButton(R.drawable.ic_plus, "Create playlist") { creationMenu = true }
                        DropdownMenu(creationMenu, { creationMenu = false }) {
                            DropdownMenuItem(text = { Text("New playlist") }, onClick = { creationMenu = false; onNewPlaylist() })
                            DropdownMenuItem(text = { Text("New playlist from rules") }, onClick = { creationMenu = false; onRules() })
                        }
                    }
                }
                if (showSearchPlayback) {
                    if (showRemainingOptions) {
                        QueueSearchPlaybackButton(
                            icon = R.drawable.ic_play,
                            label = "Play all search results",
                            verb = "Play",
                            enabled = canPlaySearchResults,
                            canPlayRemaining = canPlayRemaining,
                            onAll = onPlaySearchResults,
                            onRemaining = onPlayRemaining,
                        )
                        ShuffleDropdownButton(
                            label = "Shuffle search results",
                            enabled = canPlaySearchResults,
                            canAlbumShuffle = canAlbumShuffle,
                            canSmartShuffle = canSmartShuffle,
                            showRemainingOption = true,
                            canShuffleRemaining = canPlayRemaining,
                            onShuffle = onShuffleSearchResults,
                            onShuffleRemaining = onShuffleRemaining,
                        )
                    } else {
                        PlayerButton(R.drawable.ic_play, "Play all search results", canPlaySearchResults, onPlaySearchResults)
                        ShuffleDropdownButton(
                            label = "Shuffle search results",
                            enabled = canPlaySearchResults,
                            canAlbumShuffle = canAlbumShuffle,
                            canSmartShuffle = canSmartShuffle,
                            onShuffle = onShuffleSearchResults,
                        )
                    }
                } else if (showTopBrowseShuffle) {
                    ShuffleDropdownButton(
                        label = "Shuffle",
                        enabled = true,
                        canAlbumShuffle = canAlbumShuffle,
                        canSmartShuffle = canSmartShuffle,
                        onShuffle = onShuffleSearchResults,
                    )
                }
                PlayerButton(R.drawable.ic_settings, "Settings", action = onSettings)
            }
        }
    }
}

@Composable
private fun QueueSearchPlaybackButton(
    icon: Int,
    label: String,
    verb: String,
    enabled: Boolean,
    canPlayRemaining: Boolean,
    onAll: () -> Unit,
    onRemaining: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = Modifier.size(48.dp)
                .alpha(if (enabled) 1f else .38f)
                .combinedClickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onAll,
                    onLongClickLabel = "Choose $verb all or remaining",
                    onLongClick = { menuExpanded = true },
                )
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            PlayerIcon(icon, null)
        }
        DropdownMenu(menuExpanded, { menuExpanded = false }) {
            DropdownMenuItem(text = { Text("$verb all") }, enabled = enabled, onClick = {
                menuExpanded = false
                onAll()
            })
            DropdownMenuItem(text = { Text("$verb remaining") }, enabled = canPlayRemaining, onClick = {
                menuExpanded = false
                onRemaining()
            })
        }
    }
}

@Composable
private fun TrackSortButton(label: String, sort: TrackSort, onSort: (TrackSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        PlayerButton(R.drawable.ic_arrow_down_wide_narrow, "Sort $label: ${sort.label}") { expanded = true }
        DropdownMenu(expanded, { expanded = false }) {
            TrackSort.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    trailingIcon = { if (sort == option) Text("✓") },
                    onClick = {
                        expanded = false
                        onSort(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun ShuffleDropdownButton(
    label: String,
    enabled: Boolean,
    canAlbumShuffle: Boolean,
    canSmartShuffle: Boolean,
    showRemainingOption: Boolean = false,
    canShuffleRemaining: Boolean = false,
    onShuffle: (ShuffleMode) -> Unit,
    onShuffleRemaining: ((ShuffleMode) -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    val hasExtraOptions = canAlbumShuffle || canSmartShuffle || showRemainingOption
    Box {
        PlayerButton(R.drawable.ic_shuffle, label, enabled) {
            if (hasExtraOptions) {
                expanded = true
            } else {
                onShuffle(ShuffleMode.STANDARD)
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(if (showRemainingOption) "Shuffle all" else "Shuffle") },
                enabled = enabled,
                onClick = {
                    expanded = false
                    onShuffle(ShuffleMode.STANDARD)
                },
            )
            if (showRemainingOption && onShuffleRemaining != null) {
                DropdownMenuItem(
                    text = { Text("Shuffle remaining") },
                    enabled = canShuffleRemaining,
                    onClick = {
                        expanded = false
                        onShuffleRemaining(ShuffleMode.STANDARD)
                    },
                )
            }
            if (canAlbumShuffle) {
                DropdownMenuItem(
                    text = { Text("Shuffle albums") },
                    enabled = enabled,
                    onClick = {
                        expanded = false
                        onShuffle(ShuffleMode.ALBUM)
                    },
                )
            }
            if (canSmartShuffle) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text("Smart shuffle")
                            Text(
                                "Artist-spaced · least played",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    enabled = enabled,
                    onClick = {
                        expanded = false
                        onShuffle(ShuffleMode.SMART)
                    },
                )
            }
        }
    }
}

private fun hasMultipleAlbums(tracks: List<LibraryTrack>): Boolean {
    var firstKey: String? = null
    var hasKnownAlbum = false
    var hasMultipleGroups = false
    for (track in tracks) {
        val albumName = track.album.trim()
        val isKnown = albumName.isNotEmpty() && !albumName.equals("Unknown album", ignoreCase = true)
        if (isKnown) hasKnownAlbum = true
        val key = if (!isKnown) {
            "unknown:${track.stableId}"
        } else if (track.albumId != null) {
            "id:${track.albumId}"
        } else {
            "name:${albumName.lowercase()}"
        }
        if (firstKey == null) {
            firstKey = key
        } else if (key != firstKey) {
            hasMultipleGroups = true
        }
        if (hasKnownAlbum && hasMultipleGroups) return true
    }
    return false
}

@Composable
private fun PlaylistActionBar(
    playlist: PlaylistSnapshot,
    sort: TrackSort,
    onSort: (TrackSort) -> Unit,
    menuExpanded: Boolean,
    onMenuExpanded: (Boolean) -> Unit,
    canPlay: Boolean,
    canAlbumShuffle: Boolean,
    canSmartShuffle: Boolean,
    onPlay: () -> Unit,
    onShuffle: (ShuffleMode) -> Unit,
    onRules: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onSelectAll: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxWidth().semantics { testTag = "playlist-action-bar" }) {
            Row(
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TrackSortButton("playlist", sort, onSort)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PlayerButton(R.drawable.ic_play, "Play playlist in order", canPlay, onPlay)
                    ShuffleDropdownButton(
                        label = "Shuffle playlist",
                        enabled = canPlay,
                        canAlbumShuffle = canAlbumShuffle,
                        canSmartShuffle = canSmartShuffle,
                        onShuffle = onShuffle,
                    )
                    Box {
                        PlayerButton(R.drawable.ic_ellipsis, "Playlist options") { onMenuExpanded(true) }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { onMenuExpanded(false) },
                        ) {
                            if (playlist.live) DropdownMenuItem(text = { Text("Edit rules / repair sources") }, onClick = { onMenuExpanded(false); onRules() })
                            DropdownMenuItem(text = { Text("Rename playlist") }, onClick = {
                                onMenuExpanded(false); onRename()
                            })
                            DropdownMenuItem(text = { Text("Delete playlist") }, onClick = {
                                onMenuExpanded(false); onDelete()
                            })
                            DropdownMenuItem(text = { Text("Select all") }, onClick = {
                                onMenuExpanded(false); onSelectAll()
                            })
                        }
                    }
                }
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun BrowserContent(
    state: LibraryBrowserState,
    playlistFilter: String,
    onPlaylistFilter: (String) -> Unit,
    tracks: List<LibraryTrack>,
    currentTracks: List<LibraryTrack>,
    projection: BrowserProjection,
    rootScrollState: LazyListState,
    detailScrollState: LazyListState,
    section: BrowserSection,
    detail: BrowserDetail?,
    query: String,
    selected: Set<String>,
    selectionMode: Boolean,
    onOpenDetail: (BrowserDetail) -> Unit,
    onLongPress: (LibraryTrack) -> Unit,
    onToggle: (LibraryTrack) -> Unit,
    onPlaylist: (LibraryTrack) -> Unit,
) {
    if (projection.loading) {
        Loading(if (query.isBlank()) "Preparing library…" else "Preparing search…")
        return
    }
    if (detail != null) {
        if (detail.kind == DetailKind.PLAYLIST) {
            val snapshot = state.browserPlaylists.firstOrNull { it.document.uri.toString() == detail.key }
            if (snapshot == null) EmptyMessage("Playlist no longer exists.") else PlaylistEntries(
                snapshot = snapshot,
                entries = projection.entries,
                listState = detailScrollState,
                selected = selected,
                selectionMode = selectionMode,
                onLongPress = onLongPress,
                onToggle = onToggle,
                onPlaylist = onPlaylist,
            )
        } else {
            TrackList(
                tracks = currentTracks,
                listState = detailScrollState,
                selected = selected,
                selectionMode = selectionMode,
                onLongPress = onLongPress,
                onToggle = onToggle,
                onPlaylist = onPlaylist,
            )
        }
        return
    }
    when (section) {
        BrowserSection.QUEUES, BrowserSection.NOW_PLAYING -> Unit
        BrowserSection.SONGS -> TrackList(
            tracks = currentTracks,
            listState = rootScrollState,
            selected = selected,
            selectionMode = selectionMode,
            onLongPress = onLongPress,
            onToggle = onToggle,
            onPlaylist = onPlaylist,
        )
        BrowserSection.ALBUMS -> GroupList(projection.groups, DetailKind.ALBUM, rootScrollState, onOpenDetail)
        BrowserSection.ARTISTS -> GroupList(projection.groups, DetailKind.ARTIST, rootScrollState, onOpenDetail)
        BrowserSection.GENRES -> GroupList(projection.groups, DetailKind.GENRE, rootScrollState, onOpenDetail)
        BrowserSection.PLAYLISTS -> PlaylistList(state, projection.playlists, rootScrollState, onOpenDetail, playlistFilter, onPlaylistFilter)
    }
}

@Composable
private fun TrackList(
    tracks: List<LibraryTrack>,
    listState: LazyListState,
    selected: Set<String>,
    selectionMode: Boolean,
    onLongPress: (LibraryTrack) -> Unit,
    onToggle: (LibraryTrack) -> Unit,
    onPlaylist: (LibraryTrack) -> Unit,
) {
    if (tracks.isEmpty()) {
        EmptyMessage("No songs match this list.")
        return
    }
    val labels = remember(tracks) { tracks.map(LibraryTrack::title) }
    FastScrollableLazyColumn(
        listState = listState,
        itemCount = tracks.size,
        bucketLabels = labels,
        liveDrag = false,
    ) {
        items(tracks, key = LibraryTrack::stableId) { track ->
            SongRow(track, track.stableId in selected, selectionMode, onLongPress, onToggle, onPlaylist)
        }
    }
}

@Composable
internal fun FastScrollableLazyColumn(
    listState: LazyListState,
    itemCount: Int,
    bucketLabels: List<String>?,
    liveDrag: Boolean,
    precomputedTargets: List<FastScrollTarget>? = null,
    content: LazyListScope.() -> Unit,
) {
    val computedTargets by produceState<Pair<List<String>?, List<FastScrollTarget>>?>(null, bucketLabels, precomputedTargets) {
        value = bucketLabels to (precomputedTargets ?: withContext(Dispatchers.Default) { bucketLabels?.let(FastScrollIndex::targets).orEmpty() })
    }
    val targets = precomputedTargets ?: computedTargets?.takeIf { it.first == bucketLabels }?.second.orEmpty()
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(top = 6.dp, end = 20.dp),
            content = content,
        )
        FastScrollbar(
            listState = listState,
            itemCount = itemCount,
            targets = targets,
            liveDrag = liveDrag,
        )
    }
}

@Composable
private fun FastScrollbar(
    listState: LazyListState,
    itemCount: Int,
    targets: List<FastScrollTarget>,
    liveDrag: Boolean,
) {
    val density = LocalDensity.current
    val scrollScope = rememberCoroutineScope()
    var scrollJob by remember { mutableStateOf<Job?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var selectedTarget by remember { mutableStateOf<FastScrollTarget?>(null) }
    var containerHeightPx by remember { mutableIntStateOf(0) }
    var lastLiveItem by remember { mutableIntStateOf(-1) }

    val verticalPaddingPx = with(density) { 4.dp.toPx() }
    val trackHeightPx = (containerHeightPx - verticalPaddingPx * 2f).coerceAtLeast(0f)
    val scrollMetrics by remember(listState, itemCount) {
        derivedStateOf {
            val visibleCount = listState.layoutInfo.visibleItemsInfo.size
            val canBack = listState.canScrollBackward
            val canFwd = listState.canScrollForward
            val fraction = when {
                !canBack -> 0f
                !canFwd -> 1f
                else -> {
                    val maximumFirstItem = (itemCount - visibleCount).coerceAtLeast(1)
                    (listState.firstVisibleItemIndex.toFloat() / maximumFirstItem).coerceIn(0f, 1f)
                }
            }
            Triple(visibleCount, canBack || canFwd, fraction)
        }
    }
    val visibleCount = scrollMetrics.first
    val isScrollable = scrollMetrics.second
    val passiveFraction = scrollMetrics.third
    val visibleFraction = if (itemCount > 0) visibleCount.toFloat() / itemCount else 1f
    val minimumThumbHeightPx = with(density) { 36.dp.toPx() }
    val thumbHeightPx = if (trackHeightPx == 0f) {
        0f
    } else {
        (trackHeightPx * visibleFraction).coerceAtLeast(minimumThumbHeightPx).coerceAtMost(trackHeightPx)
    }
    val displayedFraction = if (dragging) dragFraction else passiveFraction
    val thumbTopPx = displayedFraction * (trackHeightPx - thumbHeightPx).coerceAtLeast(0f)
    val idleWidth = 3.dp
    val activeWidth = 10.dp
    val thumbWidth = if (dragging) activeWidth else idleWidth
    val centerInset = 8.dp
    val bubbleSize = 58.dp
    val bubbleSizePx = with(density) { bubbleSize.toPx() }
    val bubbleTopPx = (
        verticalPaddingPx + dragFraction * trackHeightPx - bubbleSizePx / 2f
    ).coerceIn(0f, (containerHeightPx - bubbleSizePx).coerceAtLeast(0f))

    fun updateDrag(y: Float) {
        if (trackHeightPx <= 0f) return
        val fraction = (y / trackHeightPx).coerceIn(0f, 1f)
        dragFraction = fraction
        if (liveDrag) {
            val item = (fraction * (itemCount - 1).coerceAtLeast(0)).roundToInt()
            if (item != lastLiveItem) {
                lastLiveItem = item
                scrollJob?.cancel()
                scrollJob = scrollScope.launch { listState.scrollToItem(item) }
            }
        } else if (targets.isNotEmpty()) {
            val targetIndex = (fraction * targets.size).toInt().coerceAtMost(targets.lastIndex)
            selectedTarget = targets[targetIndex]
        }
    }

    Box(
        Modifier.fillMaxSize().onSizeChanged { containerHeightPx = it.height },
    ) {
        if (isScrollable && trackHeightPx > 0f) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(28.dp)
                    .padding(vertical = 4.dp)
                    .pointerInput(liveDrag, itemCount, targets) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            dragging = true
                            lastLiveItem = -1
                            updateDrag(down.position.y)
                            var released = false
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) {
                                        released = true
                                        break
                                    }
                                    change.consume()
                                    updateDrag(change.position.y)
                                }
                            } finally {
                                if (released && !liveDrag) {
                                    selectedTarget?.let { target ->
                                        scrollJob?.cancel()
                                        scrollJob = scrollScope.launch { listState.scrollToItem(target.itemIndex) }
                                    }
                                }
                                dragging = false
                                selectedTarget = null
                                lastLiveItem = -1
                            }
                        }
                    },
            ) {
                Box(
                    Modifier
                        .align(Alignment.CenterEnd)
                        .offset(x = -(centerInset - idleWidth / 2))
                        .fillMaxHeight()
                        .width(idleWidth)
                        .clip(RoundedCornerShape(99.dp))
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .28f)),
                )
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = -(centerInset - thumbWidth / 2))
                        .offset { IntOffset(0, thumbTopPx.roundToInt()) }
                        .width(thumbWidth)
                        .height(with(density) { thumbHeightPx.toDp() })
                        .clip(RoundedCornerShape(99.dp))
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
            if (dragging && !liveDrag && selectedTarget != null) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = -38.dp)
                        .offset { IntOffset(0, bubbleTopPx.roundToInt()) }
                        .size(bubbleSize),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.primary,
                    shadowElevation = 8.dp,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            selectedTarget?.label.orEmpty(),
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistEntries(
    snapshot: PlaylistSnapshot,
    entries: List<io.github.shmemcat.shmemplay.playlists.PlaylistEntry>,
    listState: LazyListState,
    selected: Set<String>,
    selectionMode: Boolean,
    onLongPress: (LibraryTrack) -> Unit,
    onToggle: (LibraryTrack) -> Unit,
    onPlaylist: (LibraryTrack) -> Unit,
) {
    if (snapshot.sourceError != null) { EmptyMessage(snapshot.sourceError); return }
    if (entries.isEmpty()) {
        EmptyMessage("No playlist entries match this search.")
        return
    }
    FastScrollableLazyColumn(
        listState = listState,
        itemCount = entries.size,
        bucketLabels = null,
        liveDrag = true,
    ) {
        itemsIndexed(entries, key = { index, entry -> "${entry.normalizedPath}-$index" }) { _, entry ->
            val track = entry.track
            if (track == null) {
                Row(
                    Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FallbackArtwork("?", false)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(entry.normalizedPath.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("File not found in music library", style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else {
                SongRow(track, track.stableId in selected, selectionMode, onLongPress, onToggle, onPlaylist)
            }
        }
    }
}

@Composable
private fun SongRow(
    track: LibraryTrack,
    selected: Boolean,
    selectionMode: Boolean,
    onLongPress: (LibraryTrack) -> Unit,
    onToggle: (LibraryTrack) -> Unit,
    onPlaylist: (LibraryTrack) -> Unit,
) {
    var menu by rememberSaveable(track.stableId) { mutableStateOf(false) }
    val playback = LocalSongPlayback.current
    val background = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .background(background)
            .combinedClickable(
                onClick = { if (selectionMode) onToggle(track) else playback?.play?.invoke(track) },
                onLongClick = { onLongPress(track) },
            )
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AlbumArtwork(track, selected, Modifier.size(44.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${track.artist} · ${track.album}",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(formatDuration(track.durationMs), style = MaterialTheme.typography.bodySmall)
        PlayerButton(R.drawable.ic_ellipsis, "Options for " + track.title) { menu = true }
    }
    if (menu) SongOptionsDialog(track, playback?.repository, null, onPlaylist) { menu = false }
}

@Composable
internal fun AlbumArtwork(track: LibraryTrack, selected: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // Do NOT key requestedSize on track.stableId: when the track changes inside a fixed-size Box
    // (such as Now Playing), onSizeChanged does not re-fire if pixel dimensions stay identical.
    var requestedSize by remember { mutableStateOf<Size?>(null) }
    var bitmap by remember(track.stableId) { mutableStateOf(ArtworkLoader.peek(track, requestedSize)) }
    val imageBitmap = remember(bitmap) { bitmap?.asImageBitmap() }
    LaunchedEffect(track.stableId, requestedSize) {
        val size = requestedSize ?: return@LaunchedEffect
        val cached = ArtworkLoader.peek(track, size)
        if (cached != null) {
            if (bitmap !== cached) bitmap = cached
            return@LaunchedEffect
        }
        val loaded = withContext(Dispatchers.IO) { ArtworkLoader.load(context, track, size) }
        if (loaded != null) bitmap = loaded
    }
    Box(
        modifier
            .onSizeChanged { size ->
                if (size.width > 0 && size.height > 0) {
                    requestedSize = Size(size.width, size.height)
                }
            }
            .clip(RoundedCornerShape(6.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (imageBitmap != null) {
            Image(
                bitmap = imageBitmap,
                contentDescription = "Album artwork for ${track.album}",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) { PlayerIcon(R.drawable.ic_disc_3, null, Modifier.fillMaxSize(.55f)) }
        }
        if (selected) {
            Box(
                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = .65f)),
                contentAlignment = Alignment.Center,
            ) { Text("✓", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
private fun FallbackArtwork(label: String, selected: Boolean) {
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) { Text(if (selected) "✓" else label, fontWeight = FontWeight.Bold, fontSize = 22.sp) }
}

@Composable
private fun CategoryArtwork(kind: DetailKind) {
    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
        PlayerIcon(when(kind) {
            DetailKind.ARTIST -> R.drawable.ic_user_round
            DetailKind.GENRE -> R.drawable.ic_tags
            DetailKind.PLAYLIST -> R.drawable.ic_list_video
            DetailKind.ALBUM -> R.drawable.ic_disc_3
        }, null, Modifier.size(28.dp))
    }
}

@Composable
private fun GroupList(
    groups: List<Pair<String, List<LibraryTrack>>>,
    kind: DetailKind,
    listState: LazyListState,
    onOpen: (BrowserDetail) -> Unit,
) {
    var albumGrid by rememberSaveable { mutableStateOf(true) }
    if (groups.isEmpty()) {
        EmptyMessage("No groups match this search.")
        return
    }
    if (kind == DetailKind.ALBUM) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                PlayerButton(if (albumGrid) R.drawable.ic_list else R.drawable.ic_layout_grid, if (albumGrid) "Show albums as list" else "Show albums in grid") { albumGrid = !albumGrid }
            }
            val rows = remember(groups, albumGrid) { groups.chunked(if (albumGrid) 3 else 1) }
            val labels = remember(rows) { rows.map { it.first().first } }
            FastScrollableLazyColumn(listState, rows.size, labels, false) {
                items(rows, key = { it.first().first }) { albums ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        albums.forEach { (name, songs) ->
                            if (albumGrid) Column(Modifier.weight(1f).combinedClickable(onClick = { onOpen(BrowserDetail(kind, name)) }, onLongClick = {})) {
                                AlbumArtwork(songs.first(), false, Modifier.fillMaxWidth().aspectRatio(1f))
                                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                Text(songs.size.toString() + " songs", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else Row(Modifier.fillMaxWidth().height(58.dp).combinedClickable(onClick = { onOpen(BrowserDetail(kind, name)) }, onLongClick = {}), verticalAlignment = Alignment.CenterVertically) {
                                AlbumArtwork(songs.first(), false, Modifier.size(44.dp))
                                Column(Modifier.padding(start = 10.dp)) { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis); Text(songs.size.toString() + " songs", style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                        if (albumGrid) repeat(3 - albums.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
        return
    }
    val labels = remember(groups) { groups.map { it.first } }
    FastScrollableLazyColumn(
        listState = listState,
        itemCount = groups.size,
        bucketLabels = labels,
        liveDrag = false,
    ) {
        items(groups, key = { "${kind.name}-${it.first}" }) { (name, songs) ->
            Row(
                Modifier.fillMaxWidth().height(58.dp)
                    .combinedClickable(onClick = { onOpen(BrowserDetail(kind, name)) }, onLongClick = {}),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.width(10.dp))
                if (kind == DetailKind.ALBUM) AlbumArtwork(songs.first(), false, Modifier.size(44.dp))
                else CategoryArtwork(kind)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${songs.size} song${if (songs.size == 1) "" else "s"}", style = MaterialTheme.typography.bodySmall)
                }
                PlayerIcon(R.drawable.ic_chevron_down, null, Modifier.padding(end = 16.dp).size(22.dp).rotate(-90f))
            }
        }
    }
}

@Composable
private fun PlaylistList(
    state: LibraryBrowserState,
    playlists: List<PlaylistSearchRow>,
    listState: LazyListState,
    onOpen: (BrowserDetail) -> Unit,
    filter: String,
    onFilter: (String) -> Unit,
) {
    if (state.grant is PlaylistTreeGrantState.NotConfigured) {
        EmptyMessage("Choose your playlist folder in Settings.")
        return
    }
    Column(Modifier.fillMaxSize()) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("All","Files","Live").forEach { label -> androidx.compose.material3.FilterChip(filter == label, { onFilter(label) }, label = { Text(label) }) }
    }
    if (playlists.isEmpty()) Text("No playlists match this view.",Modifier.padding(16.dp))
    FastScrollableLazyColumn(
        listState = listState,
        itemCount = playlists.size,
        bucketLabels = null,
        liveDrag = true,
    ) {
        items(playlists, key = { it.snapshot.document.uri.toString() }) { row ->
            val snapshot = row.snapshot
            val songs = row.songs
            Row(
                Modifier.fillMaxWidth().height(58.dp)
                    .combinedClickable(
                        onClick = { onOpen(BrowserDetail(DetailKind.PLAYLIST, snapshot.document.uri.toString())) },
                        onLongClick = {},
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.width(10.dp))
                CategoryArtwork(DetailKind.PLAYLIST)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(snapshot.document.displayName.substringBeforeLast('.') + if (snapshot.live) " · Live" else "", fontWeight = FontWeight.SemiBold)
                    Text(
                        "${songs.size} song${if (songs.size == 1) "" else "s"}" +
                            if (snapshot.sourceError != null) " · source unavailable" else if (row.missingFiles) " · missing files" else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                PlayerIcon(R.drawable.ic_chevron_down, null, Modifier.padding(end = 16.dp).size(22.dp).rotate(-90f))
            }
        }
    }
    }
}

@Composable
private fun SelectionBar(
    selectedTracks: List<LibraryTrack>,
    currentSelected: Int,
    optionsExpanded: Boolean,
    advancedExpanded: Boolean,
    rangeAvailable: Boolean,
    canUseActiveQueue: Boolean,
    canAddToQueue: Boolean,
    onOptionsExpanded: (Boolean) -> Unit,
    onQueue: () -> Unit,
    onPlayNext: () -> Unit,
    onAppendToActiveQueue: () -> Unit,
    onAdvancedExpanded: (Boolean) -> Unit,
    onPlaylist: () -> Unit,
    onSelectAll: () -> Unit,
    onDeselectAll: () -> Unit,
    onSelectBetween: () -> Unit,
    onInvert: () -> Unit,
    onCancel: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        tonalElevation = 6.dp,
    ) {
        Column {
            Text(
                "${selectedTracks.size} song${if (selectedTracks.size == 1) "" else "s"} selected · " +
                    "${formatDuration(selectedTracks.sumOf(LibraryTrack::durationMs))} · $currentSelected in this list",
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                Box {
                    TextButton(onClick = { onOptionsExpanded(true) }) {
                        SelectionActionLabel("⋮", "Options")
                    }
                    DropdownMenu(expanded = optionsExpanded, onDismissRequest = { onOptionsExpanded(false) }) {
                        DropdownMenuItem(
                            text = { Text("Play after current song") },
                            leadingIcon = { PlayerIcon(R.drawable.ic_skip_forward, null) },
                            enabled = canUseActiveQueue,
                            onClick = onPlayNext,
                        )
                        DropdownMenuItem(
                            text = { Text("Add to currently playing queue") },
                            leadingIcon = { PlayerIcon(R.drawable.ic_list_video, null) },
                            enabled = canUseActiveQueue,
                            onClick = onAppendToActiveQueue,
                        )
                        DropdownMenuItem(
                            text = { Text("Add to a queue") },
                            leadingIcon = { PlayerIcon(R.drawable.ic_list_music, null) },
                            enabled = canAddToQueue,
                            onClick = onQueue,
                        )
                        DropdownMenuItem(
                            text = { Text("Add/remove from playlists") },
                            leadingIcon = { PlayerIcon(R.drawable.ic_list_plus, null) },
                            onClick = onPlaylist,
                        )
                    }
                }
                Box {
                    TextButton(onClick = { onAdvancedExpanded(true) }) {
                        SelectionActionLabel("▣", "Advanced select")
                    }
                    DropdownMenu(expanded = advancedExpanded, onDismissRequest = { onAdvancedExpanded(false) }) {
                        DropdownMenuItem(text = { Text("Select all from this list") }, onClick = {
                            onAdvancedExpanded(false); onSelectAll()
                        })
                        DropdownMenuItem(text = { Text("Deselect all from this list") }, onClick = {
                            onAdvancedExpanded(false); onDeselectAll()
                        })
                        DropdownMenuItem(
                            text = { Text("Select songs in-between first and last selected songs") },
                            enabled = rangeAvailable,
                            onClick = { onAdvancedExpanded(false); onSelectBetween() },
                        )
                        DropdownMenuItem(text = { Text("Invert selection") }, onClick = {
                            onAdvancedExpanded(false); onInvert()
                        })
                    }
                }
                TextButton(onClick = onCancel) { SelectionActionLabel("⊗", "Cancel") }
            }
        }
    }
}

@Composable
private fun SelectionActionLabel(glyph: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        PlayerIcon(when(glyph) { "⋮" -> R.drawable.ic_ellipsis; "⊗" -> R.drawable.ic_x; else -> R.drawable.ic_list }, null)
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SearchBar(query: String, onQueryChange: (String) -> Unit, onClear: () -> Unit) {
    val focusManager = LocalFocusManager.current
    val keyboardVisible = WindowInsets.isImeVisible
    var keyboardWasVisible by remember { mutableStateOf(keyboardVisible) }
    var isFocused by remember { mutableStateOf(false) }

    LaunchedEffect(keyboardVisible) {
        if (keyboardWasVisible && !keyboardVisible && isFocused) {
            focusManager.clearFocus()
        }
        keyboardWasVisible = keyboardVisible
    }

    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)
            .onFocusChanged { isFocused = it.isFocused },
        placeholder = { Text("Search in this list…") },
        leadingIcon = { PlayerIcon(R.drawable.ic_search, "Search") },
        trailingIcon = { if (query.isNotEmpty()) PlayerButton(R.drawable.ic_x, "Clear search", action = onClear) },
        singleLine = true,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(
    state: LibraryBrowserState,
    actions: LibraryBrowserActions,
    playerRepository: PlayerRepository?,
    onOpenListeningStats: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(.92f).fillMaxHeight(.86f),
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 8.dp,
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, top = 16.dp, end = 20.dp, bottom = 24.dp),
            ) {
                item {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        TextButton(onClick = onDismiss) { PlayerIcon(R.drawable.ic_x, "Close") }
                    }
                    Surface(
                        onClick = onOpenListeningStats,
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 18.dp),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Listening stats",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                Text(
                                    "Monthly & yearly Wrapped, top 5, and skip counter",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                                )
                            }
                            PlayerIcon(
                                R.drawable.ic_chevron_down,
                                null,
                                Modifier.size(20.dp).rotate(-90f),
                            )
                        }
                    }
                    Text("Music folders", style = MaterialTheme.typography.titleMedium)
                }
                items(state.availableFolderRoots, key = { it }) { folder ->
                    Row(
                        Modifier.fillMaxWidth().combinedClickable(
                            onClick = { actions.setFolderIncluded(folder, folder !in state.includedFolderRoots) },
                            onLongClick = {},
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = folder in state.includedFolderRoots,
                            onCheckedChange = { actions.setFolderIncluded(folder, it) },
                        )
                        Text("$folder/")
                    }
                }
                item {
                    OutlinedButton(onClick = actions.refreshLibrary, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Rescan library & playlists")
                    }
                    Text("Songs are saved on this device for faster startup. Rescan after syncing music with your PC. Playlists are read when the app opens.", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(18.dp))
                    Text("Playlist folder", style = MaterialTheme.typography.titleMedium)
                    Text(
                        when (val grant = state.grant) {
                            PlaylistTreeGrantState.NotConfigured -> "Not selected"
                            is PlaylistTreeGrantState.Valid -> grant.treeUri.lastPathSegment ?: grant.treeUri.toString()
                            is PlaylistTreeGrantState.Invalid -> "Access lost: ${grant.reason}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(onClick = actions.selectPlaylistFolder, modifier = Modifier.fillMaxWidth()) {
                        Text(if (state.grant is PlaylistTreeGrantState.NotConfigured) "Choose playlist folder" else "Change playlist folder")
                    }
                    OutlinedButton(onClick = actions.refreshPlaylists, modifier = Modifier.fillMaxWidth()) {
                        Text("Rescan playlists")
                    }
                    if (state.blockingOperations.isNotEmpty()) {
                        Spacer(Modifier.height(18.dp))
                        PlaylistRecoverySection(state, actions)
                    }
                    if (state.recentOperations.isNotEmpty()) {
                        Spacer(Modifier.height(18.dp))
                        PlaylistHistoryUndoSection(state, actions)
                    }
                    Spacer(Modifier.height(18.dp))
                    ReplayGainSettingsContent()
                    Spacer(Modifier.height(18.dp))
                    EqualizerSettingsContent()
                    Spacer(Modifier.height(18.dp))
                    AppearanceSettingsContent()
                    Spacer(Modifier.height(18.dp))
                    LocalStateBackupContent(
                        playerRepository = playerRepository,
                        onRestored = { actions.refreshLibrary() },
                    )
                    Spacer(Modifier.height(18.dp))
                    HeadsetSettingsContent()
                    AudioRecoveryControl()
                }
            }
        }
    }
}

@Composable
private fun MembershipEditor(
    state: LibraryBrowserState,
    tracks: List<LibraryTrack>,
    actions: LibraryBrowserActions,
    submitted: Boolean,
    onSubmit: () -> Unit,
    onBack: () -> Unit,
) {
    val writing = submitted && state.mutation is BrowserMutationState.Working
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedUris by rememberSaveable { mutableStateOf(listOf<String>()) }
    val selectedUriSet = remember(selectedUris) { selectedUris.toHashSet() }
    var showCreate by rememberSaveable { mutableStateOf(false) }
    val trackIds = remember(tracks) { tracks.mapTo(linkedSetOf(), LibraryTrack::stableId) }
    val allMemberships = remember(state.playlistScan.playlists, trackIds) {
        PlaylistLibraryScanner.memberships(state.playlistScan.playlists, trackIds)
    }
    val memberships = remember(allMemberships, query, tab) {
        allMemberships
            .filter { query.isBlank() || LibrarySearch.matches(it.snapshot.document.displayName, query) }
            .filter { tab == 0 || it.containsAny }
            .sortedWith(
                compareByDescending<io.github.shmemcat.shmemplay.playlists.SelectionMembership> { it.containsAll }
                    .thenByDescending { it.containsAny }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.snapshot.document.displayName },
            )
    }
    Scaffold(
        topBar = {
            Surface(tonalElevation = 2.dp) {
                Row(
                    Modifier.fillMaxWidth().height(60.dp).padding(end = 34.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BackChevronButton(onClick = onBack, enabled = !submitted)
                        Text("Playlists", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    }
                    Text("${tracks.size} selected", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
            PrimaryTabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, enabled = !submitted, onClick = { tab = 0 }, text = { Text("Add") })
                Tab(selected = tab == 1, enabled = !submitted, onClick = { tab = 1 }, text = { Text("Remove") })
            }
            OutlinedTextField(
                enabled = !submitted,
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                label = { Text("Search playlists") },
                singleLine = true,
            )
            LazyColumn(Modifier.weight(1f)) {
                items(memberships, key = { it.snapshot.document.uri.toString() }) { membership ->
                    val key = membership.snapshot.document.uri.toString()
                    val isChecked = key in selectedUriSet
                    Row(
                        Modifier.fillMaxWidth().height(48.dp).combinedClickable(enabled = !submitted,
                            onClick = {
                                selectedUris = if (isChecked) selectedUris - key else selectedUris + key
                            },
                            onLongClick = {},
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            enabled = !submitted,
                            checked = isChecked,
                            onCheckedChange = {
                                selectedUris = if (it) (selectedUris + key).distinct() else selectedUris - key
                            },
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                membership.snapshot.document.displayName,
                                fontWeight = if (membership.containsAll) FontWeight.Bold else FontWeight.Normal,
                                color = if (membership.containsAll) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (membership.containsAny) {
                                Text(
                                    "${membership.presentCount}/${membership.selectedCount} selected songs present" +
                                        if (membership.occurrenceCount > membership.presentCount) " · ${membership.occurrenceCount} entries" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
                if (memberships.isEmpty()) item { Text("No playlists match this view.") }
                if (tab == 0) item {
                    TextButton(enabled = !submitted, onClick = { showCreate = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("＋ Create new playlist")
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = { selectedUris = emptyList() },
                    enabled = selectedUris.isNotEmpty() && !submitted,
                    modifier = Modifier.weight(1f),
                ) { Text("Clear") }
                Button(
                    onClick = {
                        val documents = state.playlistScan.playlists.map(PlaylistSnapshot::document)
                            .filter { it.uri.toString() in selectedUris }
                        onSubmit()
                        actions.applyMembership(
                            if (tab == 0) BatchAction.ADD_ONE else BatchAction.REMOVE_ALL,
                            documents,
                            tracks,
                        )
                    },
                    enabled = selectedUris.isNotEmpty() && !state.busy && !submitted,
                    modifier = Modifier.weight(1f),
                ) { if (writing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else Text("${if (tab == 0) "Add to" else "Remove from"} ${selectedUris.size}") }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    if (showCreate) NameDialog(
        title = "Create new playlist",
        initialName = "",
        confirmLabel = "Create",
        supportingText = "The new playlist will contain ${tracks.size} selected song${if (tracks.size == 1) "" else "s"}.",
        onDismiss = { showCreate = false },
        onConfirm = {
            onSubmit()
            actions.createPlaylist(it, tracks)
            showCreate = false
        },
    )
}

@Composable
private fun PlaylistRecoverySection(
    state: LibraryBrowserState,
    actions: LibraryBrowserActions,
) {
    var confirmRestoreId by remember { mutableStateOf<String?>(null) }
    Text(
        "Playlist recovery required",
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.error,
    )
    Text(
        "New playlist writes are blocked until interrupted operations are resolved.",
        style = MaterialTheme.typography.bodySmall,
    )
    OutlinedButton(
        onClick = actions.retryRecovery,
        enabled = !state.busy,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    ) {
        Text("Retry safe recovery")
    }
    state.blockingOperations.forEach { op ->
        val targetNames = op.targets.joinToString(", ") { it.displayName }
        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            shape = RoundedCornerShape(10.dp),
            tonalElevation = 2.dp,
        ) {
            Column(Modifier.padding(10.dp)) {
                Text(
                    "Operation ${op.operationId.take(8)} (${op.state.name})",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                if (targetNames.isNotBlank()) {
                    Text(targetNames, style = MaterialTheme.typography.bodySmall)
                }
                op.errorCode?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                TextButton(
                    onClick = { confirmRestoreId = op.operationId },
                    enabled = !state.busy,
                ) {
                    Text("Restore saved backup")
                }
            }
        }
    }
    confirmRestoreId?.let { opId ->
        AlertDialog(
            onDismissRequest = { confirmRestoreId = null },
            title = { Text("Restore saved playlist backup?") },
            text = {
                Text("This overwrites the affected playlist file(s) with the exact backup taken before operation ${opId.take(8)}. Any external edits made after the crash will be replaced.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRestoreId = null
                    actions.forceRestoreBlockedOperation(opId)
                }) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestoreId = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun PlaylistHistoryUndoSection(
    state: LibraryBrowserState,
    actions: LibraryBrowserActions,
) {
    Text("Recent playlist edits", style = MaterialTheme.typography.titleMedium)
    state.recentOperations.take(5).forEach { op ->
        val summary = op.targets.joinToString(", ") { it.displayName }
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${op.action} · ${op.targets.size} playlist${if (op.targets.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(
                onClick = { actions.undoOperation(op.operationId) },
                enabled = !state.busy && state.blockingOperations.isEmpty(),
            ) {
                Text("Undo")
            }
        }
    }
}

@Composable
private fun PlayerStartupRecovery(
    message: String,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Playback unavailable", style = MaterialTheme.typography.titleLarge)
        Text(message, modifier = Modifier.padding(top = 8.dp))
        Button(onClick = onAction, modifier = Modifier.padding(top = 16.dp)) {
            Text(actionLabel)
        }
    }
}

@Composable
internal fun NameDialog(
    title: String,
    initialName: String,
    confirmLabel: String,
    supportingText: String?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by rememberSaveable(title, initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                supportingText?.let { Text(it); Spacer(Modifier.height(8.dp)) }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Playlist name") },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }, enabled = name.isNotBlank()) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun MutationDialogs(state: LibraryBrowserState, actions: LibraryBrowserActions, suppressSuccess: Boolean = false) {
    when (val mutation = state.mutation) {
        is BrowserMutationState.ReconfirmationRequired -> AlertDialog(
            onDismissRequest = actions.clearMutationMessage,
            title = { Text("Playlist changed") },
            text = { Text("The playlist changed while it was being checked. Review and confirm the updated operation.") },
            confirmButton = { TextButton(onClick = actions.confirmMutation) { Text("Confirm updated operation") } },
            dismissButton = { TextButton(onClick = actions.clearMutationMessage) { Text("Cancel") } },
        )
        is BrowserMutationState.Result -> if (!suppressSuccess) AlertDialog(
            onDismissRequest = actions.clearMutationMessage,
            title = { Text("Done") },
            text = { Text(mutation.message) },
            confirmButton = { TextButton(onClick = actions.clearMutationMessage) { Text("OK") } },
        )
        is BrowserMutationState.Error -> AlertDialog(
            onDismissRequest = actions.clearMutationMessage,
            title = { Text("Could not update playlist") },
            text = { Text(mutation.message) },
            confirmButton = { TextButton(onClick = actions.clearMutationMessage) { Text("OK") } },
        )
        else -> Unit
    }
}

@Composable private fun PermissionRequired(onRequest: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Audio access required", style = MaterialTheme.typography.titleLarge)
        Text("Allow access so shmemplay can browse music stored on this phone.")
        Button(onClick = onRequest, modifier = Modifier.padding(top = 12.dp)) { Text("Allow audio access") }
    }
}

@Composable private fun Loading(message: String) {
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) { CircularProgressIndicator(); Text(message, modifier = Modifier.padding(top = 10.dp)) }
}

@Composable private fun EmptyMessage(message: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) { Text(message) }
}


private fun detailTitle(detail: BrowserDetail?, state: LibraryBrowserState): String? = when (detail?.kind) {
    DetailKind.PLAYLIST -> state.browserPlaylists
        .firstOrNull { it.document.uri.toString() == detail.key }
        ?.document?.displayName?.substringBeforeLast('.')
    DetailKind.ALBUM, DetailKind.ARTIST, DetailKind.GENRE -> detail.key
    null -> null
}

private fun formatDuration(durationMs: Long): String {
    val totalSeconds = durationMs.coerceAtLeast(0L) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%d:%02d".format(minutes, seconds)
}

internal object ArtworkLoader {
    private data class CachedArtwork(
        val bitmap: Bitmap,
        val requestedWidth: Int,
        val requestedHeight: Int,
    )

    private val cache = object : LruCache<String, CachedArtwork>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: CachedArtwork) = value.bitmap.allocationByteCount
    }
    private val failed = LruCache<String, Long>(256)
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()
    private val trimRegistered = AtomicBoolean(false)

    private fun keyFor(track: LibraryTrack): String =
        track.albumId?.let { "${track.identity.volumeName}:album:$it" } ?: track.stableId

    fun peek(track: LibraryTrack, requestedSize: Size?): Bitmap? {
        val cached = cache.get(keyFor(track)) ?: return null
        if (requestedSize == null) return cached.bitmap
        val w = requestedSize.width.coerceAtLeast(1)
        val h = requestedSize.height.coerceAtLeast(1)
        return if (cached.requestedWidth >= w && cached.requestedHeight >= h) cached.bitmap else null
    }

    private fun ensureMemoryTrimRegistered(context: Context) {
        if (!trimRegistered.compareAndSet(false, true)) return
        context.applicationContext.registerComponentCallbacks(
            object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: Configuration) = Unit
                @Deprecated("Deprecated in Java")
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onLowMemory() {
                    cache.evictAll()
                    failed.evictAll()
                }
                override fun onTrimMemory(level: Int) {
                    if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                        cache.evictAll()
                    }
                }
            },
        )
    }

    suspend fun load(context: Context, track: LibraryTrack, requestedSize: Size): Bitmap? {
        ensureMemoryTrimRegistered(context)
        val cacheKey = keyFor(track)
        val requestedWidth = requestedSize.width.coerceAtLeast(1)
        val requestedHeight = requestedSize.height.coerceAtLeast(1)
        cache.get(cacheKey)?.let { cached ->
            if (cached.requestedWidth >= requestedWidth && cached.requestedHeight >= requestedHeight) {
                return cached.bitmap
            }
        }
        failed.get(cacheKey)?.let { if (android.os.SystemClock.elapsedRealtime() - it < 60000) return null }
        val requestKey = "$cacheKey@${requestedWidth}x$requestedHeight"
        val created = CompletableDeferred<Bitmap?>()
        val existing = inFlight.putIfAbsent(requestKey, created)
        if (existing != null) return existing.await()
        return try {
            val bitmap = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.loadThumbnail(
                        track.contentUri,
                        Size(requestedWidth, requestedHeight),
                        null,
                    )
                } else {
                    MediaMetadataRetriever().run {
                        try {
                            setDataSource(context, track.contentUri)
                            embeddedPicture?.let { bytes ->
                                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                                val sample = artworkSampleSize(
                                    bounds.outWidth,
                                    bounds.outHeight,
                                    requestedWidth,
                                    requestedHeight,
                                )
                                android.graphics.BitmapFactory.decodeByteArray(
                                    bytes,
                                    0,
                                    bytes.size,
                                    android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
                                )
                            }
                        } finally {
                            release()
                        }
                    }
                }
            }.getOrNull()
            if (bitmap != null) {
                cache.put(cacheKey, CachedArtwork(bitmap, requestedWidth, requestedHeight))
            } else {
                failed.put(cacheKey, android.os.SystemClock.elapsedRealtime())
            }
            created.complete(bitmap)
            bitmap
        } finally {
            inFlight.remove(requestKey, created)
            if (!created.isCompleted) created.complete(null)
        }
    }
}

internal fun artworkSampleSize(
    sourceWidth: Int,
    sourceHeight: Int,
    requestedWidth: Int,
    requestedHeight: Int,
): Int {
    if (sourceWidth <= 0 || sourceHeight <= 0 || requestedWidth <= 0 || requestedHeight <= 0) return 1
    var sample = 1
    while (
        sourceWidth / (sample * 2) >= requestedWidth &&
        sourceHeight / (sample * 2) >= requestedHeight
    ) {
        sample *= 2
    }
    return sample
}

private fun sectionIcon(section: BrowserSection): Int = when(section) {
    BrowserSection.QUEUES -> R.drawable.ic_list_music
    BrowserSection.NOW_PLAYING -> R.drawable.ic_circle_play
    BrowserSection.SONGS -> R.drawable.ic_music_2
    BrowserSection.ALBUMS -> R.drawable.ic_disc_3
    BrowserSection.ARTISTS -> R.drawable.ic_user_round
    BrowserSection.GENRES -> R.drawable.ic_tags
    BrowserSection.PLAYLISTS -> R.drawable.ic_list_video
}
