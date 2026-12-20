package io.github.shmemcat.shmemplay.domain

import java.text.Normalizer

const val PRIMARY_STORAGE_ROOT = "/storage/emulated/0/"

object PhonePathV1 {
    fun normalize(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val trimmed = value.trim()
        val slashed = if ('\\' in trimmed) trimmed.replace('\\', '/') else trimmed
        var path = if (isAscii(slashed)) slashed else Normalizer.normalize(slashed, Normalizer.Form.NFC)
        while (path.startsWith("./")) path = path.substring(2)
        if (path.startsWith(PRIMARY_STORAGE_ROOT, ignoreCase = true)) {
            path = path.substring(PRIMARY_STORAGE_ROOT.length)
        }
        if (isCleanRelativeSegments(path)) return path
        val segments = ArrayDeque<String>()
        path.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeLast()
                else -> segments.addLast(segment)
            }
        }
        return segments.joinToString("/")
    }

    private fun isAscii(value: String): Boolean {
        for (index in 0 until value.length) {
            if (value[index].code >= 0x80) return false
        }
        return true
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
        require(normalizedPath.isNotBlank()) { "Path must not be blank" }
        require(PhonePathV1.normalize(normalizedPath) == normalizedPath) {
            "Path must already be phone-path-v1 canonical"
        }
        return PRIMARY_STORAGE_ROOT + normalizedPath
    }
}
