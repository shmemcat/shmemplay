package io.github.shmemcat.shmemplay.storage

import android.net.Uri
import io.github.shmemcat.shmemplay.domain.PlaylistRuleNode
import io.github.shmemcat.shmemplay.domain.RecipeMatch
import io.github.shmemcat.shmemplay.domain.ReplayGainMode
import io.github.shmemcat.shmemplay.domain.RuleField
import io.github.shmemcat.shmemplay.domain.RuleOperator
import io.github.shmemcat.shmemplay.persistence.TrackMonthlyPlayEntity
import io.github.shmemcat.shmemplay.persistence.TrackSkipStatEntity
import io.github.shmemcat.shmemplay.player.AppearancePreferences
import io.github.shmemcat.shmemplay.player.AudioEqPreferences
import io.github.shmemcat.shmemplay.player.AudioOutputCategory
import io.github.shmemcat.shmemplay.player.EqProfile
import io.github.shmemcat.shmemplay.player.HeadsetPreferences
import io.github.shmemcat.shmemplay.player.ListeningStatsBackupSnapshot
import io.github.shmemcat.shmemplay.player.QueueBook
import io.github.shmemcat.shmemplay.player.QueueTrack
import io.github.shmemcat.shmemplay.player.ReplayGainPreferences
import io.github.shmemcat.shmemplay.playlists.LocalPlaylistRecipe
import io.github.shmemcat.shmemplay.playlists.PlaylistDocument
import io.github.shmemcat.shmemplay.playlists.PlaylistSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocalStateBackupManagerTest {

    @Test
    fun archiveRoundTripsQueuesRecipesStatsAndSettings() {
        val track = QueueTrack(
            id = "external_primary:101",
            uri = "content://media/external/audio/media/101",
            title = "Midnight City",
            artist = "M83",
            album = "Hurry Up, We're Dreaming",
            genre = "Synthpop",
            durationMs = 243_000L,
            filename = "02 Midnight City.mp3",
            relativePath = "Music/M83/",
        )
        val book = QueueBook().create("q1", "Driving", listOf(track), track.id)
        val recipe = LocalPlaylistRecipe(
            id = "rec-1",
            name = "Late Night Synth",
            rule = PlaylistRuleNode.Group(
                RecipeMatch.ALL,
                listOf(PlaylistRuleNode.Metadata(RuleField.GENRE, RuleOperator.IS, listOf("Synthpop"))),
            ),
            live = true,
            excludeDuplicates = true,
        )
        val stats = ListeningStatsBackupSnapshot(
            monthlyPlays = listOf(
                TrackMonthlyPlayEntity(202612, "music/m83/02 midnight city.mp3", "Midnight City", "M83", "Hurry Up", 7, 1_700_000L, 1_700_000_000_000L),
            ),
            skips = listOf(
                TrackSkipStatEntity("music/other.mp3", "Skip Me", "Artist", "Album", skipCount = 3, firstHalfSkipCount = 7, lastSkippedAtEpochMs = 1_700_000_000_100L),
            ),
            skipCounterSinceEpochMs = 1_690_000_000_000L,
        )
        val btProfile = EqProfile(
            id = "bt:sony wh-1000xm5",
            label = "Bluetooth: Sony WH-1000XM5",
            presetName = "Bass Boost",
            bandGainsDb = EqProfile.PRESETS.getValue("Bass Boost"),
            preGainDb = -1.5f,
        )
        val audioEq = AudioEqPreferences(
            enabled = true,
            autoSwitchByOutput = true,
            manualProfileId = AudioOutputCategory.SPEAKER.key,
            profiles = AudioEqPreferences.defaultProfiles() + (btProfile.id to btProfile),
        )
        val replayGain = ReplayGainPreferences(
            enabled = true,
            mode = ReplayGainMode.SMART,
            preampDb = 1.5f,
            fallbackGainDb = -2.0f,
            preventClipping = true,
        )
        val headset = HeadsetPreferences(
            pauseOnDisconnect = true,
            resumeBluetooth = true,
            resumeWired = false,
            preventAutoplay = true,
            doublePress = "Next",
            triplePress = "Previous",
        )
        val appearance = AppearancePreferences(tintNowPlayingFromArtwork = true)
        val folders = setOf("Music", "Lossless")

        val zipBytes = ByteArrayOutputStream()
        val summary = LocalStateBackupManager.writeArchive(
            output = zipBytes,
            queueBook = book,
            recipes = listOf(recipe),
            stats = stats,
            headset = headset,
            replayGain = replayGain,
            audioEq = audioEq,
            appearance = appearance,
            libraryFolders = folders,
            nowEpochMs = 1_766_280_000_000L,
        )
        assertEquals(1, summary.queueCount)
        assertEquals(1, summary.recipeCount)
        assertEquals(1, summary.monthlyPlayCount)
        assertEquals(1, summary.skipStatCount)
        assertEquals(4, summary.eqProfileCount)

        val parsed = LocalStateBackupManager.inspectArchive(ByteArrayInputStream(zipBytes.toByteArray()))
        assertEquals(book.queues.size, parsed.queueBook.queues.size)
        assertEquals("Driving", parsed.queueBook.queues.single().name)
        assertEquals(listOf(recipe), parsed.recipes)
        assertEquals(stats, parsed.listeningStats)
        assertEquals(headset, parsed.headset)
        assertEquals(replayGain, parsed.replayGain)
        assertEquals(audioEq.enabled, parsed.audioEq.enabled)
        assertTrue(btProfile.id in parsed.audioEq.profiles)
        assertEquals(-1.5f, parsed.audioEq.profiles.getValue(btProfile.id).preGainDb, 1e-4f)
        assertEquals(appearance, parsed.appearance)
        assertEquals(folders, parsed.libraryFolders)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCorruptOrNonBackupArchive() {
        LocalStateBackupManager.inspectArchive(ByteArrayInputStream("not a zip".toByteArray()))
    }

    @Test
    fun backupPreservesRecipeMembershipSourceNameAcrossDevices() {
        val oldFav = PlaylistSnapshot(
            PlaylistDocument(Uri.parse("content://old-phone/tree/doc/fav"), "Favorites.m3u", "audio/x-mpegurl"),
            emptyList(),
        )
        val newFav = PlaylistSnapshot(
            PlaylistDocument(Uri.parse("content://new-phone/tree/doc/fav-99"), "Favorites.m3u", "audio/x-mpegurl"),
            emptyList(),
        )
        val recipe = LocalPlaylistRecipe(
            id = "rec-cross",
            name = "Fav Rock",
            rule = PlaylistRuleNode.Group(
                RecipeMatch.ALL,
                listOf(PlaylistRuleNode.Membership(oldFav.document.uri.toString(), present = true)),
            ),
            excludeDuplicates = false,
        )
        val zipBytes = ByteArrayOutputStream()
        LocalStateBackupManager.writeArchive(
            output = zipBytes,
            queueBook = QueueBook(),
            recipes = listOf(recipe),
            stats = ListeningStatsBackupSnapshot(emptyList(), emptyList(), null),
            headset = HeadsetPreferences(),
            replayGain = ReplayGainPreferences(),
            audioEq = AudioEqPreferences(),
            appearance = AppearancePreferences(),
            libraryFolders = null,
            playlistSnapshots = listOf(oldFav),
        )
        val restored = LocalStateBackupManager.inspectArchive(
            ByteArrayInputStream(zipBytes.toByteArray()),
            playlistSnapshots = listOf(newFav),
        )
        val restoredRecipe = restored.recipes.single()
        val membership = (restoredRecipe.rule as PlaylistRuleNode.Group).children.single() as PlaylistRuleNode.Membership
        assertEquals("content://new-phone/tree/doc/fav-99", membership.source)
        assertEquals(false, restoredRecipe.excludeDuplicates)
    }
}
