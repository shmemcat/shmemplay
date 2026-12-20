package io.github.shmemcat.shmemplay.ui

import android.net.Uri
import io.github.shmemcat.shmemplay.player.toQueueTrack
import io.github.shmemcat.shmemplay.player.MusicQueue
import io.github.shmemcat.shmemplay.player.QueueTrack
import io.github.shmemcat.shmemplay.playlists.PlaylistDocument
import io.github.shmemcat.shmemplay.playlists.PlaylistEntry
import io.github.shmemcat.shmemplay.playlists.PlaylistSnapshot
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import io.github.shmemcat.shmemplay.tracks.MediaStoreIdentity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BrowserSearchTest {
    @Test fun eachArtistHasItsOwnGroupAndDetailsWhileCommaNamesStayWhole() {
        val multi = track(4, "Duet", artist = "Tyler, the Creator; Guest; GUEST")
        val solo = track(5, "Solo", artist = "Guest")
        val unknown = track(6, "Missing", artist = "Unknown artist")
        val library = BrowserLibraryIndex.indexed(listOf(multi, solo, unknown))
        val request = BrowserSearchRequest(library, null, null, BrowserSection.ARTISTS, null, "", "All")
        val root = searchBrowser(request)
        assertEquals(listOf("Guest", "Tyler, the Creator", "Unknown artist"), root.groups.map { it.first })
        assertEquals(listOf(multi, solo), root.groups.first().second)
        root.groups.forEach { (name, songs) ->
            assertEquals(songs, searchBrowser(request.copy(detail = BrowserDetail(DetailKind.ARTIST, name))).tracks)
        }
        assertEquals(listOf(multi), searchBrowser(request.copy(query = "Tyler")).tracks)
        assertEquals(3, root.tracks.size)
    }
    @Test fun eachGenreHasItsOwnGroupAndDetailWithoutDuplicatingSongResults() {
        val multi = track(4, "Layers").copy(genre = "Rock; Dream pop\u0000Shoegaze; ROCK")
        val missing = track(5, "Missing").copy(genre = " ; ")
        val library = BrowserLibraryIndex.indexed(listOf(multi, missing))
        val request = BrowserSearchRequest(library, null, null, BrowserSection.GENRES, null, "", "All")
        val root = searchBrowser(request)
        assertEquals(listOf("Dream pop", "Rock", "Shoegaze", "Unknown genre"), root.groups.map { it.first })
        assertEquals(listOf(multi, missing), root.tracks)
        root.groups.take(3).forEach { (name, songs) ->
            assertEquals(listOf(multi), songs)
            assertEquals(songs, searchBrowser(request.copy(detail = BrowserDetail(DetailKind.GENRE, name))).tracks)
        }
        assertEquals(listOf(multi), searchBrowser(request.copy(query = "Shoegaze")).tracks)
    }
    private fun track(id: Long, title: String, album: String = "Album", artist: String = "Artist") = LibraryTrack(
        MediaStoreIdentity("external_primary", id), Uri.parse("content://media/$id"), "$id.mp3", "Music/", title,
        artist, album, "Rock", 60000, null,
    )
    private val tracks = listOf(track(1, "Don’t Look Bäck"), track(2, "Satellites", album = "album"), track(3, "Moon", "Elsewhere", "The Satellites"))
    private fun playlist(name: String, entries: List<PlaylistEntry>, live: Boolean = false) = PlaylistSnapshot(
        PlaylistDocument(Uri.parse("content://playlists/$name"), name, null), entries, live,
    )
    private fun request(section: BrowserSection, query: String, detail: BrowserDetail? = null, playlists: List<PlaylistSnapshot> = emptyList()) =
        BrowserSearchRequest(BrowserLibraryIndex.indexed(tracks), BrowserPlaylistIndex(playlists), null, section, detail, query, "All")

    @Test fun searchPlaybackActionsAppearForLibraryAndQueueSearches() {
        val main = listOf(
            BrowserSection.SONGS,
            BrowserSection.ALBUMS,
            BrowserSection.ARTISTS,
            BrowserSection.GENRES,
            BrowserSection.PLAYLISTS,
            BrowserSection.QUEUES,
        )
        main.forEach { assertTrue(it.name, showsSearchPlaybackActions(it, null, "moon")) }
        assertFalse(showsSearchPlaybackActions(BrowserSection.NOW_PLAYING, null, "moon"))
        assertFalse(showsSearchPlaybackActions(BrowserSection.SONGS, null, "   "))
        assertFalse(showsSearchPlaybackActions(BrowserSection.SONGS, BrowserDetail(DetailKind.ALBUM, "Album"), "moon"))
    }

    @Test fun queueProgressUsesSourceOrderEvenWhenSearchHidesCurrentSong() {
        val entries = tracks.map { it.toQueueTrack() } + QueueTrack("missing", "content://missing", "Missing", unavailable = true)
        val queue = MusicQueue("q", "Queue", 1, entries, currentId = entries[1].id)
        assertEquals(setOf(entries[0].id), entriesBeforeCurrent(queue))
        assertEquals(listOf(entries[1], entries[2]), remainingQueueMatches(queue, entries))
        assertEquals(listOf(entries[2]), remainingQueueMatches(queue, listOf(entries[0], entries[2], entries[3])))
        assertTrue(remainingQueueMatches(queue.copy(currentId = null), entries).isEmpty())
    }

    @Test fun cachedSongRowsAreNeverReplacedByAFalseEmptyStateWhileIndexesBuild() {
        val songs = projectionWhileIndexing(BrowserSection.SONGS, null, "", tracks)
        assertFalse(songs.loading)
        assertEquals(tracks, songs.tracks)
        assertEquals(tracks.map(LibraryTrack::stableId), songs.trackIds)
        assertTrue(projectionWhileIndexing(BrowserSection.ALBUMS, null, "", tracks).loading)
        assertTrue(projectionWhileIndexing(BrowserSection.SONGS, null, "moon", tracks).loading)
    }

    @Test fun unfilteredQueueKeepsRowsDuringReorderWithoutWaitingForSearchIndex() {
        val entries = tracks.map { it.toQueueTrack() } + QueueTrack("external_primary:4", "content://missing", "Missing", mediaId = 4, unavailable = true)
        listOf(entries, entries.reversed()).forEach { order ->
            val result = projectionWhileIndexing(BrowserSection.QUEUES, null, "  ", tracks, order)
            assertFalse(result.loading)
            assertSame(order, result.queueRows)
            assertEquals(order.map { it.id }, result.trackIds)
        }
        assertTrue(projectionWhileIndexing(BrowserSection.QUEUES, null, "moon", tracks, entries).loading)
    }

    @Test fun browseStageShowsCachedSongsAndGroupsBeforeSearchIndexIsReady() {
        val browse = BrowserLibraryIndex.browse(tracks)
        val songs = searchBrowser(BrowserSearchRequest(browse, null, null, BrowserSection.SONGS, null, "", "All"))
        assertFalse(songs.loading)
        assertEquals(tracks, songs.tracks)
        val albums = searchBrowser(BrowserSearchRequest(browse, null, null, BrowserSection.ALBUMS, null, "", "All"))
        assertFalse(albums.loading)
        assertEquals(listOf("Album", "album", "Elsewhere"), albums.groups.map { it.first })
        assertTrue(searchBrowser(BrowserSearchRequest(browse, null, null, BrowserSection.SONGS, null, "moon", "All")).loading)
        assertTrue(searchBrowser(BrowserSearchRequest(null, null, null, BrowserSection.ALBUMS, null, "", "All")).loading)
    }

    @Test fun songsSelectionCountsAndQueueSourceShareTheSameOrderedResult() {
        val result = searchBrowser(request(BrowserSection.SONGS, "satellites"))
        assertEquals(listOf(tracks[1], tracks[2]), result.tracks)
        assertEquals(result.tracks.map(LibraryTrack::stableId), result.trackIds)
        assertEquals("2 songs · 0h 2m", result.stats)
        assertEquals(listOf(tracks.first()), searchBrowser(request(BrowserSection.SONGS, "dont back")).tracks)
    }

    @Test fun metadataGroupsKeepCaseDistinctNamesAndUseTheSameSongsAsTheirDetails() {
        val result = searchBrowser(request(BrowserSection.ALBUMS, "album"))
        assertEquals(listOf("Album", "album"), result.groups.map { it.first })
        assertEquals("2 albums", result.stats)
        result.groups.forEach { (name, songs) ->
            assertEquals(songs, searchBrowser(request(BrowserSection.ALBUMS, "album", BrowserDetail(DetailKind.ALBUM, name))).tracks)
        }
        val filtered = searchBrowser(request(BrowserSection.ARTISTS, "moon"))
        assertEquals(listOf(tracks.last()), filtered.groups.single().second)
        assertEquals(filtered.tracks, filtered.groups.flatMap { it.second })
    }

    @Test fun playlistNamesMatchAllSongsAndTrackQueriesFilterCountsWithoutLosingEmptyPlaylists() {
        val mixes = playlist("Favourites.m3u", tracks.map { PlaylistEntry("Music/${it.displayName}", it) })
        val empty = playlist("Empty.m3u", emptyList())
        val live = playlist("Live", listOf(PlaylistEntry("Music/3.mp3", tracks[2])), live = true)
        val source = listOf(mixes, empty, live)
        val named = searchBrowser(request(BrowserSection.PLAYLISTS, "favourites", playlists = source))
        assertEquals(tracks, named.tracks)
        assertEquals(3, named.playlists.single().songs.size)
        val filtered = searchBrowser(request(BrowserSection.PLAYLISTS, "satellites", playlists = source))
        assertEquals(listOf(2, 1), filtered.playlists.map { it.songs.size })
        assertEquals(listOf(tracks[1], tracks[2]), filtered.tracks)
        assertEquals("2 playlists", filtered.stats)
        assertEquals(listOf(empty), searchBrowser(request(BrowserSection.PLAYLISTS, "empty", playlists = source)).playlists.map { it.snapshot })
        assertEquals(listOf(live), searchBrowser(request(BrowserSection.PLAYLISTS, "", playlists = source).copy(playlistFilter = "Live")).playlists.map { it.snapshot })
    }

    @Test fun playlistDetailPreservesM3uOrderDuplicateAndMissingRowsAndMatchesTheirPaths() {
        val first = PlaylistEntry("Music/hidden-folder/1.mp3", tracks[0])
        val missing = PlaylistEntry("Music/hidden-folder/missing.mp3", null)
        val mix = playlist("Mix.m3u", listOf(first, missing, first, PlaylistEntry("Music/2.mp3", tracks[1])))
        val request = request(BrowserSection.PLAYLISTS, "hidden-folder", BrowserDetail(DetailKind.PLAYLIST, mix.document.uri.toString()), listOf(mix))
        val result = searchBrowser(request)
        assertEquals(listOf(first, missing, first), result.entries)
        assertEquals(listOf(tracks[0]), result.tracks)
        assertEquals("1 song · 0h 1m", result.stats)
        val broken = mix.copy(sourceError = "Missing source")
        assertTrue(searchBrowser(request.copy(playlists = BrowserPlaylistIndex(listOf(broken)))).entries.isEmpty())
    }

    @Test fun albumDefaultOrderUsesDiscAndTrackNumbersAndSearchPreservesThatOrder() {
        val discTwo = track(1, "Alpha").copy(trackNumber = 1, discNumber = 2)
        val second = track(2, "Beta").copy(trackNumber = 2, discNumber = 1)
        val first = track(3, "Zulu").copy(trackNumber = 1)
        val missing = track(4, "Missing")
        val duplicateNumber = track(5, "Equal position").copy(trackNumber = 2)
        val source = listOf(discTwo, missing, second, first, duplicateNumber)
        val base = BrowserSearchRequest(BrowserLibraryIndex.indexed(source), null, null,
            BrowserSection.ALBUMS, BrowserDetail(DetailKind.ALBUM, "Album"), "", "All")
        val expected = listOf(first, second, duplicateNumber, discTwo, missing)

        assertEquals(expected, searchBrowser(base).tracks)
        assertEquals(expected, searchBrowser(base.copy(query = "Artist")).tracks)
        assertEquals(listOf(second), searchBrowser(base.copy(query = "Beta")).tracks)
        assertEquals(expected, searchBrowser(base.copy(detail = null)).groups.single().second)
        assertEquals(source, searchBrowser(base.copy(section = BrowserSection.SONGS, detail = null)).tracks)
        val artist = base.copy(section = BrowserSection.ARTISTS, detail = BrowserDetail(DetailKind.ARTIST, "Artist"))
        assertEquals(source, searchBrowser(artist.copy(trackSort = TrackSort.SONG_DESC)).tracks)
    }

    @Test fun albumDetailSupportsSortChoicesAndRestoresSourceOrderWithoutTrackNumbers() {
        val beta = track(1, "Beta", artist = "Artist B")
        val alpha = track(2, "alpha", artist = "Artist C")
        val gamma = track(3, "Gamma", artist = "Artist A")
        val source = listOf(beta, alpha, gamma)
        val library = BrowserLibraryIndex.indexed(source)
        val base = BrowserSearchRequest(library, null, null,
            BrowserSection.ALBUMS, BrowserDetail(DetailKind.ALBUM, "Album"), "", "All")
        val expected = mapOf(
            TrackSort.DEFAULT to source,
            TrackSort.SONG_ASC to listOf(alpha, beta, gamma),
            TrackSort.SONG_DESC to listOf(gamma, beta, alpha),
            TrackSort.ARTIST_ASC to listOf(gamma, beta, alpha),
            TrackSort.ARTIST_DESC to listOf(alpha, beta, gamma),
            TrackSort.ALBUM_ASC to listOf(alpha, beta, gamma),
            TrackSort.ALBUM_DESC to listOf(gamma, beta, alpha),
        )
        expected.forEach { (sort, songs) ->
            val result = searchBrowser(base.copy(trackSort = sort))
            assertEquals(sort.name, songs, result.tracks)
            assertEquals(songs.map(LibraryTrack::stableId), result.trackIds)
        }
        assertEquals(source, searchBrowser(base).tracks)
        assertEquals(source, library.tracks)
    }

    @Test fun playlistDetailSupportsEveryRequestedMetadataSortWithoutChangingTheDefaultOrder() {
        val beta = track(1, "Beta", album = "Album C", artist = "Artist B")
        val alpha = track(2, "alpha", album = "Album A", artist = "Artist C")
        val gamma = track(3, "Gamma", album = "Album B", artist = "Artist A")
        val mix = playlist("Mix.m3u", listOf(beta, alpha, gamma).map { PlaylistEntry("Music/${it.displayName}", it) })
        val base = request(BrowserSection.PLAYLISTS, "", BrowserDetail(DetailKind.PLAYLIST, mix.document.uri.toString()), listOf(mix))
        fun titles(sort: TrackSort) = searchBrowser(base.copy(trackSort = sort)).tracks.map(LibraryTrack::title)

        assertEquals(listOf("Beta", "alpha", "Gamma"), titles(TrackSort.DEFAULT))
        assertEquals(listOf("alpha", "Beta", "Gamma"), titles(TrackSort.SONG_ASC))
        assertEquals(listOf("Gamma", "Beta", "alpha"), titles(TrackSort.SONG_DESC))
        assertEquals(listOf("Gamma", "Beta", "alpha"), titles(TrackSort.ARTIST_ASC))
        assertEquals(listOf("alpha", "Beta", "Gamma"), titles(TrackSort.ARTIST_DESC))
        assertEquals(listOf("alpha", "Gamma", "Beta"), titles(TrackSort.ALBUM_ASC))
        assertEquals(listOf("Beta", "Gamma", "alpha"), titles(TrackSort.ALBUM_DESC))
    }

    @Test fun queueSearchUsesSavedMetadataAndQueueOrderRatherThanLibraryOrder() {
        val entries = listOf(tracks[2].toQueueTrack(), tracks[0].toQueueTrack().copy(title = "Archived Satellites"), tracks[1].toQueueTrack())
        val query = request(BrowserSection.QUEUES, "satellites").copy(queue = BrowserQueueIndex(entries) {})
        val result = searchBrowser(query)
        assertEquals(entries, result.queueRows)
        assertEquals(entries.map { it.id }, result.trackIds)
    }

    @Test fun queueReorderReusesSearchMembershipAndUpdatesDisplayAndPlaybackOrder() {
        val entries = tracks.map { it.toQueueTrack() }
        val index = BrowserQueueIndex(entries) {}
        val search = searchBrowser(request(BrowserSection.QUEUES, "satellites").copy(queue = index))
        val reordered = entries.reversed()
        assertTrue(index.matchesContent(reordered.associateBy { it.id }))
        val result = search.inQueueOrder(reordered)
        assertFalse(result.loading)
        assertEquals(listOf(entries[2], entries[1]), result.queueRows)
        assertEquals(result.queueRows.map { it.id }, result.trackIds)
        assertEquals(listOf(tracks[2], tracks[1]), result.tracks)
        assertEquals(entries, index.entries)
        assertEquals(reordered, searchBrowser(request(BrowserSection.QUEUES, "").copy(queue = index)).inQueueOrder(reordered).queueRows)
    }

    @Test fun queueContentChangesInvalidateIndexButOrderChangesDoNot() {
        val entries = tracks.map { it.toQueueTrack() }
        val index = BrowserQueueIndex(entries) {}
        assertTrue(index.matchesContent(entries.reversed().associateBy { it.id }))
        assertFalse(index.matchesContent(entries.drop(1).associateBy { it.id }))
        assertFalse(index.matchesContent((entries + QueueTrack("new", "content://new", "New")).associateBy { it.id }))
        val changed = entries.map { it.copy(title = "Renamed") }
        assertFalse(index.matchesContent(changed.associateBy { it.id }))
        val replacement = BrowserQueueIndex(changed) {}
        assertEquals(changed, searchBrowser(request(BrowserSection.QUEUES, "renamed").copy(queue = replacement)).queueRows)
    }

    @Test fun artistDetailFallsBackCaseInsensitivelyForListeningStatsLinks() {
        val mixed = listOf(
            track(10, "One", artist = "The Band"),
            track(11, "Two", artist = "the band"),
        )
        val library = BrowserLibraryIndex.indexed(mixed)
        val exact = searchBrowser(BrowserSearchRequest(library, null, null, BrowserSection.ARTISTS, BrowserDetail(DetailKind.ARTIST, "The Band"), "", "All"))
        assertEquals(listOf(mixed[0]), exact.tracks)
        val fallback = searchBrowser(BrowserSearchRequest(library, null, null, BrowserSection.ARTISTS, BrowserDetail(DetailKind.ARTIST, "THE BAND"), "", "All"))
        assertEquals(mixed, fallback.tracks)
    }

    @Test fun replacementIndexReflectsTagChangesAndOldIndexRemainsAnImmutableSnapshot() {
        val old = request(BrowserSection.SONGS, "renamed")
        assertTrue(searchBrowser(old).tracks.isEmpty())
        val changed = tracks.map { if (it.identity.mediaId == 1L) it.copy(title = "Renamed") else it }
        assertEquals(listOf(changed.first()), searchBrowser(old.copy(library = BrowserLibraryIndex.indexed(changed))).tracks)
        assertTrue(searchBrowser(old).tracks.isEmpty())
    }

    @Test fun libraryBrowserStateCopyPreservesTracksAndPlaylistsReferenceIdentity() {
        val mix = playlist("Mix.m3u", listOf(PlaylistEntry("Music/1.mp3", tracks[0])))
        val base = io.github.shmemcat.shmemplay.playlists.LibraryBrowserState(
            allTracks = tracks,
            availableFolderRoots = listOf("Music"),
            includedFolderRoots = setOf("Music"),
            playlistScan = io.github.shmemcat.shmemplay.playlists.PlaylistLibraryScan(listOf(mix), emptyList()),
        )
        val afterUnrelatedCopy = base.copy(
            loadingPlaylists = true,
            mutation = io.github.shmemcat.shmemplay.playlists.BrowserMutationState.Result("Done"),
        )
        assertSame(base.tracks, afterUnrelatedCopy.tracks)
        assertSame(base.browserPlaylists, afterUnrelatedCopy.browserPlaylists)
        val afterSameFolders = base.withIncludedFolders(setOf("Music"))
        assertSame(base.tracks, afterSameFolders.tracks)
    }

    @Test fun incrementalPlaylistIndexReusesUnchangedSnapshots() {
        val first = playlist("Alpha.m3u", listOf(PlaylistEntry("Music/1.mp3", tracks[0])))
        val second = playlist("Beta.m3u", listOf(PlaylistEntry("Music/2.mp3", tracks[1])))
        val initial = BrowserPlaylistIndex(listOf(first, second))
        val updatedSecond = second.copy(entries = second.entries + PlaylistEntry("Music/3.mp3", tracks[2]))
        val incremental = BrowserPlaylistIndex(listOf(first, updatedSecond), previous = initial)
        assertSame(initial.playlists[0], incremental.playlists[0])
        assertNotSame(initial.playlists[1], incremental.playlists[1])
        assertEquals(2, incremental.playlists[1].entries.size)
    }
}
