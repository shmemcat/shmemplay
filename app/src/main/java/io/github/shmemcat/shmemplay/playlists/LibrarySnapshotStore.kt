package io.github.shmemcat.shmemplay.playlists

import android.content.Context
import android.util.AtomicFile
import androidx.core.net.toUri
import io.github.shmemcat.shmemplay.domain.ReplayGainData
import io.github.shmemcat.shmemplay.tracks.LibraryTrack
import io.github.shmemcat.shmemplay.tracks.MediaStoreIdentity
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.Locale

/** App-owned browsing data. File writes still reread their actual source documents. */
internal data class LibrarySnapshot(
    val tracks: List<LibraryTrack>,
)

internal class LibrarySnapshotStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, CACHE_FILE_NAME))
    private val legacyFile = AtomicFile(File(context.filesDir, CACHE_FILE_NAME))
    val generation: Long get() = synchronized(lock) { revision }

    fun invalidate() = synchronized(lock) {
        revision++
        file.delete()
        if (legacyFile.baseFile != file.baseFile) legacyFile.delete()
    }

    fun load(): LibrarySnapshot? = synchronized(lock) {
        readAtomic(file) ?: if (legacyFile.baseFile != file.baseFile) readAtomic(legacyFile) else null
    }

    private fun readAtomic(target: AtomicFile): LibrarySnapshot? = runCatching {
        target.openRead().use { stream ->
            val input = DataInputStream(stream.buffered(64 * 1024))
            require(input.readInt() == 0x53484C31 && input.readInt() == 5)
            val tracks = List(input.count(1_000_000)) {
                val identity = MediaStoreIdentity(input.readUTF(), input.readLong())
                val contentUri = input.readUTF().toUri()
                val displayName = input.readUTF()
                val relativePath = input.optional()
                val title = input.readUTF()
                val artist = input.readUTF()
                val album = input.readUTF()
                val genre = input.readUTF()
                val durationMs = input.readLong()
                val albumId = if (input.readBoolean()) input.readLong() else null
                val trackNumber = if (input.readBoolean()) input.readInt() else null
                val discNumber = if (input.readBoolean()) input.readInt() else null
                val rgMask = input.readUnsignedByte()
                val replayGain = if (rgMask == 0) {
                    null
                } else {
                    ReplayGainData(
                        trackGainDb = if (rgMask and 1 != 0) input.readFloat() else null,
                        trackPeak = if (rgMask and 2 != 0) input.readFloat() else null,
                        albumGainDb = if (rgMask and 4 != 0) input.readFloat() else null,
                        albumPeak = if (rgMask and 8 != 0) input.readFloat() else null,
                    )
                }
                LibraryTrack(
                    identity, contentUri, displayName, relativePath, title, artist,
                    album, genre, durationMs, albumId, trackNumber, discNumber, replayGain,
                )
            }
            require(input.read() == -1)
            LibrarySnapshot(tracks)
        }
    }.getOrNull() // Missing, truncated, and old caches are rebuilt from the library.

    /** An edit or a newer scan must not be overwritten by an older scan finishing its disk write. */
    fun save(snapshot: LibrarySnapshot, expectedGeneration: Long) = synchronized(lock) {
        if (revision != expectedGeneration) return@synchronized
        val stream = file.startWrite()
        try {
            val out = DataOutputStream(stream.buffered(64 * 1024))
            out.writeInt(0x53484C31); out.writeInt(5)
            out.writeInt(snapshot.tracks.size)
            snapshot.tracks.forEach { t ->
                out.writeUTF(t.identity.volumeName); out.writeLong(t.identity.mediaId); out.writeUTF(t.contentUri.toString())
                out.writeUTF(t.displayName); out.optional(t.relativePath); out.writeUTF(t.title); out.writeUTF(t.artist)
                out.writeUTF(t.album); out.writeUTF(t.genre); out.writeLong(t.durationMs)
                out.writeBoolean(t.albumId != null); t.albumId?.let(out::writeLong)
                out.writeBoolean(t.trackNumber != null); t.trackNumber?.let(out::writeInt)
                out.writeBoolean(t.discNumber != null); t.discNumber?.let(out::writeInt)
                val rg = t.replayGain
                val mask = (if (rg?.trackGainDb != null) 1 else 0) or
                    (if (rg?.trackPeak != null) 2 else 0) or
                    (if (rg?.albumGainDb != null) 4 else 0) or
                    (if (rg?.albumPeak != null) 8 else 0)
                out.writeByte(mask)
                rg?.trackGainDb?.let(out::writeFloat)
                rg?.trackPeak?.let(out::writeFloat)
                rg?.albumGainDb?.let(out::writeFloat)
                rg?.albumPeak?.let(out::writeFloat)
            }
            out.flush()
            file.finishWrite(stream)
            if (legacyFile.baseFile != file.baseFile) legacyFile.delete()
        } catch (failure: Throwable) {
            file.failWrite(stream)
            throw failure
        }
    }

    private fun DataInputStream.count(max: Int) = readInt().also { require(it in 0..max) }
    private fun DataInputStream.optional(): String? = if (readBoolean()) readUTF() else null
    private fun DataOutputStream.optional(value: String?) { writeBoolean(value != null); value?.let(::writeUTF) }

    companion object {
        private const val CACHE_FILE_NAME = "library-snapshot-v1.bin"
        private val lock = Any()
        private var revision = 0L

        /** Folder changes and cached restores only relink paths; they never reopen the M3Us. */
        fun resolve(scan: PlaylistLibraryScan, tracks: List<LibraryTrack>): PlaylistLibraryScan {
            val byPath = HashMap<String, LibraryTrack>(tracks.size * 4 / 3 + 16)
            for (track in tracks) {
                val path = track.canonicalPlaylistPath ?: continue
                byPath[path.lowercase(Locale.ROOT)] = track
            }
            return scan.copy(playlists = scan.playlists.map { p ->
                p.copy(entries = p.entries.map { e -> e.copy(track = byPath[e.normalizedPath.lowercase(Locale.ROOT)]) })
            })
        }
    }
}
