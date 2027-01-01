package org.folderworx.integration

import org.folderworx.vfs.FileKind

object Mime {
    /** The system's own table. Set before anything else happens. */
    @Volatile var system: (extension: String) -> String? = { null }

    /** Types Android's own table lacks, or did on older versions. */
    private val more = mapOf(
        "md" to "text/markdown", "log" to "text/plain", "conf" to "text/plain", "cfg" to "text/plain", "ini" to "text/plain",
        "toml" to "text/plain", "yaml" to "text/plain", "yml" to "text/plain", "srt" to "application/x-subrip",
        "7z" to "application/x-7z-compressed", "rar" to "application/vnd.rar", "epub" to "application/epub+zip",
        "mkv" to "video/x-matroska", "opus" to "audio/ogg", "flac" to "audio/flac", "ly" to "text/x-lilypond",
        "apk" to "application/vnd.android.package-archive", "json" to "application/json",
    )

    fun of(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return system(ext) ?: more[ext]
            ?: if (FileKind.of(name) == FileKind.TEXT) "text/plain" else "application/octet-stream"
    }

    /** One type that covers them all, for sharing several files. */
    fun common(types: List<String>): String {
        val distinct = types.distinct()
        if (distinct.size == 1) return distinct.first()
        return distinct.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" } ?: "*/*"
    }

    fun matches(type: String, wanted: String) =
        wanted == "*/*" || type.equals(wanted, true) || wanted.endsWith("/*") && type.startsWith(wanted.dropLast(1), true)
}
