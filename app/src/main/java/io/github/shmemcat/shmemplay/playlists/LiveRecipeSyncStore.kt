package io.github.shmemcat.shmemplay.playlists

import io.github.shmemcat.shmemplay.domain.PlaylistRuleNode
import io.github.shmemcat.shmemplay.domain.RecipeMatch
import io.github.shmemcat.shmemplay.domain.RuleField
import io.github.shmemcat.shmemplay.domain.RuleOperator
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class SyncedLiveRecipe(
    val recipe: LocalPlaylistRecipe,
    val origin: String = LiveRecipeSyncStore.ORIGIN_SHMEMPLAY,
    val updatedAtEpochMs: Long = 0L,
)

data class DecodedLiveRecipesDocument(
    val recipes: List<SyncedLiveRecipe>,
    val authoritative: Boolean = false,
)

data class LiveRecipeMergeResult(
    val merged: List<LocalPlaylistRecipe>,
    val localChanged: Boolean,
    val shouldWriteSidecar: Boolean,
)

/**
 * Shared portable JSON codec for shmemplay-recipes.json, stored alongside .m3u files
 * in the playlist folder so Shmembee can back up recipes and push translated MusicBee Auto-Playlists.
 */
object LiveRecipeSyncStore {
    const val SIDECAR_FILE_NAME = "shmemplay-recipes.json"
    const val FORMAT_ID = "shmemplay-live-recipes"
    const val FORMAT_VERSION = 1
    const val ORIGIN_SHMEMPLAY = "shmemplay"
    const val ORIGIN_MUSICBEE_AUTO = "musicbee-auto"

    fun encodePortable(
        recipes: List<LocalPlaylistRecipe>,
        playlists: List<PlaylistSnapshot>,
        nowEpochMs: Long = System.currentTimeMillis(),
        originsById: Map<String, String> = emptyMap(),
    ): ByteArray {
        val nameByUri = playlists.associate { it.document.uri.toString() to it.document.displayName }
        val array = JSONArray()
        recipes.forEach { recipe ->
            array.put(
                JSONObject()
                    .put("id", recipe.id)
                    .put("name", recipe.name)
                    .put("live", recipe.live)
                    .put("excludeDuplicates", recipe.excludeDuplicates)
                    .put("origin", originsById[recipe.id] ?: if (recipe.id.startsWith("mb-auto:")) ORIGIN_MUSICBEE_AUTO else ORIGIN_SHMEMPLAY)
                    .put("updatedAtEpochMs", nowEpochMs)
                    .put("rule", encodePortableRule(recipe.rule, nameByUri)),
            )
        }
        val root = JSONObject()
            .put("format", FORMAT_ID)
            .put("version", FORMAT_VERSION)
            .put("updatedAtEpochMs", nowEpochMs)
            .put("authoritative", false)
            .put("recipes", array)
        return (root.toString(2) + "\n").toByteArray(Charsets.UTF_8)
    }

    fun decodePortable(
        bytes: ByteArray,
        playlists: List<PlaylistSnapshot>,
    ): List<SyncedLiveRecipe> = decodePortableDocument(bytes, playlists).recipes

    fun decodePortableDocument(
        bytes: ByteArray,
        playlists: List<PlaylistSnapshot>,
    ): DecodedLiveRecipesDocument {
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        require(root.optString("format") == FORMAT_ID) { "Unrecognized live recipes format." }
        require(root.optInt("version", -1) == FORMAT_VERSION) { "Unsupported live recipes version." }
        val authoritative = root.optBoolean("authoritative", false)
        val uriByName = buildMap {
            playlists.forEach { snapshot ->
                val uri = snapshot.document.uri.toString()
                val full = snapshot.document.displayName.lowercase(Locale.ROOT)
                put(full, uri)
                put(full.substringBeforeLast('.'), uri)
            }
        }
        val array = root.optJSONArray("recipes") ?: JSONArray()
        val decoded = buildList(array.length()) {
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                val ruleObj = obj.optJSONObject("rule") ?: continue
                if (id.isEmpty() || name.isEmpty()) continue
                val rule = decodePortableRule(ruleObj, uriByName)
                add(
                    SyncedLiveRecipe(
                        recipe = LocalPlaylistRecipe(
                            id = id,
                            name = name,
                            rule = rule,
                            live = obj.optBoolean("live", true),
                            excludeDuplicates = obj.optBoolean("excludeDuplicates", true),
                        ),
                        origin = obj.optString("origin", ORIGIN_SHMEMPLAY).ifBlank { ORIGIN_SHMEMPLAY },
                        updatedAtEpochMs = obj.optLong("updatedAtEpochMs", 0L),
                    ),
                )
            }
        }
        return DecodedLiveRecipesDocument(recipes = decoded, authoritative = authoritative)
    }

    fun merge(
        local: List<LocalPlaylistRecipe>,
        remote: List<SyncedLiveRecipe>,
        authoritative: Boolean = false,
    ): LiveRecipeMergeResult {
        if (authoritative) {
            val restored = remote.map { it.recipe }
            return LiveRecipeMergeResult(
                merged = restored,
                localChanged = restored != local,
                // Always clear authoritative=true in the sidecar after applying a restore
                shouldWriteSidecar = true,
            )
        }
        val result = local.toMutableList()
        var localChanged = false

        remote.forEach { synced ->
            val remoteRecipe = synced.recipe
            val indexById = result.indexOfFirst { it.id == remoteRecipe.id }
            if (indexById >= 0) {
                val existing = result[indexById]
                val isMusicBeeManaged = synced.origin == ORIGIN_MUSICBEE_AUTO || remoteRecipe.id.startsWith("mb-auto:")
                if (isMusicBeeManaged && existing != remoteRecipe) {
                    result[indexById] = remoteRecipe
                    localChanged = true
                }
            } else {
                val indexByName = result.indexOfFirst { it.name.equals(remoteRecipe.name, ignoreCase = true) }
                if (indexByName < 0) {
                    result.add(remoteRecipe)
                    localChanged = true
                }
            }
        }

        val remoteIds = remote.mapTo(hashSetOf()) { it.recipe.id }
        val remoteById = remote.associateBy { it.recipe.id }
        val sidecarMissingOrStale = result.any { localRecipe ->
            val r = remoteById[localRecipe.id]
            r == null || r.recipe != localRecipe
        } || result.size != remoteIds.size

        return LiveRecipeMergeResult(
            merged = result,
            localChanged = localChanged,
            shouldWriteSidecar = sidecarMissingOrStale,
        )
    }

    private fun encodePortableRule(rule: PlaylistRuleNode, nameByUri: Map<String, String>): JSONObject = when (rule) {
        is PlaylistRuleNode.Membership -> JSONObject()
            .put("source", rule.source)
            .apply {
                nameByUri[rule.source]?.let { put("sourceName", it) }
            }
            .put("present", rule.present)
        is PlaylistRuleNode.Metadata -> JSONObject()
            .put("field", rule.field.name)
            .put("operator", rule.operator.name)
            .put("values", JSONArray(rule.values))
        is PlaylistRuleNode.Group -> JSONObject()
            .put("match", rule.match.name)
            .put("children", JSONArray().apply { rule.children.forEach { put(encodePortableRule(it, nameByUri)) } })
    }

    private fun decodePortableRule(json: JSONObject, uriByName: Map<String, String>, depth: Int = 0): PlaylistRuleNode {
        require(depth <= 8)
        return when {
            !json.isNull("source") || !json.isNull("sourceName") -> {
                val rawSource = json.optString("source", "")
                val sourceName = json.optString("sourceName", "").trim()
                val resolved = if (sourceName.isNotEmpty()) {
                    uriByName[sourceName.lowercase(Locale.ROOT)]
                        ?: uriByName[sourceName.substringBeforeLast('.').lowercase(Locale.ROOT)]
                        ?: rawSource.ifBlank { sourceName }
                } else {
                    rawSource
                }
                PlaylistRuleNode.Membership(resolved, json.optBoolean("present", true))
            }
            json.has("field") -> {
                val valuesArr = json.optJSONArray("values") ?: JSONArray()
                PlaylistRuleNode.Metadata(
                    field = RuleField.valueOf(json.getString("field")),
                    operator = RuleOperator.valueOf(json.getString("operator")),
                    values = List(valuesArr.length()) { valuesArr.getString(it) },
                )
            }
            else -> {
                val childrenArr = json.getJSONArray("children")
                require(childrenArr.length() <= 256)
                PlaylistRuleNode.Group(
                    match = RecipeMatch.valueOf(json.getString("match")),
                    children = List(childrenArr.length()) { decodePortableRule(childrenArr.getJSONObject(it), uriByName, depth + 1) },
                )
            }
        }
    }
}
