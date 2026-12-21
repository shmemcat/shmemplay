package io.github.shmemcat.shmemplay.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.shmemcat.shmemplay.player.PlayerRepository
import io.github.shmemcat.shmemplay.storage.LocalStateBackupManager
import io.github.shmemcat.shmemplay.storage.ParsedLocalStateBackup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun LocalStateBackupContent(
    playerRepository: PlayerRepository?,
    onRestored: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var pendingRestore by remember { mutableStateOf<ParsedLocalStateBackup?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        statusMessage = null
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val outStream = runCatching { context.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                        ?: context.contentResolver.openOutputStream(uri)
                    outStream?.use { out ->
                        LocalStateBackupManager.exportToStream(context, playerRepository, out)
                    } ?: error("Could not open destination file for writing.")
                }
            }
            busy = false
            result.onSuccess { summary ->
                val msg = "Backed up ${summary.queueCount} queues, ${summary.recipeCount} live recipes, ${summary.monthlyPlayCount} play records, and settings."
                statusMessage = msg
                Toast.makeText(context, "Backup saved", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                statusMessage = "Backup failed: ${err.message}"
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        statusMessage = null
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val snapshots = LocalStateBackupManager.discoverPlaylistSnapshots(context.applicationContext)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        LocalStateBackupManager.inspectArchive(input, snapshots)
                    } ?: error("Could not open selected backup file.")
                }
            }
            busy = false
            result.onSuccess { parsed ->
                pendingRestore = parsed
            }.onFailure { err ->
                statusMessage = "Could not read backup: ${err.message}"
            }
        }
    }

    Text("Local state backup & restore", style = MaterialTheme.typography.titleMedium)
    Text(
        "Exports or restores your saved queues, live playlist recipes, listening statistics, EQ profiles, ReplayGain, and app settings as a single ZIP file. Audio and M3U files are untouched.",
        style = MaterialTheme.typography.bodySmall,
    )
    Spacer(Modifier.height(6.dp))
    OutlinedButton(
        onClick = {
            val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm")
                .withZone(ZoneId.systemDefault())
                .format(Instant.now())
            exportLauncher.launch("shmemplay-backup-$stamp.zip")
        },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(if (busy) "Working…" else "Export full local backup (.zip)")
    }
    OutlinedButton(
        onClick = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Restore from backup (.zip)")
    }
    statusMessage?.let { msg ->
        Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }

    pendingRestore?.let { backup ->
        val dateText = remember(backup.summary.createdAtEpochMs) {
            if (backup.summary.createdAtEpochMs > 0L) {
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                    .withZone(ZoneId.systemDefault())
                    .format(Instant.ofEpochMilli(backup.summary.createdAtEpochMs))
            } else {
                "Unknown date"
            }
        }
        AlertDialog(
            onDismissRequest = { if (!busy) pendingRestore = null },
            title = { Text("Restore local state backup?") },
            text = {
                Text(
                    "Backup created: $dateText\n\n" +
                        "• ${backup.summary.queueCount} saved queues\n" +
                        "• ${backup.summary.recipeCount} live playlist recipes\n" +
                        "• ${backup.summary.monthlyPlayCount} monthly play records & ${backup.summary.skipStatCount} skip records\n" +
                        "• ${backup.summary.eqProfileCount} EQ profiles & all app settings\n\n" +
                        "This replaces your current queues, live recipes, stats, and settings. Audio files and M3U playlists are not modified.",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            val result = runCatching {
                                withContext(NonCancellable) {
                                    LocalStateBackupManager.applyBackup(context, playerRepository, backup)
                                }
                            }
                            busy = false
                            pendingRestore = null
                            result.onSuccess {
                                statusMessage = "Local state restored cleanly."
                                Toast.makeText(context, "Backup restored", Toast.LENGTH_SHORT).show()
                                onRestored()
                            }.onFailure { err ->
                                statusMessage = "Restore failed: ${err.message}"
                            }
                        }
                    },
                ) {
                    Text("Restore")
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { pendingRestore = null }) { Text("Cancel") }
            },
        )
    }
}
