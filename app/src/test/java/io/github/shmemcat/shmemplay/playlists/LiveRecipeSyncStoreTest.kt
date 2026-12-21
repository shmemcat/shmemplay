package io.github.shmemcat.shmemplay.playlists

import android.net.Uri
import io.github.shmemcat.shmemplay.domain.PlaylistRuleNode
import io.github.shmemcat.shmemplay.domain.RecipeMatch
import io.github.shmemcat.shmemplay.domain.RuleField
import io.github.shmemcat.shmemplay.domain.RuleOperator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LiveRecipeSyncStoreTest {

    private fun playlist(name: String, uri: String) = PlaylistSnapshot(
        document = PlaylistDocument(Uri.parse(uri), name, "audio/x-mpegurl"),
        entries = emptyList(),
    )

    @Test
    fun roundTripsPortableRecipesAndResolvesSourceNamesAcrossUris() {
        val favSource = playlist("Favorites.m3u", "content://tree/doc/fav-1")
        val localRecipe = LocalPlaylistRecipe(
            id = "rec-1",
            name = "Rock Favorites",
            rule = PlaylistRuleNode.Group(
                RecipeMatch.ALL,
                listOf(
                    PlaylistRuleNode.Membership(favSource.document.uri.toString(), present = true),
                    PlaylistRuleNode.Metadata(RuleField.GENRE, RuleOperator.CONTAINS, listOf("Rock")),
                ),
            ),
            live = true,
            excludeDuplicates = true,
        )

        val encoded = LiveRecipeSyncStore.encodePortable(listOf(localRecipe), listOf(favSource), nowEpochMs = 1000L)

        // Simulate restoring/syncing on another device where Favorites.m3u has a different SAF URI
        val newFavSource = playlist("Favorites.m3u", "content://tree/doc/fav-999")
        val decoded = LiveRecipeSyncStore.decodePortable(encoded, listOf(newFavSource))
        assertEquals(1, decoded.size)
        val group = decoded.single().recipe.rule as PlaylistRuleNode.Group
        val membership = group.children[0] as PlaylistRuleNode.Membership
        assertEquals("content://tree/doc/fav-999", membership.source)
        assertTrue(membership.present)
    }

    @Test
    fun mergesMusicBeeAutoRecipesWithoutOverwritingPhoneUserRecipes() {
        val userRecipe = LocalPlaylistRecipe(
            id = "user-1",
            name = "My Mix",
            rule = PlaylistRuleNode.Group(
                RecipeMatch.ALL,
                listOf(PlaylistRuleNode.Metadata(RuleField.ARTIST, RuleOperator.IS, listOf("Daft Punk"))),
            ),
        )
        val oldMb = LocalPlaylistRecipe(
            id = "mb-auto:jazz",
            name = "Jazz Auto",
            rule = PlaylistRuleNode.Group(
                RecipeMatch.ALL,
                listOf(PlaylistRuleNode.Metadata(RuleField.GENRE, RuleOperator.IS, listOf("Jazz"))),
            ),
        )
        val updatedMb = oldMb.copy(
            rule = PlaylistRuleNode.Group(
                RecipeMatch.ALL,
                listOf(PlaylistRuleNode.Metadata(RuleField.GENRE, RuleOperator.CONTAINS, listOf("Jazz"))),
            ),
        )
        val newMb = LocalPlaylistRecipe(
            id = "mb-auto:ambient",
            name = "Ambient Auto",
            rule = PlaylistRuleNode.Group(
                RecipeMatch.ALL,
                listOf(PlaylistRuleNode.Metadata(RuleField.GENRE, RuleOperator.IS, listOf("Ambient"))),
            ),
        )

        val merge = LiveRecipeSyncStore.merge(
            local = listOf(userRecipe, oldMb),
            remote = listOf(
                SyncedLiveRecipe(updatedMb, origin = LiveRecipeSyncStore.ORIGIN_MUSICBEE_AUTO),
                SyncedLiveRecipe(newMb, origin = LiveRecipeSyncStore.ORIGIN_MUSICBEE_AUTO),
            ),
        )

        assertTrue(merge.localChanged)
        assertTrue(merge.shouldWriteSidecar)
        assertEquals(3, merge.merged.size)
        assertEquals(userRecipe, merge.merged.first { it.id == "user-1" })
        assertEquals(updatedMb, merge.merged.first { it.id == "mb-auto:jazz" })
        assertEquals(newMb, merge.merged.first { it.id == "mb-auto:ambient" })

        // Merging identical sets yields no change
        val stable = LiveRecipeSyncStore.merge(
            local = merge.merged,
            remote = merge.merged.map { SyncedLiveRecipe(it) },
        )
        assertFalse(stable.localChanged)
        assertFalse(stable.shouldWriteSidecar)
    }

    @Test
    fun authoritativeRestoreReplacesModifiedPhoneAuthoredRecipesAndRequestsSidecarClear() {
        val brokenLocal = LocalPlaylistRecipe(
            id = "user-1",
            name = "My Mix",
            rule = PlaylistRuleNode.Group(
                RecipeMatch.ALL,
                listOf(PlaylistRuleNode.Metadata(RuleField.ARTIST, RuleOperator.IS, listOf("Wrong Artist"))),
            ),
        )
        val restoredJson = """
            {
              "format": "shmemplay-live-recipes",
              "version": 1,
              "updatedAtEpochMs": 2000,
              "authoritative": true,
              "recipes": [
                {
                  "id": "user-1",
                  "name": "My Mix",
                  "live": true,
                  "excludeDuplicates": true,
                  "origin": "shmemplay",
                  "rule": {
                    "match": "ALL",
                    "children": [
                      { "field": "ARTIST", "operator": "IS", "values": ["Daft Punk"] }
                    ]
                  }
                }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val decoded = LiveRecipeSyncStore.decodePortableDocument(restoredJson, emptyList())
        assertTrue(decoded.authoritative)
        val merge = LiveRecipeSyncStore.merge(listOf(brokenLocal), decoded.recipes, authoritative = decoded.authoritative)
        assertTrue(merge.localChanged)
        assertTrue(merge.shouldWriteSidecar)
        val restored = merge.merged.single()
        val artistRule = (restored.rule as PlaylistRuleNode.Group).children.single() as PlaylistRuleNode.Metadata
        assertEquals(listOf("Daft Punk"), artistRule.values)
    }
}
