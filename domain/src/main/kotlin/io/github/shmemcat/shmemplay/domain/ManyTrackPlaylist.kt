package io.github.shmemcat.shmemplay.domain

import java.util.Locale

/**
 * Membership edits preserve playlist order and intentional duplicates. Adding an existing
 * member is a no-op; removing membership must remove every occurrence.
 */
object ManyTrackBatchOperationPlannerV2 {
    fun plan(
        action: BatchAction,
        canonicalNormalizedTrackPaths: List<String>,
        targets: List<BatchTargetInput>,
    ): BatchOperationPlan {
        require(targets.map { it.documentIdentity }.distinct().size == targets.size) {
            "duplicate-document-identity"
        }
        val normalizedPaths = canonicalNormalizedTrackPaths
            .map { path ->
                require(path.isNotBlank()) { "track-path-is-blank" }
                require(PhonePathV1.normalize(path) == path) { "track-path-is-not-canonical" }
                path
            }
            .distinctBy(::pathKey)
        require(normalizedPaths.isNotEmpty()) { "no-track-paths" }

        val generatedPaths = normalizedPaths.map(CanonicalAbsolutePrimaryPathPlan::generate)
        val generatedKeys = normalizedPaths.map { it.lowercase(Locale.ROOT) }
        val selectedKeys = generatedKeys.toCollection(linkedSetOf())
        val operationLabel = if (generatedPaths.size == 1) {
            generatedPaths.single()
        } else {
            "${generatedPaths.first()} (+${generatedPaths.size - 1})"
        }
        val decisions = targets.map { target ->
            val profile = CanonicalGoneMadProfileV1.validate(target.originalBytes)
            if (!profile.writable) {
                BatchTargetDecision.Ineligible(
                    target.documentIdentity,
                    target.displayName,
                    profile.reasons.map(CanonicalIneligibility::code),
                )
            } else {
                // CanonicalGoneMadProfileV1 already proved every path is PRIMARY_STORAGE_ROOT + canonical relative path.
                val entryKeys = profile.paths.map { it.substring(PRIMARY_STORAGE_ROOT.length).lowercase(Locale.ROOT) }
                val originalIndexes = entryKeys.indices.filter { index -> entryKeys[index] in selectedKeys }
                val expectedPaths = when (action) {
                    BatchAction.ADD_ONE -> {
                        val existingKeys = entryKeys.toHashSet()
                        val toAppend = generatedPaths.indices
                            .filter { generatedKeys[it] !in existingKeys }
                            .map(generatedPaths::get)
                        if (toAppend.isEmpty()) profile.paths else profile.paths + toAppend
                    }
                    BatchAction.REMOVE_ALL -> {
                        if (originalIndexes.isEmpty()) {
                            profile.paths
                        } else {
                            profile.paths.filterIndexed { index, _ -> entryKeys[index] !in selectedKeys }
                        }
                    }
                }
                if (expectedPaths === profile.paths) {
                    BatchTargetDecision.Skip(
                        target.documentIdentity,
                        target.displayName,
                        if (action == BatchAction.ADD_ONE) "all-already-present" else "all-already-absent",
                    )
                } else {
                    val expectedOccurrenceCount = when (action) {
                        BatchAction.ADD_ONE -> originalIndexes.size + (expectedPaths.size - profile.paths.size)
                        BatchAction.REMOVE_ALL -> 0
                    }
                    BatchTargetDecision.Change(
                        documentIdentity = target.documentIdentity,
                        displayName = target.displayName,
                        originalBytes = target.originalBytes.copyOf(),
                        expectedBytes = M3uWriterV1.write(expectedPaths),
                        generatedPath = operationLabel,
                        originalOccurrenceIndexes = originalIndexes,
                        expectedOccurrenceCount = expectedOccurrenceCount,
                    )
                }
            }
        }
        return BatchOperationPlan(action, operationLabel, decisions)
    }

    private fun pathKey(path: String): String =
        PhonePathV1.normalize(path).orEmpty().lowercase(Locale.ROOT)
}

enum class RecipeMatch { ALL, ANY }

data class PlaylistRule(
    val playlistIdentity: String,
    val mustBePresent: Boolean,
)

data class PlaylistRecipe(
    val name: String,
    val match: RecipeMatch,
    val rules: List<PlaylistRule>,
)

sealed interface RecipeEvaluation {
    data class Success(val trackIdentities: Set<String>) : RecipeEvaluation
    data class UnknownSources(val playlistIdentities: Set<String>) : RecipeEvaluation
}

object PlaylistRecipeEvaluatorV1 {
    fun evaluate(
        allTrackIdentities: Set<String>,
        memberships: Map<String, Set<String>>,
        recipe: PlaylistRecipe,
    ): RecipeEvaluation {
        val unknown = recipe.rules.map(PlaylistRule::playlistIdentity)
            .filterNot(memberships::containsKey)
            .toSet()
        if (unknown.isNotEmpty()) return RecipeEvaluation.UnknownSources(unknown)
        if (recipe.rules.isEmpty()) return RecipeEvaluation.Success(emptySet())

        val result = allTrackIdentities.filterTo(linkedSetOf()) { track ->
            val matches = recipe.rules.map { rule ->
                val present = track in checkNotNull(memberships[rule.playlistIdentity])
                if (rule.mustBePresent) present else !present
            }
            when (recipe.match) {
                RecipeMatch.ALL -> matches.all { it }
                RecipeMatch.ANY -> matches.any { it }
            }
        }
        return RecipeEvaluation.Success(result)
    }
}
