package io.github.shmemcat.shmemplay.storage

import android.content.Context
import io.github.shmemcat.shmemplay.domain.ReplayGainMode
import io.github.shmemcat.shmemplay.persistence.TrackMonthlyPlayEntity
import io.github.shmemcat.shmemplay.persistence.TrackSkipStatEntity
import io.github.shmemcat.shmemplay.player.AppearancePreferences
import io.github.shmemcat.shmemplay.player.AppearanceSettings
import io.github.shmemcat.shmemplay.player.AudioEqPreferences
import io.github.shmemcat.shmemplay.player.AudioOutputCategory
import io.github.shmemcat.shmemplay.player.AudioProfileSettings
import io.github.shmemcat.shmemplay.player.EqProfile
import io.github.shmemcat.shmemplay.player.HeadsetPreferences
import io.github.shmemcat.shmemplay.player.HeadsetSettings
import io.github.shmemcat.shmemplay.player.ListeningStatsBackupSnapshot
import io.github.shmemcat.shmemplay.player.ListeningStatsRepository
import io.github.shmemcat.shmemplay.player.PlayerRepository
import io.github.shmemcat.shmemplay.player.QueueBook
import io.github.shmemcat.shmemplay.player.QueueCodec
import io.github.shmemcat.shmemplay.player.ReplayGainPreferences
import io.github.shmemcat.shmemplay.player.ReplayGainSettings
import io.github.shmemcat.shmemplay.playlists.LiveRecipeSyncStore
import io.github.shmemcat.shmemplay.playlists.LocalPlaylistRecipe
import io.github.shmemcat.shmemplay.playlists.LocalPlaylistRecipes
import io.github.shmemcat.shmemplay.playlists.PlaylistSnapshot
import io.github.shmemcat.shmemplay.playlists.PlaylistTreeGrantState
import io.github.shmemcat.shmemplay.playlists.PlaylistTreeSettings
import io.github.shmemcat.shmemplay.playlists.SafPlaylistTreeService
import io.github.shmemcat.shmemplay.settings.LibraryFolderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class LocalStateBackupSummary(
    val createdAtEpochMs: Long,
    val queueCount: Int,
    val recipeCount: Int,
    val monthlyPlayCount: Int,
    val skipStatCount: Int,
    val eqProfileCount: Int,
)

data class ParsedLocalStateBackup(
    val summary: LocalStateBackupSummary,
    val queueBook: QueueBook,
    val recipes: List<LocalPlaylistRecipe>,
    val listeningStats: ListeningStatsBackupSnapshot,
    val headset: HeadsetPreferences,
    val replayGain: ReplayGainPreferences,
    val audioEq: AudioEqPreferences,
    val appearance: AppearancePreferences,
    val libraryFolders: Set<String>?,
)

/**
 * Exports and restores shmemplay's full local state (saved queues, live playlist recipes,
 * listening statistics, and all player/audio/folder settings) as a self-contained ZIP archive.
 */
object LocalStateBackupManager {
    private const val FORMAT_ID = "shmemplay-local-state-backup"
    private const val FORMAT_VERSION = 1
    private const val MAX_ENTRY_BYTES = 32 * 1024 * 1024 // 32 MiB guard per ZIP entry

    private const val ENTRY_MANIFEST = "manifest.json"
    private const val ENTRY_QUEUES = "queues.bin"
    private const val ENTRY_RECIPES = "recipes.json"
    private const val ENTRY_STATS = "listening-stats.json"
    private const val ENTRY_SETTINGS = "settings.json"

    suspend fun exportToStream(
        context: Context,
        playerRepository: PlayerRepository?,
        output: OutputStream,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): LocalStateBackupSummary = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val queueBook = playerRepository?.snapshotBook() ?: QueueBook()
        val recipes = LocalPlaylistRecipes(appContext).load()
        val playlistSnapshots = discoverPlaylistSnapshots(appContext)
        val stats = ListeningStatsRepository.get(appContext).exportSnapshot()
        val headset = HeadsetSettings(appContext).load()
        val replayGain = ReplayGainSettings(appContext).load()
        val audioEq = AudioProfileSettings(appContext).load()
        val appearance = AppearanceSettings(appContext).load()
        val folders = LibraryFolderSettings(appContext).load()

        writeArchive(
            output = output,
            queueBook = queueBook,
            recipes = recipes,
            stats = stats,
            headset = headset,
            replayGain = replayGain,
            audioEq = audioEq,
            appearance = appearance,
            libraryFolders = folders,
            nowEpochMs = nowEpochMs,
            playlistSnapshots = playlistSnapshots,
        )
    }

    internal fun writeArchive(
        output: OutputStream,
        queueBook: QueueBook,
        recipes: List<LocalPlaylistRecipe>,
        stats: ListeningStatsBackupSnapshot,
        headset: HeadsetPreferences,
        replayGain: ReplayGainPreferences,
        audioEq: AudioEqPreferences,
        appearance: AppearancePreferences,
        libraryFolders: Set<String>?,
        nowEpochMs: Long = System.currentTimeMillis(),
        playlistSnapshots: List<PlaylistSnapshot> = emptyList(),
    ): LocalStateBackupSummary {
        val summary = LocalStateBackupSummary(
            createdAtEpochMs = nowEpochMs,
            queueCount = queueBook.queues.size,
            recipeCount = recipes.size,
            monthlyPlayCount = stats.monthlyPlays.size,
            skipStatCount = stats.skips.size,
            eqProfileCount = audioEq.profiles.size,
        )
        val manifestJson = JSONObject()
            .put("format", FORMAT_ID)
            .put("version", FORMAT_VERSION)
            .put("createdAtEpochMs", nowEpochMs)
            .put(
                "counts",
                JSONObject()
                    .put("queues", summary.queueCount)
                    .put("recipes", summary.recipeCount)
                    .put("monthlyPlays", summary.monthlyPlayCount)
                    .put("skipStats", summary.skipStatCount)
                    .put("eqProfiles", summary.eqProfileCount),
            )
            .toString(2)

        val queueBytes = ByteArrayOutputStream().also { QueueCodec.write(queueBook, it) }.toByteArray()
        val recipesBytes = LiveRecipeSyncStore.encodePortable(recipes, playlistSnapshots, nowEpochMs)
        val statsJson = encodeStats(stats).toString(2)
        val settingsJson = encodeSettings(headset, replayGain, audioEq, appearance, libraryFolders).toString(2)

        ZipOutputStream(output.buffered()).use { zip ->
            zip.putBytes(ENTRY_MANIFEST, manifestJson.toByteArray(Charsets.UTF_8))
            zip.putBytes(ENTRY_QUEUES, queueBytes)
            zip.putBytes(ENTRY_RECIPES, recipesBytes)
            zip.putBytes(ENTRY_STATS, statsJson.toByteArray(Charsets.UTF_8))
            zip.putBytes(ENTRY_SETTINGS, settingsJson.toByteArray(Charsets.UTF_8))
        }
        return summary
    }

    fun inspectArchive(
        input: InputStream,
        playlistSnapshots: List<PlaylistSnapshot> = emptyList(),
    ): ParsedLocalStateBackup {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(input.buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name
                    if (name in setOf(ENTRY_MANIFEST, ENTRY_QUEUES, ENTRY_RECIPES, ENTRY_STATS, ENTRY_SETTINGS)) {
                        entries[name] = readBounded(zip)
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }

        val manifestBytes = entries[ENTRY_MANIFEST]
            ?: throw IllegalArgumentException("This file is not a valid shmemplay backup (missing manifest).")
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        require(manifest.optString("format") == FORMAT_ID) {
            "Unrecognized backup format."
        }
        val version = manifest.optInt("version", -1)
        require(version == FORMAT_VERSION) {
            "Unsupported backup version ($version)."
        }
        val createdAt = manifest.optLong("createdAtEpochMs", 0L)

        val queueBytes = entries[ENTRY_QUEUES]
            ?: throw IllegalArgumentException("Backup is missing queues data.")
        val queueBook = QueueCodec.read(ByteArrayInputStream(queueBytes))

        val recipesBytes = entries[ENTRY_RECIPES]
            ?: throw IllegalArgumentException("Backup is missing live playlist recipes.")
        val recipesText = String(recipesBytes, Charsets.UTF_8).trim()
        val recipes = if (recipesText.startsWith("{")) {
            LiveRecipeSyncStore.decodePortable(recipesBytes, playlistSnapshots).map { it.recipe }
        } else {
            LocalPlaylistRecipes.decodeRecipesJson(JSONArray(recipesText))
        }
        recipes.forEach { recipe ->
            require(recipe.id.isNotBlank() && recipe.name.isNotBlank()) { "Backup contains an unnamed live recipe." }
        }

        val statsBytes = entries[ENTRY_STATS]
            ?: throw IllegalArgumentException("Backup is missing listening statistics.")
        val stats = decodeStats(JSONObject(String(statsBytes, Charsets.UTF_8)))

        val settingsBytes = entries[ENTRY_SETTINGS]
            ?: throw IllegalArgumentException("Backup is missing settings.")
        val decodedSettings = decodeSettings(JSONObject(String(settingsBytes, Charsets.UTF_8)))

        val summary = LocalStateBackupSummary(
            createdAtEpochMs = createdAt,
            queueCount = queueBook.queues.size,
            recipeCount = recipes.size,
            monthlyPlayCount = stats.monthlyPlays.size,
            skipStatCount = stats.skips.size,
            eqProfileCount = decodedSettings.audioEq.profiles.size,
        )
        return ParsedLocalStateBackup(
            summary = summary,
            queueBook = queueBook,
            recipes = recipes,
            listeningStats = stats,
            headset = decodedSettings.headset,
            replayGain = decodedSettings.replayGain,
            audioEq = decodedSettings.audioEq,
            appearance = decodedSettings.appearance,
            libraryFolders = decodedSettings.libraryFolders,
        )
    }

    suspend fun applyBackup(
        context: Context,
        playerRepository: PlayerRepository?,
        backup: ParsedLocalStateBackup,
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        HeadsetSettings(appContext).save(backup.headset)
        ReplayGainSettings(appContext).save(backup.replayGain)
        AudioProfileSettings(appContext).save(backup.audioEq)
        AppearanceSettings(appContext).save(backup.appearance)
        val folderSettings = LibraryFolderSettings(appContext)
        if (backup.libraryFolders != null) {
            folderSettings.save(backup.libraryFolders)
        } else {
            folderSettings.clear()
        }
        LocalPlaylistRecipes(appContext).replaceAll(backup.recipes)
        // Mirror restored recipes into shmemplay-recipes.json if a playlist folder grant exists so
        // the next playlist refresh does not resurrect deleted recipes from an older sidecar.
        runCatching {
            val grant = PlaylistTreeSettings(appContext).revalidate()
            if (grant is PlaylistTreeGrantState.Valid) {
                val treeService = SafPlaylistTreeService(appContext)
                val docs = treeService.discoverDirectChildren(grant.treeUri).getOrDefault(emptyList())
                val snapshots = docs.map { PlaylistSnapshot(it, emptyList()) }
                val encoded = LiveRecipeSyncStore.encodePortable(backup.recipes, snapshots)
                treeService.writeSidecarFile(grant.treeUri, LiveRecipeSyncStore.SIDECAR_FILE_NAME, encoded)
            }
        }
        ListeningStatsRepository.get(appContext).restoreSnapshot(backup.listeningStats)
        playerRepository?.restoreBook(backup.queueBook)
    }

    internal fun discoverPlaylistSnapshots(appContext: Context): List<PlaylistSnapshot> = runCatching {
        val grant = PlaylistTreeSettings(appContext).revalidate()
        if (grant is PlaylistTreeGrantState.Valid) {
            SafPlaylistTreeService(appContext)
                .discoverDirectChildren(grant.treeUri)
                .getOrDefault(emptyList())
                .map { PlaylistSnapshot(it, emptyList()) }
        } else {
            emptyList()
        }
    }.getOrDefault(emptyList())

    private fun ZipOutputStream.putBytes(name: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }

    private fun readBounded(stream: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            total += read
            require(total <= MAX_ENTRY_BYTES) { "Backup entry exceeds safe size limit." }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun encodeStats(stats: ListeningStatsBackupSnapshot): JSONObject {
        val plays = JSONArray()
        stats.monthlyPlays.forEach { row ->
            plays.put(
                JSONObject()
                    .put("yearMonth", row.yearMonth)
                    .put("trackKey", row.trackKey)
                    .put("title", row.title)
                    .put("artist", row.artist)
                    .put("album", row.album)
                    .put("playCount", row.playCount)
                    .put("listenedMs", row.listenedMs)
                    .put("lastPlayedAtEpochMs", row.lastPlayedAtEpochMs),
            )
        }
        val skips = JSONArray()
        stats.skips.forEach { row ->
            skips.put(
                JSONObject()
                    .put("trackKey", row.trackKey)
                    .put("title", row.title)
                    .put("artist", row.artist)
                    .put("album", row.album)
                    .put("skipCount", row.skipCount)
                    .put("firstHalfSkipCount", row.firstHalfSkipCount)
                    .put("lastSkippedAtEpochMs", row.lastSkippedAtEpochMs),
            )
        }
        return JSONObject()
            .put("skipCounterSinceEpochMs", stats.skipCounterSinceEpochMs ?: JSONObject.NULL)
            .put("monthlyPlays", plays)
            .put("skips", skips)
    }

    private fun decodeStats(obj: JSONObject): ListeningStatsBackupSnapshot {
        val since = if (obj.isNull("skipCounterSinceEpochMs")) null else obj.optLong("skipCounterSinceEpochMs").takeIf { it > 0L }
        val playsArray = obj.optJSONArray("monthlyPlays") ?: JSONArray()
        val plays = List(playsArray.length()) { i ->
            val item = playsArray.getJSONObject(i)
            TrackMonthlyPlayEntity(
                yearMonth = item.getInt("yearMonth"),
                trackKey = item.getString("trackKey"),
                title = item.optString("title"),
                artist = item.optString("artist"),
                album = item.optString("album"),
                playCount = item.optInt("playCount", 0).coerceAtLeast(0),
                listenedMs = item.optLong("listenedMs", 0L).coerceAtLeast(0L),
                lastPlayedAtEpochMs = item.optLong("lastPlayedAtEpochMs", 0L).coerceAtLeast(0L),
            )
        }
        val skipsArray = obj.optJSONArray("skips") ?: JSONArray()
        val skips = List(skipsArray.length()) { i ->
            val item = skipsArray.getJSONObject(i)
            val skipCount = item.optInt("skipCount", 0).coerceAtLeast(0)
            val firstHalfSkipCount = if (item.has("firstHalfSkipCount")) {
                item.optInt("firstHalfSkipCount", skipCount).coerceAtLeast(skipCount)
            } else {
                skipCount
            }
            TrackSkipStatEntity(
                trackKey = item.getString("trackKey"),
                title = item.optString("title"),
                artist = item.optString("artist"),
                album = item.optString("album"),
                skipCount = skipCount,
                firstHalfSkipCount = firstHalfSkipCount,
                lastSkippedAtEpochMs = item.optLong("lastSkippedAtEpochMs", 0L).coerceAtLeast(0L),
            )
        }
        return ListeningStatsBackupSnapshot(plays, skips, since)
    }

    private data class DecodedSettings(
        val headset: HeadsetPreferences,
        val replayGain: ReplayGainPreferences,
        val audioEq: AudioEqPreferences,
        val appearance: AppearancePreferences,
        val libraryFolders: Set<String>?,
    )

    private fun encodeSettings(
        headset: HeadsetPreferences,
        replayGain: ReplayGainPreferences,
        audioEq: AudioEqPreferences,
        appearance: AppearancePreferences,
        libraryFolders: Set<String>?,
    ): JSONObject {
        val profilesArray = JSONArray()
        audioEq.profiles.values.forEach { p ->
            val n = p.normalized()
            profilesArray.put(
                JSONObject()
                    .put("id", n.id)
                    .put("label", n.label)
                    .put("presetName", n.presetName)
                    .put("preGainDb", n.preGainDb.toDouble())
                    .put("bands", JSONArray().apply { n.bandGainsDb.forEach { put(it.toDouble()) } }),
            )
        }
        return JSONObject()
            .put(
                "headset",
                JSONObject()
                    .put("pauseOnDisconnect", headset.pauseOnDisconnect)
                    .put("resumeBluetooth", headset.resumeBluetooth)
                    .put("resumeWired", headset.resumeWired)
                    .put("preventAutoplay", headset.preventAutoplay)
                    .put("doublePress", headset.doublePress)
                    .put("triplePress", headset.triplePress),
            )
            .put(
                "replayGain",
                JSONObject()
                    .put("enabled", replayGain.enabled)
                    .put("mode", replayGain.mode.name)
                    .put("preampDb", replayGain.preampDb.toDouble())
                    .put("fallbackGainDb", replayGain.fallbackGainDb.toDouble())
                    .put("preventClipping", replayGain.preventClipping),
            )
            .put(
                "audioEq",
                JSONObject()
                    .put("enabled", audioEq.enabled)
                    .put("autoSwitchByOutput", audioEq.autoSwitchByOutput)
                    .put("manualProfileId", audioEq.manualProfileId)
                    .put("profiles", profilesArray),
            )
            .put(
                "appearance",
                JSONObject().put("tintNowPlayingFromArtwork", appearance.tintNowPlayingFromArtwork),
            )
            .put(
                "libraryFolders",
                if (libraryFolders == null) JSONObject.NULL else JSONArray(libraryFolders.sorted()),
            )
    }

    private fun decodeSettings(obj: JSONObject): DecodedSettings {
        val h = obj.optJSONObject("headset")
        val headset = if (h != null) {
            HeadsetPreferences(
                pauseOnDisconnect = h.optBoolean("pauseOnDisconnect", true),
                resumeBluetooth = h.optBoolean("resumeBluetooth", false),
                resumeWired = h.optBoolean("resumeWired", false),
                preventAutoplay = h.optBoolean("preventAutoplay", true),
                doublePress = h.optString("doublePress", "Next"),
                triplePress = h.optString("triplePress", "Previous"),
            )
        } else {
            HeadsetPreferences()
        }

        val rg = obj.optJSONObject("replayGain")
        val replayGain = if (rg != null) {
            ReplayGainPreferences(
                enabled = rg.optBoolean("enabled", false),
                mode = runCatching { ReplayGainMode.valueOf(rg.optString("mode", ReplayGainMode.TRACK.name)) }
                    .getOrDefault(ReplayGainMode.TRACK),
                preampDb = rg.optDouble("preampDb", 0.0).toFloat().coerceIn(-12f, 12f),
                fallbackGainDb = rg.optDouble("fallbackGainDb", 0.0).toFloat().coerceIn(-12f, 6f),
                preventClipping = rg.optBoolean("preventClipping", true),
            )
        } else {
            ReplayGainPreferences()
        }

        val eq = obj.optJSONObject("audioEq")
        val audioEq = if (eq != null) {
            val profiles = AudioEqPreferences.defaultProfiles().toMutableMap()
            val arr = eq.optJSONArray("profiles")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    val id = p.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val bandsArr = p.optJSONArray("bands")
                    val bands = if (bandsArr != null) {
                        List(bandsArr.length()) { idx -> bandsArr.optDouble(idx, 0.0).toFloat() }
                    } else {
                        EqProfile.FLAT_BANDS
                    }
                    profiles[id] = EqProfile(
                        id = id,
                        label = p.optString("label").ifBlank { id },
                        presetName = p.optString("presetName", "Custom"),
                        bandGainsDb = bands,
                        preGainDb = p.optDouble("preGainDb", 0.0).toFloat(),
                    ).normalized()
                }
            }
            val manualId = eq.optString("manualProfileId", AudioOutputCategory.SPEAKER.key)
            AudioEqPreferences(
                enabled = eq.optBoolean("enabled", false),
                autoSwitchByOutput = eq.optBoolean("autoSwitchByOutput", true),
                manualProfileId = if (manualId in profiles) manualId else AudioOutputCategory.SPEAKER.key,
                profiles = profiles,
            )
        } else {
            AudioEqPreferences()
        }

        val ap = obj.optJSONObject("appearance")
        val appearance = AppearancePreferences(
            tintNowPlayingFromArtwork = ap?.optBoolean("tintNowPlayingFromArtwork", false) ?: false,
        )

        val folders = if (obj.isNull("libraryFolders")) {
            null
        } else {
            obj.optJSONArray("libraryFolders")?.let { arr ->
                buildSet<String> {
                    for (i in 0 until arr.length()) {
                        val value = arr.optString(i).trim()
                        if (value.isNotEmpty()) add(value)
                    }
                }
            }
        }

        return DecodedSettings(headset, replayGain, audioEq, appearance, folders)
    }
}
