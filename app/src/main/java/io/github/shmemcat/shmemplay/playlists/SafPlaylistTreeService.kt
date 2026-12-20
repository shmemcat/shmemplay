package io.github.shmemcat.shmemplay.playlists

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.github.shmemcat.shmemplay.domain.PlaylistNames
import java.util.UUID

class SafPlaylistTreeService(context: Context) {
    private val resolver = context.contentResolver

    fun discoverDirectChildren(treeUri: Uri): Result<List<PlaylistDocument>> = runCatching {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        resolver.query(childrenUri, PROJECTION, null, null, null)?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modifiedColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            buildList {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameColumn) ?: continue
                    if (!name.isPlaylistName()) continue
                    val docId = cursor.getString(idColumn) ?: continue
                    add(
                        PlaylistDocument(
                            uri = DocumentsContract.buildDocumentUriUsingTree(
                                treeUri,
                                docId,
                            ),
                            displayName = name,
                            mimeType = cursor.getString(mimeColumn),
                            sizeBytes = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else null,
                            lastModifiedMs = if (modifiedColumn >= 0 && !cursor.isNull(modifiedColumn)) cursor.getLong(modifiedColumn) else null,
                        ),
                    )
                }
            }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
        } ?: error("Provider returned no cursor")
    }

    fun createPlaylist(treeUri: Uri, requestedName: String, bytes: ByteArray): Result<PlaylistDocument> =
        runCatching {
            val fileName = PlaylistNames.fileName(requestedName)
            check(discoverDirectChildren(treeUri).getOrThrow().none {
                it.displayName.equals(fileName, ignoreCase = true)
            }) { "playlist-name-already-exists" }
            val parent = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
            var created: Uri? = null
            try {
                created = DocumentsContract.createDocument(
                    resolver,
                    parent,
                    "audio/x-mpegurl",
                    fileName,
                ) ?: error("provider-returned-no-document")
                resolver.openOutputStream(created, "rwt")?.use { output ->
                    output.write(bytes)
                    output.flush()
                } ?: error("playlist-output-unavailable")
                val reread = resolver.openInputStream(created)?.use { input ->
                    val output = java.io.ByteArrayOutputStream(16 * 1024)
                    val buffer = ByteArray(8 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        check(output.size() + count <= MAX_PLAYLIST_BYTES) { "playlist-too-large" }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                } ?: error("playlist-input-unavailable")
                check(reread.contentEquals(bytes)) { "playlist-create-verification-failed" }
                val verified = readDocument(created)
                check(verified.displayName == fileName) { "provider-renamed-created-playlist" }
                created = null
                verified
            } finally {
                created?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
            }
        }

    fun renamePlaylist(
        treeUri: Uri,
        document: PlaylistDocument,
        requestedName: String,
    ): Result<PlaylistDocument> = runCatching {
        val expectedUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getDocumentId(document.uri),
        )
        check(expectedUri == document.uri) { "document-not-below-bound-tree" }
        val fileName = PlaylistNames.fileName(requestedName)
        check(discoverDirectChildren(treeUri).getOrThrow().none {
            it.uri != document.uri && it.displayName.equals(fileName, ignoreCase = true)
        }) { "playlist-name-already-exists" }
        val renamed = DocumentsContract.renameDocument(resolver, document.uri, fileName)
            ?: error("provider-returned-no-document")
        readDocument(renamed).also {
            check(it.displayName == fileName) { "playlist-rename-verification-failed" }
        }
    }

    fun deletePlaylist(treeUri: Uri, document: PlaylistDocument): Result<Unit> = runCatching {
        val expectedUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getDocumentId(document.uri),
        )
        check(expectedUri == document.uri) { "document-not-below-bound-tree" }
        check(DocumentsContract.deleteDocument(resolver, document.uri)) { "provider-refused-delete" }
        check(!documentExists(document.uri)) { "playlist-delete-verification-failed" }
    }

    /** Probe a disposable document so capability checks cannot alter the user's playlists. */
    fun testDisposableCapabilities(treeUri: Uri): ProviderCapabilityReport {
        val results = linkedMapOf<Capability, CapabilityResult>()
        var disposableUri: Uri? = null
        var cleanupSucceeded = false
        val initial = "shmemplay-capability-v1:${UUID.randomUUID()}"
        val updated = "$initial:updated"

        fun supported(capability: Capability) {
            results[capability] = CapabilityResult(capability, CapabilityStatus.SUPPORTED)
        }

        fun unsupported(capability: Capability, failure: Throwable?) {
            results[capability] = CapabilityResult(
                capability,
                CapabilityStatus.UNSUPPORTED,
                failure?.javaClass?.simpleName ?: "verification-failed",
            )
        }

        try {
            val parent = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
            try {
                resolver.query(
                    parent,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null,
                    null,
                    null,
                )?.use { check(it.moveToFirst()) } ?: error("Provider returned no cursor")
                supported(Capability.READ)
            } catch (failure: Exception) {
                unsupported(Capability.READ, failure)
            }

            try {
                disposableUri = DocumentsContract.createDocument(
                    resolver,
                    parent,
                    "text/plain",
                    ".shmemplay-capability-${UUID.randomUUID()}.tmp",
                ) ?: error("Provider returned null")
                supported(Capability.CREATE)
            } catch (failure: Exception) {
                unsupported(Capability.CREATE, failure)
            }

            val created = disposableUri
            if (created != null) {
                verifyWrite(created, initial, Capability.WRITE, results)
                verifyRead(created, initial, Capability.REREAD, results)
                try {
                    disposableUri = DocumentsContract.renameDocument(
                        resolver,
                        created,
                        ".shmemplay-capability-${UUID.randomUUID()}.tmp",
                    ) ?: error("Provider returned null")
                    check(documentExists(checkNotNull(disposableUri))) {
                        "Renamed document could not be located"
                    }
                    supported(Capability.RENAME)
                } catch (failure: Exception) {
                    unsupported(Capability.RENAME, failure)
                }
                val current = disposableUri ?: created
                verifyWrite(current, updated, Capability.UPDATE, results)
                verifyRead(current, updated, Capability.REREAD, results)
            }
        } finally {
            val current = disposableUri
            if (current != null) {
                try {
                    val deleteReportedSuccess = DocumentsContract.deleteDocument(resolver, current)
                    cleanupSucceeded = deleteReportedSuccess && !documentExists(current)
                    if (cleanupSucceeded) supported(Capability.DELETE)
                    else unsupported(Capability.DELETE, null)
                } catch (failure: Exception) {
                    unsupported(Capability.DELETE, failure)
                }
            }
        }

        Capability.entries.forEach { capability ->
            results.putIfAbsent(
                capability,
                CapabilityResult(capability, CapabilityStatus.NOT_ATTEMPTED, "prerequisite-failed"),
            )
        }
        return ProviderCapabilityReport(
            Capability.entries.map { checkNotNull(results[it]) },
            cleanupSucceeded,
        )
    }

    private fun verifyWrite(
        uri: Uri,
        value: String,
        capability: Capability,
        results: MutableMap<Capability, CapabilityResult>,
    ) {
        try {
            resolver.openOutputStream(uri, "rwt")?.use {
                it.write(value.toByteArray(Charsets.UTF_8))
                it.flush()
            } ?: error("Provider returned no output stream")
            results[capability] = CapabilityResult(capability, CapabilityStatus.SUPPORTED)
        } catch (failure: Exception) {
            results[capability] = CapabilityResult(
                capability,
                CapabilityStatus.UNSUPPORTED,
                failure.javaClass.simpleName,
            )
        }
    }

    private fun verifyRead(
        uri: Uri,
        expected: String,
        capability: Capability,
        results: MutableMap<Capability, CapabilityResult>,
    ) {
        try {
            val actual = resolver.openInputStream(uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            } ?: error("Provider returned no input stream")
            check(actual == expected) { "Content mismatch" }
            results[capability] = CapabilityResult(capability, CapabilityStatus.SUPPORTED)
        } catch (failure: Exception) {
            results[capability] = CapabilityResult(
                capability,
                CapabilityStatus.UNSUPPORTED,
                failure.javaClass.simpleName,
            )
        }
    }

    private fun documentExists(uri: Uri): Boolean = runCatching {
        resolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
            null,
            null,
            null,
        )?.use { it.moveToFirst() } == true
    }.getOrDefault(false)

    internal fun readDocument(uri: Uri): PlaylistDocument = resolver.query(
        uri,
        PROJECTION,
        null,
        null,
        null,
    )?.use { cursor ->
        check(cursor.moveToFirst()) { "playlist-document-missing" }
        val sizeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
        val modifiedColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        PlaylistDocument(
            uri = uri,
            displayName = cursor.getString(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)),
            mimeType = cursor.getString(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)),
            sizeBytes = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else null,
            lastModifiedMs = if (modifiedColumn >= 0 && !cursor.isNull(modifiedColumn)) cursor.getLong(modifiedColumn) else null,
        )
    } ?: error("provider-returned-no-cursor")

    private fun String.isPlaylistName(): Boolean =
        endsWith(".m3u", ignoreCase = true) || endsWith(".m3u8", ignoreCase = true)

    private companion object {
        const val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024
        val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
    }
}
