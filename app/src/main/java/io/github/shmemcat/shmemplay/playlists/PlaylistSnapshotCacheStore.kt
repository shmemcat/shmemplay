package io.github.shmemcat.shmemplay.playlists

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class CachedPlaylistPaths(
    val uri: String,
    val displayName: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val normalizedPaths: List<String>,
)

/**
 * Display-only M3U path cache keyed by bound tree URI plus provider size/lastModified metadata.
 * Write paths never rely on this cache and always reread target documents directly from SAF.
 */
internal class PlaylistSnapshotCacheStore(context: Context) {
    private val file = File(context.noBackupFilesDir, CACHE_FILE_NAME)
    private val legacyFile = File(context.filesDir, CACHE_FILE_NAME)

    fun load(expectedTreeUri: String): Map<String, CachedPlaylistPaths> = synchronized(lock) {
        val source = when {
            file.exists() -> file
            legacyFile.exists() -> legacyFile
            else -> return@synchronized emptyMap()
        }
        runCatching {
            FileInputStream(source).use { stream ->
                val input = DataInputStream(stream.buffered(64 * 1024))
                require(input.readInt() == MAGIC && input.readInt() == VERSION)
                if (input.readUTF() != expectedTreeUri) return@use emptyMap()
                val playlistCount = input.count(MAX_PLAYLISTS)
                val entries = LinkedHashMap<String, CachedPlaylistPaths>(playlistCount)
                repeat(playlistCount) {
                    val uri = input.readUTF()
                    val displayName = input.readUTF()
                    val sizeBytes = input.readLong()
                    val lastModifiedMs = input.readLong()
                    require(sizeBytes >= 0L && lastModifiedMs > 0L)
                    val pathCount = input.count(MAX_RECORDS_PER_PLAYLIST)
                    val paths = List(pathCount) { input.readUTF() }
                    entries[uri] = CachedPlaylistPaths(
                        uri = uri,
                        displayName = displayName,
                        sizeBytes = sizeBytes,
                        lastModifiedMs = lastModifiedMs,
                        normalizedPaths = paths,
                    )
                }
                require(input.read() == -1)
                entries
            }
        }.getOrDefault(emptyMap())
    }

    fun save(treeUri: String, entries: Collection<CachedPlaylistPaths>) = synchronized(lock) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val temp = File(parent, ".${file.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temp).use { stream ->
                val out = DataOutputStream(stream.buffered(64 * 1024))
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeUTF(treeUri)
                out.writeInt(entries.size)
                entries.forEach { entry ->
                    out.writeUTF(entry.uri)
                    out.writeUTF(entry.displayName)
                    out.writeLong(entry.sizeBytes)
                    out.writeLong(entry.lastModifiedMs)
                    out.writeInt(entry.normalizedPaths.size)
                    entry.normalizedPaths.forEach(out::writeUTF)
                }
                out.flush()
                stream.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            if (legacyFile.exists() && legacyFile != file) legacyFile.delete()
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    fun clear() = synchronized(lock) {
        file.delete()
        if (legacyFile != file) legacyFile.delete()
    }

    private fun DataInputStream.count(max: Int): Int = readInt().also { require(it in 0..max) }

    companion object {
        private val lock = Any()
        private const val CACHE_FILE_NAME = "playlist-snapshot-cache-v1.bin"
        private const val MAGIC = 0x53485031 // "SHP1"
        private const val VERSION = 1
        private const val MAX_PLAYLISTS = 10_000
        private const val MAX_RECORDS_PER_PLAYLIST = 50_000

        fun hasCacheableMetadata(document: PlaylistDocument): Boolean =
            document.sizeBytes != null &&
                document.sizeBytes >= 0L &&
                document.lastModifiedMs != null &&
                document.lastModifiedMs > 0L
    }
}
