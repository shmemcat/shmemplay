package io.github.shmemcat.shmemplay.domain

import java.nio.charset.StandardCharsets

object M3uWriterV1 {
    fun write(
        paths: List<String>,
        prefix: String? = null,
        includeTrailingNewline: Boolean = true,
    ): ByteArray {
        val normalizedPrefix = prefix?.let { rawPrefix ->
            require('\r' !in rawPrefix && '\n' !in rawPrefix && '\u0000' !in rawPrefix) {
                "Prefix must not contain line breaks or NUL"
            }
            val cleaned = nfcNormalize(rawPrefix.trimAscii().replace('\\', '/'))
            if (cleaned.isEmpty()) {
                null
            } else {
                val trimmed = cleaned.trimEnd('/')
                if (trimmed.isEmpty()) "/" else trimmed
            }
        }
        val records = paths.map { value ->
            require(!value.isAsciiBlank()) { "Paths must not be blank" }
            require('\r' !in value && '\n' !in value && '\u0000' !in value) {
                "Paths must not contain line breaks or NUL"
            }
            val path = nfcNormalize(value.trimAscii().replace('\\', '/'))
            require(path.any { it != '/' }) { "Paths must not be slash-only" }
            when {
                normalizedPrefix == null -> path
                normalizedPrefix == "/" -> if (path.startsWith('/')) path else "/$path"
                !path.startsWith("$normalizedPrefix/", ignoreCase = true) &&
                    !path.equals(normalizedPrefix, ignoreCase = true) ->
                    "$normalizedPrefix/${path.trimStart('/')}"
                else -> path
            }
        }
        if (records.isEmpty()) return byteArrayOf()
        val suffix = if (includeTrailingNewline) "\n" else ""
        return (records.joinToString("\n") + suffix).toByteArray(StandardCharsets.UTF_8)
    }
}
