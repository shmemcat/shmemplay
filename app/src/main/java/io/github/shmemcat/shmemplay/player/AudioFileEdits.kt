package io.github.shmemcat.shmemplay.player

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import androidx.core.net.toUri
import io.github.shmemcat.shmemplay.domain.Mp3Tags
import io.github.shmemcat.shmemplay.playlists.LibrarySnapshotStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest

/** Persist exact-byte backups and a journal in noBackupFilesDir so an interrupted tag save remains recoverable. */
class AudioFileEdits(private val context: Context) {
    private val directory = File(context.noBackupFilesDir, DIR_NAME)
    private val legacyDirectory = File(context.filesDir, DIR_NAME)
    private val journal = AtomicFile(File(directory, JOURNAL_NAME))
    private val legacyJournal = AtomicFile(File(legacyDirectory, JOURNAL_NAME))

    data class Pending(
        val uri: Uri,
        val filename: String,
        val backup: File,
        val before: String,
        val after: String,
    )

    private fun activeJournalAndDir(): Pair<AtomicFile, File>? = when {
        hasJournal(journal) -> journal to directory
        hasJournal(legacyJournal) -> legacyJournal to legacyDirectory
        else -> null
    }

    private fun hasJournal(target: AtomicFile): Boolean =
        target.baseFile.exists() || File(target.baseFile.path + ".bak").exists()

    fun pending(): Pending? {
        val (activeJournal, activeDir) = activeJournalAndDir() ?: return null
        val json = JSONObject(activeJournal.openRead().bufferedReader().use { it.readText() })
        val backup = File(activeDir, json.getString("backup"))
        require(backup.canonicalFile.parentFile == activeDir.canonicalFile)
        return Pending(
            uri = json.getString("uri").toUri(),
            filename = json.getString("filename"),
            backup = backup,
            before = json.getString("before"),
            after = json.getString("after"),
        )
    }

    suspend fun save(uri: Uri, filename: String, changes: Map<String, String>) =
        withContext(NonCancellable + Dispatchers.IO) {
            lock.withLock {
                check(pending() == null) { "An interrupted tag edit needs recovery in Settings first." }
                directory.mkdirs()
                val backup = File(directory, "original.mp3")
                val updated = File(directory, "updated.mp3")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    backup.outputStream().use { out ->
                        input.copyTo(out)
                        out.fd.sync()
                    }
                } ?: error("Audio file is unavailable")
                try {
                    Mp3Tags.rewrite(backup, updated, changes)
                    val before = backup.inputStream().use(::digest)
                    val after = updated.inputStream().use(::digest)
                    check(readDigest(uri) == before) { "The audio file changed while the tags were being prepared." }
                    val json = JSONObject()
                        .put("uri", uri.toString())
                        .put("filename", filename)
                        .put("backup", backup.name)
                        .put("before", before)
                        .put("after", after)
                    val stream = journal.startWrite()
                    try {
                        stream.write(json.toString().toByteArray())
                        journal.finishWrite(stream)
                    } catch (failure: Throwable) {
                        journal.failWrite(stream)
                        throw failure
                    }
                    try {
                        overwrite(uri, updated)
                        check(readDigest(uri) == after) { "Tag write verification failed" }
                        journal.delete()
                        backup.delete()
                        updated.delete()
                    } catch (_: Throwable) {
                        val restored = runCatching {
                            overwrite(uri, backup)
                            check(readDigest(uri) == before)
                        }.isSuccess
                        if (restored) {
                            journal.delete()
                            backup.delete()
                            updated.delete()
                            error("Tag save failed; the original file was restored.")
                        }
                        error("Tag save was interrupted. The exact backup is kept; use Restore interrupted tag edit in Settings.")
                    }
                } finally {
                    if (pending() == null) {
                        backup.delete()
                        updated.delete()
                    }
                }
            }
        }

    suspend fun restore() = withContext(NonCancellable + Dispatchers.IO) {
        lock.withLock {
            val (activeJournal, activeDir) = activeJournalAndDir() ?: return@withLock
            val p = pending() ?: return@withLock
            check(p.backup.inputStream().use(::digest) == p.before) { "Recovery backup could not be verified." }
            val current = runCatching { readDigest(p.uri) }.getOrNull()
            if (current != p.before && current != p.after) {
                overwrite(p.uri, p.backup)
                check(readDigest(p.uri) == p.before)
            }
            activeJournal.delete()
            p.backup.delete()
            File(activeDir, "updated.mp3").delete()
        }
    }

    private fun overwrite(uri: Uri, source: File) {
        LibrarySnapshotStore(context).invalidate()
        context.contentResolver.openFileDescriptor(uri, "rwt")?.use { pfd ->
            FileOutputStream(pfd.fileDescriptor).use { output ->
                source.inputStream().use { it.copyTo(output) }
                output.flush()
                output.fd.sync()
            }
        } ?: error("Audio write access unavailable")
    }

    private fun readDigest(uri: Uri) =
        context.contentResolver.openInputStream(uri)?.use(::digest) ?: error("Audio file unavailable")

    companion object {
        private const val DIR_NAME = "audio-tag-recovery"
        private const val JOURNAL_NAME = "pending.json"
        private val lock = Mutex()

        private fun digest(input: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
