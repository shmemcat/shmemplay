package io.github.shmemcat.shmemplay.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import io.github.shmemcat.shmemplay.playlists.PlaylistDocument
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.security.MessageDigest

data class PlaylistDocumentHandle(
    val treeUri: String,
    val documentUri: String,
    val documentId: String,
    val displayName: String,
) {
    val documentIdentity: String = documentIdentity(documentId)

    companion object {
        fun documentIdentity(documentId: String): String = MessageDigest.getInstance("SHA-256")
            .digest(documentId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        fun documentIdentity(documentUri: Uri): String =
            documentIdentity(DocumentsContract.getDocumentId(documentUri))

        /** Legacy 8-hex hashCode identity retained only for matching pre-upgrade journal rows. */
        fun legacyDocumentIdentity(documentId: String): String =
            documentId.hashCode().toUInt().toString(16)

        fun matchesIdentity(documentUri: Uri, expectedIdentity: String): Boolean {
            val documentId = DocumentsContract.getDocumentId(documentUri)
            return documentIdentity(documentId) == expectedIdentity ||
                legacyDocumentIdentity(documentId) == expectedIdentity
        }
    }
}

interface PlaylistDocumentStorage {
    val handle: PlaylistDocumentHandle
    fun readExact(): ByteArray
    /** Immediate post-write verification read when [overwriteExact] just validated the handle. */
    fun readExactAfterWrite(): ByteArray = readExact()
    fun overwriteExact(bytes: ByteArray)
}

/** Revalidate on each read/write because a provider document can change after discovery. */
class TreePlaylistDocumentStorageFactory(private val context: Context) {
    private val resolver = context.contentResolver

    fun open(treeUri: Uri, document: PlaylistDocument): PlaylistDocumentStorage {
        val documentId = DocumentsContract.getDocumentId(document.uri)
        val expectedUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        require(document.uri == expectedUri) { "document-not-below-bound-tree" }
        require(document.displayName.isPlaylistName()) { "not-playlist-document" }
        val handle = PlaylistDocumentHandle(
            treeUri = treeUri.toString(),
            documentUri = document.uri.toString(),
            documentId = documentId,
            displayName = document.displayName,
        )
        return SafTreePlaylistDocumentStorage(context, handle, ::validate)
    }

    private fun validate(handle: PlaylistDocumentHandle) {
        val treeUri = handle.treeUri.toUri()
        val documentUri = handle.documentUri.toUri()
        check(DocumentsContract.getDocumentId(documentUri) == handle.documentId) {
            "document-id-mismatch"
        }
        check(documentUri == DocumentsContract.buildDocumentUriUsingTree(treeUri, handle.documentId)) {
            "document-not-below-bound-tree"
        }
        resolver.query(
            documentUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            ),
            null,
            null,
            null,
        )?.use { cursor ->
            check(cursor.moveToFirst()) { "playlist-document-missing" }
            check(cursor.getString(0) == handle.documentId) { "provider-document-id-mismatch" }
            val currentName = cursor.getString(1)
            check(currentName == handle.displayName) { "playlist-document-renamed" }
            check(currentName.isPlaylistName()) { "not-playlist-document" }
        } ?: error("provider-returned-no-cursor")
    }

    private fun String.isPlaylistName() =
        endsWith(".m3u", ignoreCase = true) || endsWith(".m3u8", ignoreCase = true)
}

private class SafTreePlaylistDocumentStorage(
    context: Context,
    override val handle: PlaylistDocumentHandle,
    private val validate: (PlaylistDocumentHandle) -> Unit,
) : PlaylistDocumentStorage {
    private val resolver = context.contentResolver

    override fun readExact(): ByteArray {
        validate(handle)
        return readStreamBounded()
    }

    override fun readExactAfterWrite(): ByteArray = readStreamBounded()

    private fun readStreamBounded(): ByteArray =
        resolver.openInputStream(handle.documentUri.toUri())?.use { input ->
            val output = ByteArrayOutputStream(16 * 1024)
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(output.size() + count <= MAX_PLAYLIST_BYTES) { "playlist-too-large" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: throw FileNotFoundException("playlist-input-unavailable")

    override fun overwriteExact(bytes: ByteArray) {
        validate(handle)
        resolver.openOutputStream(handle.documentUri.toUri(), "rwt")?.use { output ->
            output.write(bytes)
            output.flush()
        } ?: throw FileNotFoundException("playlist-output-unavailable")
    }

    private companion object {
        const val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024
    }
}
