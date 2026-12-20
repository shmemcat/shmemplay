package io.github.shmemcat.shmemplay.domain

import java.text.Normalizer

const val PRIMARY_STORAGE_ROOT = "/storage/emulated/0/"
private const val PRIMARY_STORAGE_RELATIVE_ROOT = "storage/emulated/0"
private const val PRIMARY_STORAGE_RELATIVE_PREFIX = "storage/emulated/0/"

internal fun isAsciiWhitespace(ch: Char): Boolean =
    ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '\u000B' || ch == '\u000C'

internal fun String.trimAscii(): String = trim(::isAsciiWhitespace)

internal fun String.isAsciiBlank(): Boolean = all(::isAsciiWhitespace)

internal fun isAsciiString(value: String): Boolean {
    for (index in 0 until value.length) {
        if (value[index].code >= 0x80) return false
    }
    return true
}

internal fun nfcNormalize(value: String): String =
    if (isAsciiString(value)) value else Normalizer.normalize(value, Normalizer.Form.NFC)

object PhonePathV1 {
    fun normalize(value: String?): String? {
        if (value == null || value.isAsciiBlank()) return null
        val trimmed = value.trimAscii()
        val slashed = if ('\\' in trimmed) trimmed.replace('\\', '/') else trimmed
        val nfc = nfcNormalize(slashed)
        val collapsed = if (isCleanRelativeSegments(nfc)) {
            nfc
        } else {
            val segments = ArrayDeque<String>()
            nfc.split('/').forEach { segment ->
                when (segment) {
                    "", "." -> Unit
                    ".." -> if (segments.isNotEmpty()) segments.removeLast()
                    else -> segments.addLast(segment)
                }
            }
            segments.joinToString("/")
        }
        return when {
            collapsed.startsWith(PRIMARY_STORAGE_RELATIVE_PREFIX, ignoreCase = true) ->
                collapsed.substring(PRIMARY_STORAGE_RELATIVE_PREFIX.length)
            collapsed.equals(PRIMARY_STORAGE_RELATIVE_ROOT, ignoreCase = true) -> ""
            else -> collapsed
        }
    }

    private fun isCleanRelativeSegments(path: String): Boolean {
        if (path.isEmpty()) return true
        if (path[0] == '/' || path[path.length - 1] == '/' || path[0] == '.') return false
        var previous = path[0]
        for (index in 1 until path.length) {
            val current = path[index]
            if (previous == '/' && (current == '/' || current == '.')) return false
            previous = current
        }
        return true
    }
}

@JvmInline
value class VolumeId(val value: String) {
    init {
        require(value.isNotBlank()) { "Volume identifier must not be blank" }
    }
}

data class VolumePath(val volume: VolumeId, val normalizedPath: String) {
    init {
        require(normalizedPath.isNotEmpty()) { "Normalized path must not be empty" }
    }
}

enum class PathCasePolicy { SENSITIVE, INSENSITIVE }

object VolumeAwareComparison {
    fun matches(left: VolumePath, right: VolumePath, casePolicy: PathCasePolicy): Boolean =
        left.volume == right.volume && when (casePolicy) {
            PathCasePolicy.SENSITIVE -> left.normalizedPath == right.normalizedPath
            PathCasePolicy.INSENSITIVE ->
                left.normalizedPath.equals(right.normalizedPath, ignoreCase = true)
        }
}

object CanonicalAbsolutePrimaryPathPlan {
    fun generate(normalizedPath: String): String {
        require(!normalizedPath.isAsciiBlank()) { "Path must not be blank" }
        require('\r' !in normalizedPath && '\n' !in normalizedPath && '\u0000' !in normalizedPath) {
            "Path must not contain line breaks or NUL"
        }
        require(PhonePathV1.normalize(normalizedPath) == normalizedPath) {
            "Path must already be phone-path-v1 canonical"
        }
        return PRIMARY_STORAGE_ROOT + normalizedPath
    }
}
