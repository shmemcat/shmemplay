package io.github.shmemcat.shmemplay.ui

import android.util.Size
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import io.github.shmemcat.shmemplay.R
import io.github.shmemcat.shmemplay.player.AppearanceSettings
import io.github.shmemcat.shmemplay.player.ListeningStatsRepository
import io.github.shmemcat.shmemplay.player.MusicQueue
import io.github.shmemcat.shmemplay.player.PlayerRepository
import io.github.shmemcat.shmemplay.player.PlayerUiState
import io.github.shmemcat.shmemplay.player.QueueEnd
import io.github.shmemcat.shmemplay.player.QueueTrack
import io.github.shmemcat.shmemplay.player.ShuffleMode
import io.github.shmemcat.shmemplay.player.ShuffleStrategies
import io.github.shmemcat.shmemplay.player.SongEnd
import io.github.shmemcat.shmemplay.player.toLibraryTrack
import io.github.shmemcat.shmemplay.tracks.LibraryTrack

internal data class SongPlaybackActions(
    val repository: PlayerRepository,
    val queueName: String = "New queue",
    val navigate: (String, String) -> Unit = { _, _ -> },
    val play: (LibraryTrack) -> Unit,
)

internal val LocalSongPlayback = staticCompositionLocalOf<SongPlaybackActions?> { null }

@Composable
internal fun PlayerIcon(id: Int, label: String?, modifier: Modifier = Modifier) {
    Icon(painterResource(id), label, if (modifier === Modifier) Modifier.size(25.dp) else modifier)
}

@Composable
internal fun PlayerButton(icon: Int, label: String, enabled: Boolean = true, action: () -> Unit) {
    IconButton(onClick = action, enabled = enabled) { PlayerIcon(icon, label) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NowPlayingScreen(
    state: PlayerUiState,
    repository: PlayerRepository,
    onPlaylist: (LibraryTrack) -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val q = state.book.active
    val current = q?.current
    var options by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }
    var policy by remember { mutableStateOf(false) }
    var shuffleMenuExpanded by remember { mutableStateOf(false) }
    val appearanceStore = remember(appContext) { AppearanceSettings(appContext) }
    var tintEnabled by remember(appearanceStore) { mutableStateOf(appearanceStore.load().tintNowPlayingFromArtwork) }
    DisposableEffect(appearanceStore) {
        val unregister = appearanceStore.observe { prefs -> tintEnabled = prefs.tintNowPlayingFromArtwork }
        onDispose(unregister)
    }
    val playTotals by remember(appContext) {
        runCatching { ListeningStatsRepository.get(appContext).observeAllTimePlayTotals() }.getOrNull()
    }?.collectAsState(initial = emptyMap()) ?: remember { mutableStateOf(emptyMap<String, Int>()) }
    if (q == null || current == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                "Choose a song from your library to start a queue.",
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(24.dp),
            )
        }
        return
    }
    val track = remember(current) { current.toLibraryTrack() }
    val extractedTint by produceState<Color?>(null, tintEnabled, track.stableId, track.albumId) {
        if (!tintEnabled) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val bitmap = ArtworkLoader.load(context, track, Size(96, 96)) ?: return@withContext null
            val cacheKey = track.albumId?.let { "album:$it" } ?: track.stableId
            withContext(Dispatchers.Default) {
                ArtworkTintExtractor.extractTintColor(cacheKey, bitmap)
            }
        }
    }
    val isDark = isSystemInDarkTheme()
    val targetTopTint = if (tintEnabled && extractedTint != null) {
        extractedTint!!.copy(alpha = if (isDark) 0.18f else 0.12f)
    } else {
        Color.Transparent
    }
    val targetBottomTint = if (tintEnabled && extractedTint != null) {
        extractedTint!!.copy(alpha = if (isDark) 0.04f else 0.02f)
    } else {
        Color.Transparent
    }
    val animatedTopTint by animateColorAsState(targetValue = targetTopTint, animationSpec = tween(450), label = "nowPlayingTopTint")
    val animatedBottomTint by animateColorAsState(targetValue = targetBottomTint, animationSpec = tween(450), label = "nowPlayingBottomTint")
    val surfaceBackgroundModifier = if (tintEnabled) {
        Modifier.background(Brush.verticalGradient(listOf(animatedTopTint, animatedBottomTint)))
    } else {
        Modifier
    }
    BoxWithConstraints(Modifier.fillMaxSize().then(surfaceBackgroundModifier).padding(horizontal = 16.dp)) {
        val compact = maxWidth > maxHeight
        val compactArtSize = minOf(maxHeight, maxWidth * .32f) * .94f
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            if (compact) {
                AlbumArtwork(track, false, Modifier.size(compactArtSize))
                Spacer(Modifier.width(16.dp))
            }
            Column(
                Modifier.weight(1f).fillMaxHeight(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = if (compact) Arrangement.Center else Arrangement.Top,
            ) {
                if (!compact) {
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        val artSize = minOf(maxWidth, maxHeight).coerceAtLeast(0.dp) * .94f
                        if (artSize > 0.dp) AlbumArtwork(track, false, Modifier.size(artSize))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    current.title,
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (compact) "${current.artist} · ${current.album}" else current.artist,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!compact) {
                    Text(
                        current.album,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(if (compact) 6.dp else 12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    PlayerButton(R.drawable.ic_info, "Song info") { info = true }
                    PlayerButton(R.drawable.ic_list_plus, "Add/remove from playlists") { onPlaylist(track) }
                    PlayerButton(R.drawable.ic_ellipsis, "Song options") { options = true }
                    PlayerButton(R.drawable.ic_repeat, "Song and queue end behavior") { policy = true }
                    val canAlbumShuffleQueue = remember(q.entries) { ShuffleStrategies.canAlbumShuffle(q.entries) }
                    val canSmartShuffleQueue = q.entries.size >= 2
                    Box {
                        IconButton(onClick = { shuffleMenuExpanded = true }) {
                            Icon(
                                painterResource(R.drawable.ic_shuffle),
                                if (q.policy.shuffle) "Shuffle options (on)" else "Shuffle options",
                                Modifier.size(25.dp),
                                tint = if (q.policy.shuffle) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        DropdownMenu(
                            expanded = shuffleMenuExpanded,
                            onDismissRequest = { shuffleMenuExpanded = false },
                        ) {
                            if (q.policy.shuffle) {
                                DropdownMenuItem(
                                    text = { Text("Turn shuffle off") },
                                    onClick = {
                                        shuffleMenuExpanded = false
                                        repository.unshuffle(q.id)
                                        Toast.makeText(context, "Shuffle off", Toast.LENGTH_SHORT).show()
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(if (q.policy.shuffle) "Reshuffle" else "Shuffle") },
                                onClick = {
                                    shuffleMenuExpanded = false
                                    repository.shuffleWithMode(q.id, ShuffleMode.STANDARD)
                                    Toast.makeText(context, "Shuffle on", Toast.LENGTH_SHORT).show()
                                },
                            )
                            if (canAlbumShuffleQueue) {
                                DropdownMenuItem(
                                    text = { Text("Shuffle albums") },
                                    onClick = {
                                        shuffleMenuExpanded = false
                                        repository.shuffleWithMode(q.id, ShuffleMode.ALBUM)
                                        Toast.makeText(context, "Album shuffle on", Toast.LENGTH_SHORT).show()
                                    },
                                )
                            }
                            if (canSmartShuffleQueue) {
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
                                    onClick = {
                                        shuffleMenuExpanded = false
                                        repository.shuffleWithMode(q.id, ShuffleMode.SMART, playTotals)
                                        Toast.makeText(context, "Smart shuffle on", Toast.LENGTH_SHORT).show()
                                    },
                                )
                            }
                        }
                    }
                }
                NowPlayingPositionSlider(
                    repository = repository,
                    trackId = current.id,
                    durationMs = current.durationMs,
                )
                Row(
                    Modifier.fillMaxWidth().height(64.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PlayerButton(R.drawable.ic_skip_back, "Previous or restart") { repository.previous() }
                    PlayerButton(R.drawable.ic_rewind, "Rewind 10 seconds") { repository.seekBy(-10_000L) }
                    FilledIconButton(onClick = repository::playPause, modifier = Modifier.size(52.dp)) {
                        PlayerIcon(
                            if (state.playing) R.drawable.ic_pause else R.drawable.ic_play,
                            if (state.playing) "Pause" else "Play",
                            Modifier.size(32.dp),
                        )
                    }
                    PlayerButton(R.drawable.ic_fast_forward, "Forward 10 seconds") { repository.seekBy(10_000L) }
                    PlayerButton(R.drawable.ic_skip_forward, "Next") { repository.next() }
                }
                Spacer(Modifier.height(if (compact) 4.dp else 8.dp))
            }
        }
    }
    if (info) SongInfoDialog(track, repository, verifyIdentityBeforeMutation = true) { info = false }
    if (options) SongOptionsDialog(track, repository, q.id, onPlaylist, verifyIdentityBeforeMutation = true) { options = false }
    if (policy) QueuePolicyDialog(q, repository) { policy = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NowPlayingPositionSlider(
    repository: PlayerRepository,
    trackId: String,
    durationMs: Long,
) {
    val livePositionMs by repository.positionMs.collectAsState()
    var seeking by remember(trackId) { mutableStateOf<Float?>(null) }
    val duration = durationMs.coerceAtLeast(1L)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(playerTime(seeking?.toLong() ?: livePositionMs), style = MaterialTheme.typography.labelSmall)
        Slider(
            value = seeking ?: livePositionMs.coerceIn(0L, duration).toFloat(),
            onValueChange = { seeking = it },
            onValueChangeFinished = {
                seeking?.let { repository.seek(it.toLong()) }
                seeking = null
            },
            valueRange = 0f..duration.toFloat(),
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            thumb = { Box(Modifier.size(16.dp).background(MaterialTheme.colorScheme.primary, CircleShape)) },
            track = { slider ->
                SliderDefaults.Track(slider, Modifier.height(4.dp), thumbTrackGapSize = 0.dp, drawStopIndicator = null)
            },
        )
        Text(playerTime(duration), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
internal fun QueuesScreen(
    state: PlayerUiState,
    repository: PlayerRepository,
    onPlaylist: (LibraryTrack) -> Unit,
    save: (String, List<LibraryTrack>) -> Unit,
    query: String,
    rows: List<QueueTrack>,
    loading: Boolean,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onSelect: (String) -> Unit,
) {
    val q = state.book.viewed
    var picker by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf<QueueTrack?>(null) }
    var saving by remember { mutableStateOf(false) }
    var policy by remember { mutableStateOf(false) }
    var sorting by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val drag = remember(q?.id, query) { QueueDragState() }
    var pendingOrder by remember(q?.id, query) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(rows, state.error) { pendingOrder = null }
    val displayedRows = remember(rows, pendingOrder) {
        pendingOrder?.let { order ->
            val byId = rows.associateBy { it.id }
            order.mapNotNull(byId::get)
        } ?: rows
    }
    val rowIds = remember(displayedRows) { displayedRows.map { it.id } }
    var initialScrollPending by remember(q?.id) { mutableStateOf(true) }
    var lastQuery by remember(q?.id) { mutableStateOf(query) }
    LaunchedEffect(q?.id, query, rows, loading) {
        if (q == null) return@LaunchedEffect
        if (query != lastQuery) {
            lastQuery = query
            initialScrollPending = false
            listState.scrollToItem(0)
        } else if (initialScrollPending && !loading) {
            listState.scrollToItem(rows.indexOfFirst { it.id == q.currentId }.coerceAtLeast(0))
            initialScrollPending = false
        }
    }
    if (q == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                "Your queues will appear here when you play a song.",
                modifier = Modifier.padding(24.dp),
                textAlign = TextAlign.Center,
            )
        }
        return
    }
    val currentIndex = remember(q.entries, q.currentId) { q.entries.indexOfFirst { it.id == q.currentId } }
    val totalDurationMs = remember(q.entries) { q.entries.sumOf { it.durationMs } }
    val playedIds = remember(q.entries, q.currentId) { entriesBeforeCurrent(q) }
    Column(Modifier.fillMaxSize().padding(top = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { picker = true }, modifier = Modifier.weight(1f)) {
                Text(q.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                PlayerIcon(R.drawable.ic_chevron_down, "Choose queue")
            }
            PlayerButton(R.drawable.ic_trash_2, "Delete queue") { repository.delete(q.id) }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            PlayerButton(R.drawable.ic_play, "Resume this queue", q.entries.isNotEmpty()) { repository.resume(q.id) }
            Box {
                PlayerButton(R.drawable.ic_arrow_down_wide_narrow, "Sort queue") { sorting = true }
                DropdownMenu(sorting, { sorting = false }) {
                    listOf("Title", "Artist", "Album", "Duration", "Reverse").forEach { key ->
                        DropdownMenuItem(text = { Text(key) }, onClick = { repository.sort(q.id, key); sorting = false })
                    }
                }
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("${currentIndex + 1} / ${q.entries.size}", style = MaterialTheme.typography.bodySmall)
                Text(playerTime(totalDurationMs), style = MaterialTheme.typography.bodySmall)
            }
            PlayerButton(R.drawable.ic_save, "Save queue as playlist") { saving = true }
            PlayerButton(R.drawable.ic_repeat, "Queue settings") { policy = true }
        }
        HorizontalDivider()
        Box(Modifier.weight(1f)) {
            FastScrollableLazyColumn(listState, displayedRows.size, null, true) {
                itemsIndexed(displayedRows, key = { _, entry -> entry.id }) { index, entry ->
                    val marked = entry.id == q.currentId
                    val inactive = q.id != state.book.activeId
                    val textColor = if (inactive) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .55f) else MaterialTheme.colorScheme.onSurface
                    val fontStyle = if (entry.id in playedIds) FontStyle.Italic else FontStyle.Normal
                    val rowTrack = remember(entry) { entry.toLibraryTrack() }
                    Row(
                        Modifier
                            .draggedRow(index, entry.id, drag, 56.dp)
                            .fillMaxWidth()
                            .height(56.dp)
                            .background(
                                if (marked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = if (inactive) .35f else .8f)
                                else MaterialTheme.colorScheme.surface,
                            )
                            .combinedClickable(
                                onClick = {
                                    when {
                                        selected.isNotEmpty() -> onToggle(entry.id)
                                        entry.unavailable -> repository.verifyAndResume(q.id, entry.id)
                                        query.isNotBlank() -> {
                                            val playable = rows.filterNot(QueueTrack::unavailable)
                                            if (playable.isNotEmpty()) {
                                                repository.createSnapshot("Search - ${query.trim()}", playable, entry.id)
                                            }
                                        }
                                        else -> repository.resume(q.id, entry.id)
                                    }
                                },
                                onLongClick = { onSelect(entry.id) },
                            )
                            .padding(end = 10.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QueueDragHandle(
                            id = entry.id,
                            order = rowIds,
                            drag = drag,
                            height = 56.dp,
                            enabled = query.isBlank(),
                            index = index,
                        ) { order ->
                            pendingOrder = order
                            repository.reorder(q.id, order)
                        }
                        AlbumArtwork(rowTrack, entry.id in selected, Modifier.size(44.dp).alpha(if (inactive) .45f else 1f))
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Text(
                                entry.title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontStyle = fontStyle,
                                color = if (marked && !inactive) MaterialTheme.colorScheme.primary else textColor,
                            )
                            val detail = if (entry.unavailable) {
                                "Unavailable · " + entry.filename
                            } else {
                                (if (q.stopAfterId == entry.id) "Stop after · " else "") + entry.artist + " · " + entry.album
                            }
                            Text(
                                detail,
                                style = MaterialTheme.typography.bodySmall,
                                fontStyle = fontStyle,
                                color = textColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(playerTime(entry.durationMs), style = MaterialTheme.typography.bodySmall, fontStyle = fontStyle, color = textColor)
                        CompositionLocalProvider(LocalContentColor provides textColor) {
                            PlayerButton(R.drawable.ic_ellipsis, "Options for " + entry.title) { options = entry }
                        }
                    }
                }
            }
            if (rows.isEmpty()) Text("No songs match this queue search.", Modifier.padding(16.dp))
        }
    }
    if (picker) QueuePicker(state, repository) { picker = false }
    options?.let { entry ->
        SongOptionsDialog(
            track = entry.toLibraryTrack(),
            repository = repository,
            queueId = q.id,
            onPlaylist = onPlaylist,
            verifyIdentityBeforeMutation = true,
        ) { options = null }
    }
    if (policy) QueuePolicyDialog(q, repository) { policy = false }
    if (saving) {
        NameDialog(
            "Save queue as playlist",
            q.name,
            "Save",
            "Creates an M3U snapshot in your playlist folder.",
            { saving = false },
        ) {
            save(it, q.entries.map { entry -> entry.toLibraryTrack() })
            saving = false
        }
    }
}

@Composable
private fun QueuePicker(state: PlayerUiState, repository: PlayerRepository, onDismiss: () -> Unit) {
    var rename by remember { mutableStateOf<MusicQueue?>(null) }
    val drag = remember { QueueDragState() }
    var pendingOrder by remember { mutableStateOf<List<String>?>(null) }
    val sourceOrder = remember(state.book.queues) { state.book.queues.map { it.id } }
    LaunchedEffect(sourceOrder, state.error) { pendingOrder = null }
    val order = pendingOrder ?: sourceOrder
    val queues = remember(order, state.book.queues) {
        val byId = state.book.queues.associateBy { it.id }
        order.mapNotNull(byId::get)
    }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().heightIn(max = 500.dp).padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text("Queues", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(8.dp))
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    itemsIndexed(queues, key = { _, q -> q.id }) { index, q ->
                        Row(
                            Modifier
                                .draggedRow(index, q.id, drag, 64.dp)
                                .fillMaxWidth()
                                .height(64.dp)
                                .background(MaterialTheme.colorScheme.surface)
                                .combinedClickable(
                                    onClick = { repository.view(q.id); onDismiss() },
                                    onLongClick = { rename = q },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            QueueDragHandle(
                                id = q.id,
                                order = order,
                                drag = drag,
                                height = 64.dp,
                                index = index,
                            ) { next ->
                                pendingOrder = next
                                repository.reorderQueues(next)
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    q.name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (q.id == state.book.viewedId) FontWeight.Bold else FontWeight.Normal,
                                )
                                Text(
                                    if (q.id == state.book.activeId) "Active · ${q.entries.size} songs" else "${q.entries.size} songs",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            PlayerButton(R.drawable.ic_pencil, "Rename ${q.name}") { rename = q }
                            PlayerButton(R.drawable.ic_trash_2, "Remove ${q.name}") { repository.delete(q.id) }
                        }
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("Done") }
            }
        }
    }
    rename?.let { q ->
        NameDialog("Rename queue", q.name, "Rename", null, { rename = null }) {
            repository.rename(q.id, it)
            rename = null
        }
    }
}

@Composable
internal fun AddToQueueDialog(tracks: List<LibraryTrack>, repository: PlayerRepository, onDismiss: () -> Unit) {
    val state by repository.state.collectAsState()
    val name = LocalSongPlayback.current?.queueName ?: "New queue"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to a queue") },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(state.book.queues, key = { it.id }) { q ->
                    MenuAction(q.name) { repository.insert(q.id, tracks); onDismiss() }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (tracks.isNotEmpty()) repository.createAdditional(tracks, name)
                onDismiss()
            }) { Text("Create new queue") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun QueuePolicyDialog(queue: MusicQueue, repository: PlayerRepository, onDismiss: () -> Unit) {
    var policy by remember(queue.id) { mutableStateOf(queue.policy) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Song and queue behavior") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("When a song ends", fontWeight = FontWeight.Bold)
                listOf(
                    SongEnd.STOP to "Stop there",
                    SongEnd.LOAD_AND_PAUSE to "Load next and pause",
                    SongEnd.PLAY_NEXT to "Play next song",
                    SongEnd.REPEAT to "Repeat this song",
                ).forEach { (value, label) ->
                    RadioOption(label, policy.songEnd == value) { policy = policy.copy(songEnd = value) }
                }
                HorizontalDivider()
                Text("When the queue ends", fontWeight = FontWeight.Bold)
                CheckOption("Reset to first; reshuffle if enabled", policy.resetAtEnd) {
                    policy = policy.copy(resetAtEnd = it)
                }
                listOf(
                    QueueEnd.STOP to "Stop there",
                    QueueEnd.NEXT_QUEUE to "Jump to next queue",
                    QueueEnd.REPEAT to "Repeat this queue",
                ).forEach { (value, label) ->
                    RadioOption(label, policy.queueEnd == value) { policy = policy.copy(queueEnd = value) }
                }
                if (policy.queueEnd == QueueEnd.NEXT_QUEUE) {
                    CheckOption("Resume destination's saved position", policy.resumeNext) {
                        policy = policy.copy(resumeNext = it)
                    }
                    CheckOption("Wrap last queue to first", policy.wrapQueues) {
                        policy = policy.copy(wrapQueues = it)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { repository.policy(queue.id, policy); onDismiss() }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

internal fun playerTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    else "%d:%02d".format(seconds / 60, seconds % 60)
}
