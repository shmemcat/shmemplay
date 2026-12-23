package io.github.shmemcat.shmemplay.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ListeningStatsTest {
    private val songA = QueueTrack(
        id = "external_primary:1",
        uri = "content://media/1",
        title = "Song A",
        artist = "Artist One",
        album = "Album One",
        durationMs = 100_000L,
        filename = "song-a.mp3",
        relativePath = "Music/Artist One/",
    )

    private val songB = QueueTrack(
        id = "external_primary:2",
        uri = "content://media/2",
        title = "Song B",
        artist = "Artist One; Artist Two",
        album = "Album Two",
        durationMs = 200_000L,
        filename = "song-b.mp3",
        relativePath = "Music/Artist One/",
    )

    @Test
    fun canonicalTrackKeyPrefersNormalizedPathAndFallsBackToStableId() {
        assertEquals(
            "path:Music/Artist One/song-a.mp3",
            ListeningTrackKey.fromQueueTrack(songA),
        )
        val noPath = songA.copy(relativePath = null)
        assertEquals("id:external_primary:1", ListeningTrackKey.fromQueueTrack(noPath))
    }

    @Test
    fun earlyManualNextIncludingZeroMsRapidSurfingCountsAsEarlyAndFirstHalfSkip() {
        val tracker = ListeningSessionTracker()
        tracker.observe("q1", songA, 0L, playing = true)
        val first = tracker.onAdvance("q1", songA, 0L, playing = true, manualNext = true, transitioned = true)
        assertEquals(RecordedSkipEvent(songA, withinEarlyThreshold = true, withinFirstHalf = true), first.recordedSkip)
        assertNull(first.recordedPlay)

        tracker.observe("q1", songB, 0L, playing = true)
        tracker.observe("q1", songB, 1_500L, playing = true)
        val second = tracker.onAdvance("q1", songB, 10_000L, playing = true, manualNext = true, transitioned = true)
        assertEquals(RecordedSkipEvent(songB, withinEarlyThreshold = true, withinFirstHalf = true), second.recordedSkip)
    }

    @Test
    fun manualNextBetweenTenSecondsAndHalfCountsAsFirstHalfSkipOnly() {
        val tracker = ListeningSessionTracker()
        tracker.observe("q1", songA, 0L, playing = true)
        val afterTen = tracker.onAdvance("q1", songA, 10_001L, playing = true, manualNext = true, transitioned = true)
        assertEquals(RecordedSkipEvent(songA, withinEarlyThreshold = false, withinFirstHalf = true), afterTen.recordedSkip)

        tracker.observe("q1", songA, 0L, playing = true)
        val justBeforeHalf = tracker.onAdvance("q1", songA, 49_999L, playing = true, manualNext = true, transitioned = true)
        assertEquals(RecordedSkipEvent(songA, withinEarlyThreshold = false, withinFirstHalf = true), justBeforeHalf.recordedSkip)

        tracker.observe("q1", songA, 0L, playing = true)
        val atHalf = tracker.onAdvance("q1", songA, 50_000L, playing = true, manualNext = true, transitioned = true)
        assertNull(atHalf.recordedSkip)

        tracker.observe("q1", songB, 0L, playing = true)
        val noTransition = tracker.onAdvance("q1", songB, 2_000L, playing = true, manualNext = true, transitioned = false)
        assertNull(noTransition.recordedSkip)
    }

    @Test
    fun manualNextWhilePausedDoesNotCountAsSkip() {
        val tracker = ListeningSessionTracker()
        tracker.observe("q1", songA, 0L, playing = false)
        val outcome = tracker.onAdvance("q1", songA, 0L, playing = false, manualNext = true, transitioned = true)
        assertNull(outcome.recordedSkip)
    }

    @Test
    fun seekingBackToStartAfterExtendedListeningRespectsBothSkipThresholds() {
        val tracker = ListeningSessionTracker()
        tracker.observe("q1", songA, 0L, playing = true)
        var pos = 0L
        // Listen for 30s of a 100s song (above 10s early threshold, still below 50% halfway).
        repeat(30) {
            pos += 1_000L
            assertNull(tracker.observe("q1", songA, pos, playing = true))
        }
        // Seek back to 3s and hit Next: should NOT count as <=10s, but still counts as <50%.
        tracker.observe("q1", songA, 3_000L, playing = true)
        val outcome = tracker.onAdvance("q1", songA, 4_000L, playing = true, manualNext = true, transitioned = true)
        assertEquals(RecordedSkipEvent(songA, withinEarlyThreshold = false, withinFirstHalf = true), outcome.recordedSkip)

        // Listen for 55s of a 100s song (past 50%, below 65% play threshold), seek back to 3s, hit Next -> no skip at all.
        tracker.observe("q1", songA, 0L, playing = true)
        pos = 0L
        repeat(55) {
            pos += 1_000L
            assertNull(tracker.observe("q1", songA, pos, playing = true))
        }
        tracker.observe("q1", songA, 3_000L, playing = true)
        val pastHalfOutcome = tracker.onAdvance("q1", songA, 4_000L, playing = true, manualNext = true, transitioned = true)
        assertNull(pastHalfOutcome.recordedSkip)
    }

    @Test
    fun shortInterludePastHalfwayIsNotCountedAsSkip() {
        val interlude8s = songA.copy(id = "external_primary:9", durationMs = 8_000L)
        val interlude16s = songA.copy(id = "external_primary:10", durationMs = 16_000L)
        val tracker = ListeningSessionTracker()
        tracker.observe("q1", interlude8s, 0L, playing = true)
        assertNull(tracker.onAdvance("q1", interlude8s, 5_000L, playing = true, manualNext = true, transitioned = true).recordedSkip)

        // 9s of a 16s track is past halfway (>8s) even though it's <=10s.
        tracker.observe("q1", interlude16s, 0L, playing = true)
        assertNull(tracker.onAdvance("q1", interlude16s, 9_000L, playing = true, manualNext = true, transitioned = true).recordedSkip)

        // 3s of a 16s track is before halfway AND <=10s.
        tracker.observe("q1", interlude16s, 0L, playing = true)
        assertEquals(
            RecordedSkipEvent(interlude16s, withinEarlyThreshold = true, withinFirstHalf = true),
            tracker.onAdvance("q1", interlude16s, 3_000L, playing = true, manualNext = true, transitioned = true).recordedSkip,
        )
    }

    @Test
    fun unknownDurationTracksUseEarlyThresholdForInclusiveSkip() {
        val unknown = songA.copy(id = "external_primary:11", durationMs = 0L)
        val tracker = ListeningSessionTracker()
        tracker.observe("q1", unknown, 0L, playing = true)
        assertEquals(
            RecordedSkipEvent(unknown, withinEarlyThreshold = true, withinFirstHalf = true),
            tracker.onAdvance("q1", unknown, 5_000L, playing = true, manualNext = true, transitioned = true).recordedSkip,
        )
        tracker.observe("q1", unknown, 0L, playing = true)
        assertNull(tracker.onAdvance("q1", unknown, 15_000L, playing = true, manualNext = true, transitioned = true).recordedSkip)
    }

    @Test
    fun listeningToMostOfSongCountsPlayAndRestartingCountsSecondPlay() {
        val tracker = ListeningSessionTracker()
        var plays = 0
        var pos = 0L
        // Step through 65s of a 100s song in 1s increments.
        tracker.observe("q1", songA, 0L, playing = true)
        repeat(65) {
            pos += 1_000L
            if (tracker.observe("q1", songA, pos, playing = true) != null) plays++
        }
        assertEquals(1, plays)

        // Continuing to 80s does not double-count the same listen.
        repeat(15) {
            pos += 1_000L
            if (tracker.observe("q1", songA, pos, playing = true) != null) plays++
        }
        assertEquals(1, plays)

        // User hits Back/Restart to listen again.
        tracker.onTrackRestarted()
        pos = 0L
        repeat(65) {
            pos += 1_000L
            if (tracker.observe("q1", songA, pos, playing = true) != null) plays++
        }
        assertEquals(2, plays)
    }

    @Test
    fun scrubbingForwardDoesNotFakeAPlayCount() {
        val tracker = ListeningSessionTracker()
        assertNull(tracker.observe("q1", songA, 0L, playing = true))
        assertNull(tracker.observe("q1", songA, 2_000L, playing = true))
        // Big jump forward to 95s should not count as 93s of listening.
        assertNull(tracker.observe("q1", songA, 95_000L, playing = true))
        assertNull(tracker.observe("q1", songA, 99_000L, playing = true))
        val ended = tracker.onAdvance("q1", songA, 100_000L, playing = true, manualNext = false, transitioned = true)
        assertNull(ended.recordedPlay)
    }

    @Test
    fun rewindingMidSongPreservesAccumulatedListeningTime() {
        val tracker = ListeningSessionTracker()
        tracker.observe("q1", songA, 0L, playing = true)
        var pos = 0L
        repeat(45) {
            pos += 1_000L
            assertNull(tracker.observe("q1", songA, pos, playing = true))
        }
        // Rewind 10s back to 35s to replay the chorus.
        pos = 35_000L
        assertNull(tracker.observe("q1", songA, pos, playing = true))
        var recorded: RecordedPlayEvent? = null
        repeat(20) {
            pos += 1_000L
            val event = tracker.observe("q1", songA, pos, playing = true)
            if (event != null) recorded = event
        }
        assertNotNull(recorded)
        assertEquals(songA.durationMs, recorded!!.listenedMs)
    }

    @Test
    fun wrappedAggregatorRanksTopSongsAndSplitsMultiArtistCredits() {
        val records = listOf(
            MonthlyPlayRecord(202611, "path:a", "Song A", "Artist One", "Alb", playCount = 4, listenedMs = 400_000L, lastPlayedAtEpochMs = 100L),
            MonthlyPlayRecord(202612, "path:a", "Song A", "Artist One", "Alb", playCount = 3, listenedMs = 300_000L, lastPlayedAtEpochMs = 200L),
            MonthlyPlayRecord(202612, "path:b", "Song B", "Artist One; Artist Two", "Alb2", playCount = 5, listenedMs = 1_000_000L, lastPlayedAtEpochMs = 300L),
            MonthlyPlayRecord(202612, "path:c", "Song C", "Artist Three", "Alb3", playCount = 2, listenedMs = 200_000L, lastPlayedAtEpochMs = 250L),
        )

        val summary = WrappedAggregator.aggregate(records)
        assertEquals(14, summary.totalPlays)
        assertEquals(1_900_000L, summary.totalListenedMs)
        assertEquals(3, summary.uniqueSongs)
        assertEquals(3, summary.uniqueArtists)

        assertEquals(listOf("Song A", "Song B", "Song C"), summary.topSongs.map { it.title })
        assertEquals(listOf(7, 5, 2), summary.topSongs.map { it.playCount })

        assertEquals(listOf("Artist One", "Artist Two", "Artist Three"), summary.topArtists.map { it.artist })
        assertEquals(listOf(12, 5, 2), summary.topArtists.map { it.playCount })
        assertEquals(2, summary.topArtists.first().uniqueSongs)
    }

    @Test
    fun skippedTracksCsvExportsAllRowsWithRfc4180Escaping() {
        val rows = listOf(
            SkippedTrackCsvRow(
                rank = 1,
                earlySkipCount = 12,
                firstHalfSkipCount = 19,
                playCount = 0,
                title = "Hello, \"World\"",
                artist = "Artist One; Artist Two",
                album = "Album\nLine2",
                filename = "01 Hello.mp3",
                canonicalPath = "Music/Artist One/01 Hello.mp3",
                playlists = listOf("Favorites.m3u", "Car, Drive.m3u"),
                lastSkippedAtIso = "2026-12-20T07:00:00Z",
                inLibrary = true,
            ),
            SkippedTrackCsvRow(
                rank = 2,
                earlySkipCount = 1,
                firstHalfSkipCount = 3,
                playCount = 3,
                title = "Plain Song",
                artist = "Solo",
                album = "Record",
                filename = "plain.mp3",
                canonicalPath = "Music/Solo/plain.mp3",
                playlists = emptyList(),
                lastSkippedAtIso = "2026-12-19T12:30:00Z",
                inLibrary = false,
            ),
        )

        val csv = ListeningStatsCsv.formatSkippedTracks(rows)
        val expected = listOf(
            "rank,early_skip_count,first_half_skip_count,play_count,title,artist,album,filename,canonical_path,playlists,last_skipped_at,in_library",
            "1,12,19,0,\"Hello, \"\"World\"\"\",Artist One; Artist Two,\"Album\nLine2\",01 Hello.mp3,Music/Artist One/01 Hello.mp3,\"Favorites.m3u; Car, Drive.m3u\",2026-12-20T07:00:00Z,true",
            "2,1,3,3,Plain Song,Solo,Record,plain.mp3,Music/Solo/plain.mp3,,2026-12-19T12:30:00Z,false",
        ).joinToString("\n") + "\n"

        assertEquals(expected, csv)
    }
}
