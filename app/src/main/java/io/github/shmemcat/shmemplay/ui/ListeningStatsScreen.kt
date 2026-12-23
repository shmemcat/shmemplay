package io.github.shmemcat.shmemplay.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.shmemcat.shmemplay.R
import io.github.shmemcat.shmemplay.persistence.TrackSkipStatEntity
import io.github.shmemcat.shmemplay.player.ListeningStatsCsv
import io.github.shmemcat.shmemplay.player.ListeningStatsRepository
import io.github.shmemcat.shmemplay.player.PlayerRepository
import io.github.shmemcat.shmemplay.player.RankedArtistStat
import io.github.shmemcat.shmemplay.player.RankedSongStat
import io.github.shmemcat.shmemplay.player.SkippedTrackCsvRow
import io.github.shmemcat.shmemplay.player.WrappedAggregator
import io.github.shmemcat.shmemplay.player.WrappedSummary
import io.github.shmemcat.shmemplay.player.listeningTrackKey
import io.github.shmemcat.shmemplay.playlists.PlaylistSnapshot
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class StatsPeriodMode(val label: String) {
    MONTH("Month"),
    YEAR("Year"),
    ALL_TIME("All time"),
}

private enum class SkipFilterMode(val label: String) {
    FIRST_HALF("First half (<50%)"),
    EARLY("Within 10s"),
}

@Composable
internal fun ListeningStatsScreen(
    tracks: List<LibraryTrack>,
    playlists: List<PlaylistSnapshot>,
    playerRepository: PlayerRepository?,
    onEditPlaylists: (LibraryTrack) -> Unit,
    onOpenArtist: (String) -> Unit,
    onNavigateToNowPlaying: () -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val context = LocalContext.current
    val statsRepo = remember(context) { ListeningStatsRepository.get(context) }
    val scope = rememberCoroutineScope()

    val nowMonth = remember { YearMonth.now() }
    val currentYmCode = nowMonth.year * 100 + nowMonth.monthValue
    val lastMonth = remember(nowMonth) { nowMonth.minusMonths(1) }
    val lastYmCode = lastMonth.year * 100 + lastMonth.monthValue

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var periodModeName by rememberSaveable { mutableStateOf(StatsPeriodMode.MONTH.name) }
    var skipFilterModeName by rememberSaveable { mutableStateOf(SkipFilterMode.FIRST_HALF.name) }
    var selectedYearMonth by rememberSaveable { mutableIntStateOf(currentYmCode) }
    var selectedYear by rememberSaveable { mutableIntStateOf(nowMonth.year) }
    var expandArtists by rememberSaveable(periodModeName, selectedYearMonth, selectedYear) { mutableStateOf(false) }
    var expandSongs by rememberSaveable(periodModeName, selectedYearMonth, selectedYear) { mutableStateOf(false) }
    var confirmResetAllSkips by rememberSaveable { mutableStateOf(false) }
    var songOptionsTrack by remember { mutableStateOf<LibraryTrack?>(null) }

    val periodMode = StatsPeriodMode.valueOf(periodModeName)
    val skipFilterMode = SkipFilterMode.valueOf(skipFilterModeName)
    val libraryByKey by produceState<Map<String, LibraryTrack>>(emptyMap(), tracks) {
        value = withContext(Dispatchers.Default) {
            tracks.associateBy { it.listeningTrackKey().lowercase(Locale.ROOT) }
        }
    }

    val availableMonths by statsRepo.observeAvailableMonths().collectAsState(initial = emptyList())
    val availableYears = remember(availableMonths, nowMonth) {
        (availableMonths.map { it / 100 } + listOf(nowMonth.year, nowMonth.year - 1))
            .distinct()
            .sortedDescending()
    }
    val selectableMonths = remember(availableMonths, currentYmCode, lastYmCode) {
        (availableMonths + listOf(currentYmCode, lastYmCode))
            .distinct()
            .sortedDescending()
    }

    val periodPlaysFlow = remember(statsRepo, periodMode, selectedYearMonth, selectedYear) {
        when (periodMode) {
            StatsPeriodMode.MONTH -> statsRepo.observePlaysInRange(selectedYearMonth, selectedYearMonth)
            StatsPeriodMode.YEAR -> statsRepo.observePlaysInRange(selectedYear * 100 + 1, selectedYear * 100 + 12)
            StatsPeriodMode.ALL_TIME -> statsRepo.observeAllPlays()
        }
    }
    val rawPeriodPlays by periodPlaysFlow.collectAsState(initial = emptyList())
    val wrapped by produceState(WrappedSummary(0, 0L, 0, 0, emptyList(), emptyList()), rawPeriodPlays, libraryByKey) {
        value = withContext(Dispatchers.Default) {
            val enriched = rawPeriodPlays.map { record ->
                val live = libraryByKey[record.trackKey.lowercase(Locale.ROOT)]
                if (live != null) {
                    record.copy(title = live.title, artist = live.artist, album = live.album)
                } else {
                    record
                }
            }
            WrappedAggregator.aggregate(enriched)
        }
    }

    val mostSkipped by statsRepo.observeMostSkipped().collectAsState(initial = emptyList())
    val allTimePlays by statsRepo.observeAllTimePlayTotals().collectAsState(initial = emptyMap())
    val skipCounterSince by statsRepo.skipCounterSinceEpochMs.collectAsState()

    val latestTracks by rememberUpdatedState(tracks)
    val latestPlaylists by rememberUpdatedState(playlists)
    val latestSkipFilterMode by rememberUpdatedState(skipFilterMode)

    val exportSkipsCsvLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val currentTracks = latestTracks
        val currentPlaylists = latestPlaylists
        val currentFilterMode = latestSkipFilterMode
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    // Query Room directly so Activity recreation during the system file picker never exports 0 rows.
                    val freshSkipped = statsRepo.observeMostSkipped().first().let { list ->
                        when (currentFilterMode) {
                            SkipFilterMode.FIRST_HALF -> list.sortedWith(
                                compareByDescending<TrackSkipStatEntity> { it.firstHalfSkipCount }
                                    .thenByDescending { it.skipCount }
                                    .thenByDescending { it.lastSkippedAtEpochMs },
                            )
                            SkipFilterMode.EARLY -> list.sortedWith(
                                compareByDescending<TrackSkipStatEntity> { it.skipCount }
                                    .thenByDescending { it.firstHalfSkipCount }
                                    .thenByDescending { it.lastSkippedAtEpochMs },
                            )
                        }
                    }
                    val freshPlays = statsRepo.observeAllTimePlayTotals().first()
                    val freshLibraryByKey = currentTracks.associateBy {
                        it.listeningTrackKey().lowercase(Locale.ROOT)
                    }
                    val playlistsByLowerKey = linkedMapOf<String, LinkedHashSet<String>>()
                    for (snapshot in currentPlaylists) {
                        if (snapshot.live) continue
                        val name = snapshot.document.displayName
                        for (entry in snapshot.entries) {
                            val track = entry.track
                            if (track != null) {
                                playlistsByLowerKey
                                    .getOrPut(track.listeningTrackKey().lowercase(Locale.ROOT)) { linkedSetOf() }
                                    .add(name)
                            }
                            if (entry.normalizedPath.isNotBlank()) {
                                playlistsByLowerKey
                                    .getOrPut("path:${entry.normalizedPath}".lowercase(Locale.ROOT)) { linkedSetOf() }
                                    .add(name)
                            }
                        }
                    }
                    val rows = freshSkipped.mapIndexed { index, entity ->
                        val lowerKey = entity.trackKey.lowercase(Locale.ROOT)
                        val live = freshLibraryByKey[lowerKey]
                        val canonicalPath = live?.canonicalPlaylistPath
                            ?: entity.trackKey.removePrefix("path:").takeIf { entity.trackKey.startsWith("path:") }.orEmpty()
                        val filename = live?.displayName
                            ?: canonicalPath.substringAfterLast('/', "")
                        SkippedTrackCsvRow(
                            rank = index + 1,
                            earlySkipCount = entity.skipCount,
                            firstHalfSkipCount = entity.firstHalfSkipCount,
                            playCount = freshPlays[entity.trackKey] ?: 0,
                            title = live?.title ?: entity.title,
                            artist = live?.artist ?: entity.artist,
                            album = live?.album ?: entity.album,
                            filename = filename,
                            canonicalPath = canonicalPath,
                            playlists = playlistsByLowerKey[lowerKey]?.toList().orEmpty(),
                            lastSkippedAtIso = Instant.ofEpochMilli(entity.lastSkippedAtEpochMs).toString(),
                            inLibrary = live != null,
                        )
                    }
                    val csv = ListeningStatsCsv.formatSkippedTracks(rows)
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        out.write(csv.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("Could not open file for writing")
                    rows.size
                }
            }
            val message = result.fold(
                onSuccess = { count -> "Exported ${pluralize(count, "skipped song")} to CSV" },
                onFailure = { "Export failed: ${it.message}" },
            )
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    val periodHeading = remember(periodMode, selectedYearMonth, selectedYear) {
        when (periodMode) {
            StatsPeriodMode.MONTH -> formatYearMonth(selectedYearMonth)
            StatsPeriodMode.YEAR -> "$selectedYear Wrapped"
            StatsPeriodMode.ALL_TIME -> "All-time listening"
        }
    }

    Scaffold(
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(64.dp).padding(end = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BackChevronButton(onClick = onDismiss)
                        Text(
                            "Listening stats",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    PrimaryTabRow(selectedTabIndex = selectedTab) {
                        Tab(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            text = { Text("Wrapped") },
                        )
                        Tab(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            text = { Text("Most skipped") },
                        )
                    }
                }
            }
        },
    ) { padding ->
        if (selectedTab == 0) {
            val shownArtists = if (expandArtists) wrapped.topArtists else wrapped.topArtists.take(5)
            val shownSongs = if (expandSongs) wrapped.topSongs else wrapped.topSongs.take(5)
            val playableTopTracks = remember(wrapped.topSongs, libraryByKey) {
                wrapped.topSongs.mapNotNull { libraryByKey[it.trackKey.lowercase(Locale.ROOT)] }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding).navigationBarsPadding(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "period-controls") {
                    PeriodSelectorCard(
                        mode = periodMode,
                        selectedYearMonth = selectedYearMonth,
                        selectedYear = selectedYear,
                        currentYmCode = currentYmCode,
                        lastYmCode = lastYmCode,
                        currentYear = nowMonth.year,
                        selectableMonths = selectableMonths,
                        availableYears = availableYears,
                        onSelectMode = { periodModeName = it.name },
                        onSelectYearMonth = { selectedYearMonth = it },
                        onSelectYear = { selectedYear = it },
                    )
                }

                item(key = "wrapped-summary") {
                    WrappedSummaryCard(
                        heading = periodHeading,
                        totalPlays = wrapped.totalPlays,
                        totalListenedMs = wrapped.totalListenedMs,
                        uniqueSongs = wrapped.uniqueSongs,
                        uniqueArtists = wrapped.uniqueArtists,
                    )
                }

                if (wrapped.totalPlays == 0) {
                    item(key = "wrapped-empty") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            tonalElevation = 1.dp,
                        ) {
                            Text(
                                text = "No plays recorded for $periodHeading yet.\nListen to most of a song (about 65%) to count a play — restarting a song to repeat it counts each listen.",
                                modifier = Modifier.padding(20.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                } else {
                    item(key = "artists-header") {
                        StatsSectionHeader(
                            title = "Top artists",
                            totalCount = wrapped.topArtists.size,
                            expanded = expandArtists,
                            onToggleExpand = { expandArtists = !expandArtists },
                        )
                    }
                    itemsIndexed(shownArtists, key = { _, artist -> "artist:${artist.artist}" }) { index, artist ->
                        RankedArtistRow(
                            rank = index + 1,
                            stat = artist,
                            onClick = { onOpenArtist(artist.artist) },
                        )
                    }

                    item(key = "songs-header") {
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "Top songs",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (playableTopTracks.isNotEmpty() && playerRepository != null) {
                                    TextButton(onClick = {
                                        playerRepository.playAllInOrder(periodHeading, playableTopTracks)
                                        onNavigateToNowPlaying()
                                    }) {
                                        Text("Play")
                                    }
                                }
                                if (wrapped.topSongs.size > 5) {
                                    TextButton(onClick = { expandSongs = !expandSongs }) {
                                        Text(if (expandSongs) "Top 5" else "Show all (${wrapped.topSongs.size})")
                                    }
                                }
                            }
                        }
                    }
                    itemsIndexed(shownSongs, key = { _, song -> "song:${song.trackKey}" }) { index, song ->
                        val libraryTrack = libraryByKey[song.trackKey.lowercase(Locale.ROOT)]
                        RankedSongRow(
                            rank = index + 1,
                            stat = song,
                            libraryTrack = libraryTrack,
                            onClick = {
                                if (libraryTrack != null && playerRepository != null) {
                                    playerRepository.create(periodHeading, playableTopTracks, libraryTrack)
                                    onNavigateToNowPlaying()
                                }
                            },
                            onOptions = libraryTrack?.let { { songOptionsTrack = it } },
                        )
                    }
                }
            }
        } else {
            val totalEarlySkips = remember(mostSkipped) { mostSkipped.sumOf { it.skipCount } }
            val totalFirstHalfSkips = remember(mostSkipped) { mostSkipped.sumOf { it.firstHalfSkipCount } }
            val displayedSkips = remember(mostSkipped, skipFilterMode) {
                when (skipFilterMode) {
                    SkipFilterMode.FIRST_HALF -> mostSkipped
                        .filter { it.firstHalfSkipCount > 0 }
                        .sortedWith(
                            compareByDescending<TrackSkipStatEntity> { it.firstHalfSkipCount }
                                .thenByDescending { it.skipCount }
                                .thenByDescending { it.lastSkippedAtEpochMs },
                        )
                    SkipFilterMode.EARLY -> mostSkipped
                        .filter { it.skipCount > 0 }
                        .sortedWith(
                            compareByDescending<TrackSkipStatEntity> { it.skipCount }
                                .thenByDescending { it.firstHalfSkipCount }
                                .thenByDescending { it.lastSkippedAtEpochMs },
                        )
                }
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding).navigationBarsPadding(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "skip-odometer") {
                    SkipOdometerCard(
                        filterMode = skipFilterMode,
                        totalEarlySkips = totalEarlySkips,
                        totalFirstHalfSkips = totalFirstHalfSkips,
                        skippedSongsCount = displayedSkips.size,
                        countingSinceEpochMs = skipCounterSince,
                        canExport = mostSkipped.isNotEmpty(),
                        canReset = mostSkipped.isNotEmpty() || skipCounterSince != null,
                        onSelectFilterMode = { skipFilterModeName = it.name },
                        onExportCsv = {
                            exportSkipsCsvLauncher.launch("shmemplay-skips-${LocalDate.now()}.csv")
                        },
                        onRequestReset = { confirmResetAllSkips = true },
                    )
                }

                if (displayedSkips.isEmpty()) {
                    item(key = "skips-empty") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            tonalElevation = 1.dp,
                        ) {
                            Text(
                                text = when (skipFilterMode) {
                                    SkipFilterMode.FIRST_HALF ->
                                        "No first-half skips recorded yet.\nSongs you hit Next on before halfway (<50%, including ≤10s) will show up here, sorted from most skipped."
                                    SkipFilterMode.EARLY ->
                                        "No within-10s skips recorded yet.\nSongs you hit Next on within the first 10 seconds will show up here, sorted from most skipped."
                                },
                                modifier = Modifier.padding(20.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                } else {
                    itemsIndexed(displayedSkips, key = { _, row -> "skip:${row.trackKey}" }) { index, row ->
                        val libraryTrack = libraryByKey[row.trackKey.lowercase(Locale.ROOT)]
                        val plays = allTimePlays[row.trackKey] ?: 0
                        SkippedSongRow(
                            rank = index + 1,
                            entity = row,
                            filterMode = skipFilterMode,
                            libraryTrack = libraryTrack,
                            allTimePlayCount = plays,
                            onPlay = if (libraryTrack != null && playerRepository != null) {
                                {
                                    playerRepository.create("Most skipped", listOf(libraryTrack), libraryTrack)
                                    onNavigateToNowPlaying()
                                }
                            } else null,
                            onEditPlaylists = libraryTrack?.let { { onEditPlaylists(it) } },
                            onSongOptions = libraryTrack?.let { { songOptionsTrack = it } },
                            onResetTrackSkips = {
                                scope.launch(Dispatchers.IO) { statsRepo.resetTrackSkips(row.trackKey) }
                            },
                        )
                    }
                }
            }
        }
    }

    if (confirmResetAllSkips) {
        AlertDialog(
            onDismissRequest = { confirmResetAllSkips = false },
            title = { Text("Reset skip counter?") },
            text = {
                Text("This resets all skip counts back to 0 like a trip odometer. Your monthly and yearly play history will not be affected.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmResetAllSkips = false
                    scope.launch(Dispatchers.IO) { statsRepo.resetAllSkips() }
                }) { Text("Reset") }
            },
            dismissButton = {
                TextButton(onClick = { confirmResetAllSkips = false }) { Text("Cancel") }
            },
        )
    }

    songOptionsTrack?.let { track ->
        SongOptionsDialog(
            track = track,
            repository = playerRepository,
            queueId = null,
            onPlaylist = onEditPlaylists,
            onDismiss = { songOptionsTrack = null },
        )
    }
}

@Composable
private fun PeriodSelectorCard(
    mode: StatsPeriodMode,
    selectedYearMonth: Int,
    selectedYear: Int,
    currentYmCode: Int,
    lastYmCode: Int,
    currentYear: Int,
    selectableMonths: List<Int>,
    availableYears: List<Int>,
    onSelectMode: (StatsPeriodMode) -> Unit,
    onSelectYearMonth: (Int) -> Unit,
    onSelectYear: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatsPeriodMode.entries.forEach { option ->
                FilterChip(
                    selected = mode == option,
                    onClick = { onSelectMode(option) },
                    label = { Text(option.label) },
                )
            }
        }

        when (mode) {
            StatsPeriodMode.MONTH -> {
                val ym = yearMonthFromCode(selectedYearMonth)
                val prevCode = ym.minusMonths(1).let { it.year * 100 + it.monthValue }
                val nextYm = ym.plusMonths(1)
                val nextCode = nextYm.year * 100 + nextYm.monthValue
                var pickerExpanded by remember { mutableStateOf(false) }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    tonalElevation = 2.dp,
                ) {
                    Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            IconButton(onClick = { onSelectYearMonth(prevCode) }) {
                                PlayerIcon(R.drawable.ic_chevron_down, "Previous month", Modifier.size(22.dp).rotate(90f))
                            }
                            Box {
                                TextButton(onClick = { pickerExpanded = true }) {
                                    Text(
                                        formatYearMonth(selectedYearMonth),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                DropdownMenu(expanded = pickerExpanded, onDismissRequest = { pickerExpanded = false }) {
                                    selectableMonths.forEach { code ->
                                        DropdownMenuItem(
                                            text = { Text(formatYearMonth(code)) },
                                            onClick = {
                                                pickerExpanded = false
                                                onSelectYearMonth(code)
                                            },
                                        )
                                    }
                                }
                            }
                            IconButton(
                                onClick = { onSelectYearMonth(nextCode) },
                                enabled = selectedYearMonth < currentYmCode,
                            ) {
                                PlayerIcon(R.drawable.ic_chevron_down, "Next month", Modifier.size(22.dp).rotate(-90f))
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = selectedYearMonth == currentYmCode,
                                onClick = { onSelectYearMonth(currentYmCode) },
                                label = { Text("This month") },
                            )
                            FilterChip(
                                selected = selectedYearMonth == lastYmCode,
                                onClick = { onSelectYearMonth(lastYmCode) },
                                label = { Text("Last month") },
                            )
                        }
                    }
                }
            }

            StatsPeriodMode.YEAR -> {
                var pickerExpanded by remember { mutableStateOf(false) }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    tonalElevation = 2.dp,
                ) {
                    Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            IconButton(onClick = { onSelectYear(selectedYear - 1) }) {
                                PlayerIcon(R.drawable.ic_chevron_down, "Previous year", Modifier.size(22.dp).rotate(90f))
                            }
                            Box {
                                TextButton(onClick = { pickerExpanded = true }) {
                                    Text(
                                        selectedYear.toString(),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                DropdownMenu(expanded = pickerExpanded, onDismissRequest = { pickerExpanded = false }) {
                                    availableYears.forEach { year ->
                                        DropdownMenuItem(
                                            text = { Text(year.toString()) },
                                            onClick = {
                                                pickerExpanded = false
                                                onSelectYear(year)
                                            },
                                        )
                                    }
                                }
                            }
                            IconButton(
                                onClick = { onSelectYear(selectedYear + 1) },
                                enabled = selectedYear < currentYear,
                            ) {
                                PlayerIcon(R.drawable.ic_chevron_down, "Next year", Modifier.size(22.dp).rotate(-90f))
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = selectedYear == currentYear,
                                onClick = { onSelectYear(currentYear) },
                                label = { Text("This year") },
                            )
                            FilterChip(
                                selected = selectedYear == currentYear - 1,
                                onClick = { onSelectYear(currentYear - 1) },
                                label = { Text("Last year") },
                            )
                        }
                    }
                }
            }

            StatsPeriodMode.ALL_TIME -> Unit
        }
    }
}

@Composable
private fun WrappedSummaryCard(
    heading: String,
    totalPlays: Int,
    totalListenedMs: Long,
    uniqueSongs: Int,
    uniqueArtists: Int,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                heading,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SummaryStatCell("Plays", totalPlays.toString(), Modifier.weight(1f))
                SummaryStatCell("Time", formatListeningDuration(totalListenedMs), Modifier.weight(1f))
                SummaryStatCell("Songs", uniqueSongs.toString(), Modifier.weight(1f))
                SummaryStatCell("Artists", uniqueArtists.toString(), Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun SummaryStatCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.Start) {
        Text(
            value,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
        )
    }
}

@Composable
private fun StatsSectionHeader(
    title: String,
    totalCount: Int,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        if (totalCount > 5) {
            TextButton(onClick = onToggleExpand) {
                Text(if (expanded) "Top 5" else "Show all ($totalCount)")
            }
        }
    }
}

@Composable
private fun RankedArtistRow(
    rank: Int,
    stat: RankedArtistStat,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RankBadge(rank)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stat.artist,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${pluralize(stat.uniqueSongs, "song")} · ${formatListeningDuration(stat.listenedMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                pluralize(stat.playCount, "play"),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun RankedSongRow(
    rank: Int,
    stat: RankedSongStat,
    libraryTrack: LibraryTrack?,
    onClick: () -> Unit,
    onOptions: (() -> Unit)?,
) {
    Surface(
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = libraryTrack != null, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RankBadge(rank)
            Spacer(Modifier.width(10.dp))
            if (libraryTrack != null) {
                AlbumArtwork(libraryTrack, false, Modifier.size(44.dp))
            } else {
                MissingTrackArtworkPlaceholder()
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stat.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (libraryTrack != null) stat.artist else "${stat.artist} · Not in library",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                pluralize(stat.playCount, "play"),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            if (onOptions != null) {
                PlayerButton(R.drawable.ic_ellipsis, "Song options", action = onOptions)
            } else {
                Spacer(Modifier.width(8.dp))
            }
        }
    }
}

@Composable
private fun SkipOdometerCard(
    filterMode: SkipFilterMode,
    totalEarlySkips: Int,
    totalFirstHalfSkips: Int,
    skippedSongsCount: Int,
    countingSinceEpochMs: Long?,
    canExport: Boolean,
    canReset: Boolean,
    onSelectFilterMode: (SkipFilterMode) -> Unit,
    onExportCsv: () -> Unit,
    onRequestReset: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        tonalElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column {
                Text(
                    "Skip counter",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Tracks manual Next skips within 10s and within the first half (<50%, inclusive)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SkipFilterMode.entries.forEach { mode ->
                    FilterChip(
                        selected = filterMode == mode,
                        onClick = { onSelectFilterMode(mode) },
                        label = { Text(mode.label) },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onExportCsv,
                    enabled = canExport,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Export CSV")
                }
                OutlinedButton(
                    onClick = onRequestReset,
                    enabled = canReset,
                ) {
                    Text("Reset")
                }
            }
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        when (filterMode) {
                            SkipFilterMode.FIRST_HALF ->
                                "${pluralize(totalFirstHalfSkips, "skip")} (<50%) across ${pluralize(skippedSongsCount, "song")}"
                            SkipFilterMode.EARLY ->
                                "${pluralize(totalEarlySkips, "skip")} (≤10s) across ${pluralize(skippedSongsCount, "song")}"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "$totalEarlySkips within 10s · $totalFirstHalfSkips within first half",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (countingSinceEpochMs != null) {
                    Text(
                        "Since ${formatShortDate(countingSinceEpochMs)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SkippedSongRow(
    rank: Int,
    entity: TrackSkipStatEntity,
    filterMode: SkipFilterMode,
    libraryTrack: LibraryTrack?,
    allTimePlayCount: Int,
    onPlay: (() -> Unit)?,
    onEditPlaylists: (() -> Unit)?,
    onSongOptions: (() -> Unit)?,
    onResetTrackSkips: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val title = libraryTrack?.title ?: entity.title.ifBlank { "Unknown title" }
    val artist = libraryTrack?.artist ?: entity.artist.ifBlank { "Unknown artist" }

    Surface(
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = onPlay != null) { onPlay?.invoke() },
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RankBadge(rank)
            Spacer(Modifier.width(10.dp))
            if (libraryTrack != null) {
                AlbumArtwork(libraryTrack, false, Modifier.size(44.dp))
            } else {
                MissingTrackArtworkPlaceholder()
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (libraryTrack != null) artist else "$artist · Not in library",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    when (filterMode) {
                        SkipFilterMode.FIRST_HALF -> "${entity.firstHalfSkipCount} <50%"
                        SkipFilterMode.EARLY -> "${entity.skipCount} ≤10s"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    when (filterMode) {
                        SkipFilterMode.FIRST_HALF -> "${entity.skipCount} ≤10s · ${pluralize(allTimePlayCount, "play")}"
                        SkipFilterMode.EARLY -> "${entity.firstHalfSkipCount} <50% · ${pluralize(allTimePlayCount, "play")}"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                PlayerButton(R.drawable.ic_ellipsis, "Skip row options") { menuExpanded = true }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    if (onPlay != null) {
                        DropdownMenuItem(
                            text = { Text("Play") },
                            onClick = { menuExpanded = false; onPlay() },
                        )
                    }
                    if (onEditPlaylists != null) {
                        DropdownMenuItem(
                            text = { Text("Add/remove from playlists") },
                            onClick = { menuExpanded = false; onEditPlaylists() },
                        )
                    }
                    if (onSongOptions != null) {
                        DropdownMenuItem(
                            text = { Text("More song options") },
                            onClick = { menuExpanded = false; onSongOptions() },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Reset this song's skips") },
                        onClick = { menuExpanded = false; onResetTrackSkips() },
                    )
                }
            }
        }
    }
}

@Composable
private fun RankBadge(rank: Int) {
    val topFive = rank <= 5
    Box(
        modifier = Modifier.width(30.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "#$rank",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (topFive) FontWeight.Bold else FontWeight.Medium,
            color = if (rank == 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MissingTrackArtworkPlaceholder() {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        PlayerIcon(R.drawable.ic_music_2, null, Modifier.size(20.dp))
    }
}

private fun yearMonthFromCode(code: Int): YearMonth =
    YearMonth.of((code / 100).coerceAtLeast(1970), (code % 100).coerceIn(1, 12))

private fun formatYearMonth(code: Int): String =
    yearMonthFromCode(code).format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault()))

private fun formatShortDate(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs)
        .atZone(ZoneId.systemDefault())
        .toLocalDate()
        .format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.getDefault()))

private fun formatListeningDuration(ms: Long): String {
    val totalMinutes = (ms / 60_000L).coerceAtLeast(0L)
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when {
        hours > 0L -> "${hours}h ${minutes}m"
        totalMinutes > 0L -> "${totalMinutes}m"
        ms > 0L -> "<1m"
        else -> "0m"
    }
}

private fun pluralize(count: Int, singular: String): String =
    if (count == 1) "1 $singular" else "$count ${singular}s"
