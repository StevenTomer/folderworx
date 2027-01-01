package org.folderworx.vfs

enum class FileKind(val label: String) {
    FOLDER("Folders"), DOCUMENT("Documents"), IMAGE("Images"), VIDEO("Video"), AUDIO("Audio"),
    ARCHIVE("Archives"), APK("Apps"), TEXT("Text"), OTHER("Other");

    companion object {
        /** Offered as filter chips. Documents include text. */
        val filters = listOf(DOCUMENT, IMAGE, VIDEO, AUDIO, ARCHIVE, APK, FOLDER)

        private val byExtension = buildMap {
            fun put(kind: FileKind, list: String) = list.split(' ').forEach { put(it, kind) }
            put(DOCUMENT, "pdf doc docx dot dotx odt ods odp odg rtf xls xlsx xlsm ppt pptx epub mobi azw azw3 djvu ps pages numbers key gdoc")
            put(IMAGE, "jpg jpeg png gif webp bmp heic heif avif svg tif tiff ico dng cr2 nef arw raw psd")
            put(VIDEO, "mp4 mkv webm avi mov m4v 3gp ts mpg mpeg wmv flv ogv m2ts")
            put(AUDIO, "mp3 flac ogg opus m4a aac wav wma mid midi amr aiff ape m4b mka")
            put(ARCHIVE, "zip 7z rar tar gz tgz bz2 tbz2 tbz xz txz zst tzst jar cbz cbr iso lzma cab")
            put(APK, "apk apks apkm xapk")
            put(TEXT, "txt md log csv tsv json xml html htm css js mjs jsx tsx kt kts java py rb rs go c h cpp hpp cc cs php pl lua sh bash zsh fish bat ps1 ini cfg conf config properties toml yaml yml sql gradle tex srt vtt ass ly ily diff patch env rst org nfo m3u m3u8 vcf ics desktop service gitignore")
        }
        private val textNames = setOf("readme", "license", "makefile", "dockerfile", "changelog", "authors", "copying", ".bashrc", ".profile", ".gitignore", ".nomedia")

        fun of(e: Entry): FileKind = if (e.isDir) FOLDER else of(e.location.name)

        fun of(name: String): FileKind =
            byExtension[name.substringAfterLast('.', "").lowercase()] ?: if (name.lowercase() in textNames) TEXT else OTHER

        /** Archives that open in place. "file.txt.gz" is a compressed file rather than a folder, but reads the same way. */
        fun isBrowsableArchive(name: String) = of(name) == ARCHIVE
    }

    fun accepts(e: Entry): Boolean {
        val kind = of(e)
        return kind == this || this == DOCUMENT && kind == TEXT
    }
}
