package io.github.shmemcat.shmemplay.ui

import android.app.Activity
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.shmemcat.shmemplay.domain.Mp3Tags
import io.github.shmemcat.shmemplay.player.AudioFileEdits
import io.github.shmemcat.shmemplay.player.MediaStoreIdentityVerifier
import io.github.shmemcat.shmemplay.player.PlayerRepository
import io.github.shmemcat.shmemplay.playlists.LibrarySnapshotStore
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val LocalLibraryRefresh = staticCompositionLocalOf<() -> Unit> { {} }

private val stringMapSaver = listSaver<Map<String, String>, String>(
    save = { map -> map.entries.flatMap { listOf(it.key, it.value) } },
    restore = { flat ->
        buildMap {
            var i = 0
            while (i + 1 < flat.size) {
                put(flat[i], flat[i + 1])
                i += 2
            }
        }
    },
)

private val nullableStringMapSaver = listSaver<Map<String, String>?, String>(
    save = { map ->
        if (map == null) emptyList()
        else listOf("1") + map.entries.flatMap { listOf(it.key, it.value) }
    },
    restore = { flat ->
        if (flat.isEmpty()) null
        else buildMap {
            var i = 1
            while (i + 1 < flat.size) {
                put(flat[i], flat[i + 1])
                i += 2
            }
        }
    },
)

@Composable
internal fun EditTagsDialog(
    track: LibraryTrack,
    repository: PlayerRepository? = null,
    verifyIdentity: Boolean = false,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val refreshLibrary = LocalLibraryRefresh.current
    val effectiveRepo = repository ?: LocalSongPlayback.current?.repository
    val scope = rememberCoroutineScope()
    var fields by rememberSaveable(track.stableId, stateSaver = nullableStringMapSaver) { mutableStateOf(null) }
    var original by rememberSaveable(track.stableId, stateSaver = stringMapSaver) { mutableStateOf(emptyMap()) }
    var error by rememberSaveable(track.stableId) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pending by rememberSaveable(track.stableId, stateSaver = stringMapSaver) { mutableStateOf(emptyMap()) }
    val writer = remember(context) { AudioFileEdits(context.applicationContext) }
    LaunchedEffect(track.stableId) {
        if (fields != null) return@LaunchedEffect
        if (!track.displayName.endsWith(".mp3", true)) {
            error = "Tag editing currently supports MP3 with ID3v2.3/2.4. This format is read-only."
            return@LaunchedEffect
        }
        if (Build.VERSION.SDK_INT < 30) {
            error = "Tag saving requires Android 11 or newer for per-file write consent."
            return@LaunchedEffect
        }
        runCatching {
            withContext(Dispatchers.IO) {
                if (verifyIdentity && !MediaStoreIdentityVerifier.matches(context, track)) {
                    error("This saved song is missing or its MediaStore identity changed. Refresh the library before editing tags.")
                }
                context.contentResolver.openInputStream(track.contentUri)?.use(Mp3Tags::read)
                    ?: error("Audio file unavailable")
            }
        }
            .onSuccess { tag ->
                val loaded = (Mp3Tags.editable.keys + if (tag.version == 3) "TYER" else "TDRC")
                    .associateWith { tag.text(it).orEmpty() }
                fields = loaded
                original = loaded
            }
            .onFailure { error = it.message }
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            busy = true
            scope.launch {
                val editsToSave = pending
                runCatching {
                    if (editsToSave.isEmpty()) error("No pending tag edits found.")
                    if (verifyIdentity) {
                        val matches = withContext(Dispatchers.IO) {
                            MediaStoreIdentityVerifier.matches(context, track)
                        }
                        check(matches) { "This saved song is missing or its MediaStore identity changed." }
                    }
                    effectiveRepo?.pauseAndReleaseIfActive(track.stableId)
                    writer.save(track.contentUri, track.displayName, editsToSave)
                }.onSuccess {
                    effectiveRepo?.updateTrackMetadata(
                        trackId = track.stableId,
                        title = editsToSave["TIT2"],
                        artist = editsToSave["TPE1"],
                        album = editsToSave["TALB"],
                        genre = editsToSave["TCON"],
                    )
                    pending = emptyMap()
                    refreshLibrary()
                    onDismiss()
                }.onFailure { error = it.message }
                busy = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Edit tags") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(track.displayName, style = MaterialTheme.typography.titleSmall)
                Text(
                    "Changes affect this audio file. Other tags and artwork are preserved.",
                    style = MaterialTheme.typography.bodySmall,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                fields?.forEach { (id, value) ->
                    OutlinedTextField(
                        value = value,
                        onValueChange = { next -> fields = fields!! + (id to next) },
                        label = { Text(Mp3Tags.editable[id] ?: "Year") },
                        enabled = !busy,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (busy) Text("Saving and verifying tags…")
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && fields != null && fields != original,
                onClick = {
                    if (Build.VERSION.SDK_INT >= 30) {
                        pending = fields!!.filter { (id, value) -> value != original[id] }
                        runCatching {
                            val request = MediaStore.createWriteRequest(context.contentResolver, listOf(track.contentUri))
                            consent.launch(IntentSenderRequest.Builder(request.intentSender).build())
                        }.onFailure { error = it.message }
                    }
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun DeleteAudioDialog(
    track: LibraryTrack,
    repository: PlayerRepository?,
    verifyIdentity: Boolean = false,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val refreshLibrary = LocalLibraryRefresh.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            scope.launch {
                withContext(Dispatchers.IO) { LibrarySnapshotStore(context.applicationContext).invalidate() }
                repository?.unavailable(track.stableId)
                refreshLibrary()
                onDismiss()
            }
        } else {
            busy = false
            onDismiss()
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Delete audio file permanently?") },
        text = {
            Column {
                Text(track.displayName)
                Text(track.relativePath.orEmpty(), style = MaterialTheme.typography.bodySmall)
                Text("Deletes the music file from storage. This is different from removing a queue entry or playlist reference. Android will ask you to confirm.")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    if (Build.VERSION.SDK_INT >= 30) {
                        busy = true
                        scope.launch {
                            runCatching {
                                if (verifyIdentity) {
                                    val matches = withContext(Dispatchers.IO) {
                                        MediaStoreIdentityVerifier.matches(context, track)
                                    }
                                    check(matches) {
                                        "This saved song is missing or its MediaStore identity changed. Deletion was cancelled to protect your files."
                                    }
                                }
                                repository?.pauseAndReleaseIfActive(track.stableId)
                                val request = MediaStore.createDeleteRequest(
                                    context.contentResolver,
                                    listOf(track.contentUri),
                                )
                                consent.launch(IntentSenderRequest.Builder(request.intentSender).build())
                            }.onFailure {
                                error = it.message
                                busy = false
                            }
                        }
                    } else {
                        error = "Per-file deletion requires Android 11 or newer."
                    }
                },
            ) { Text("Delete file") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun AudioRecoveryControl() {
    val context = LocalContext.current
    val refreshLibrary = LocalLibraryRefresh.current
    val store = remember(context) { AudioFileEdits(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<AudioFileEdits.Pending?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(store) {
        val loaded = withContext(Dispatchers.IO) { runCatching { store.pending() } }
        loaded
            .onSuccess { pending = it }
            .onFailure { message = "Interrupted tag-edit journal could not be read: ${it.message}" }
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            scope.launch {
                runCatching { store.restore() }
                    .onSuccess {
                        refreshLibrary()
                        pending = null
                        message = "Recovery verified."
                    }
                    .onFailure { message = it.message }
            }
        }
    }
    if (pending != null) {
        OutlinedButton(onClick = { confirm = true }) { Text("Restore interrupted tag edit") }
    }
    message?.let { Text(it) }
    if (confirm && pending != null) {
        val item = pending!!
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Restore saved audio backup?") },
            text = {
                Text("File: ${item.filename}. This restores its exact original bytes if the interrupted write is incomplete. Any later edits to this file may be replaced.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    if (Build.VERSION.SDK_INT >= 30) {
                        runCatching {
                            val request = MediaStore.createWriteRequest(context.contentResolver, listOf(item.uri))
                            consent.launch(IntentSenderRequest.Builder(request.intentSender).build())
                        }.onFailure { message = it.message }
                    }
                }) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}
