package org.folderworx.text

import org.mozilla.universalchardet.UniversalDetector
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object Encodings {
    val common = listOf("UTF-8", "UTF-16LE", "UTF-16BE", "windows-1252", "windows-1250", "windows-1251", "ISO-8859-1", "ISO-8859-15", "Shift_JIS", "GB18030", "Big5", "EUC-KR")

    fun isUtf8(b: ByteArray) = strict(b, 0, Charsets.UTF_8) != null

    fun strict(b: ByteArray, from: Int, c: Charset): String? = try {
        c.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b, from, b.size - from)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    fun guess(b: ByteArray): Charset? {
        val d = UniversalDetector()
        d.handleData(b)
        d.dataEnd()
        return d.detectedCharset?.let { runCatching { Charset.forName(it) }.getOrNull() }?.takeIf { strict(b, 0, it) != null }
    }
}

enum class LineEnd(val chars: String, val label: String) { LF("\n", "Unix (LF)"), CRLF("\r\n", "Windows (CRLF)"), CR("\r", "Old Mac (CR)") }

/** A text and everything needed to write it back exactly the way it was. */
data class TextFile(val text: String, val charset: Charset, val bom: Boolean, val lineEnd: LineEnd, val binary: Boolean) {
    /** Null when some characters don't exist in this encoding. */
    fun encode(now: String): ByteArray? = try {
        val out = charset.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(now))
        val mark = if (bom) BOMS.first { it.first == charset }.second else ByteArray(0)
        mark + ByteArray(out.remaining()).also { out.get(it) }
    } catch (_: CharacterCodingException) {
        null
    }

    companion object {
        /** Bigger files are shown in parts and can't be edited. */
        const val EDIT_LIMIT = 5_000_000L

        private val BOMS = listOf(
            Charsets.UTF_8 to byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()),
            Charsets.UTF_16LE to byteArrayOf(0xFF.toByte(), 0xFE.toByte()),
            Charsets.UTF_16BE to byteArrayOf(0xFE.toByte(), 0xFF.toByte()),
        )

        fun decode(b: ByteArray, wanted: Charset? = null): TextFile {
            val mark = BOMS.firstOrNull { (_, m) -> b.size >= m.size && m.indices.all { b[it] == m[it] } }?.takeIf { wanted == null || wanted == it.first }
            val from = mark?.second?.size ?: 0
            val charset = wanted ?: mark?.first ?: if (Encodings.isUtf8(b)) Charsets.UTF_8 else Encodings.guess(b) ?: Charset.forName("windows-1252")
            val text = String(b, from, b.size - from, charset)
            return TextFile(text, charset, mark != null, lineEnd(text), '\u0000' in text)
        }

        fun lineEnd(text: String): LineEnd {
            var lf = 0
            var crlf = 0
            var cr = 0
            for (i in text.indices) when (text[i]) {
                '\n' -> if (i > 0 && text[i - 1] == '\r') crlf++ else lf++
                '\r' -> if (i + 1 >= text.length || text[i + 1] != '\n') cr++
            }
            return if (crlf > lf && crlf >= cr) LineEnd.CRLF else if (cr > lf) LineEnd.CR else LineEnd.LF
        }

        /** Cuts a big UTF-8 file into parts without splitting a character. Returns where the part really ends. */
        fun cut(b: ByteArray, length: Int, charset: Charset, isLast: Boolean): Int {
            if (isLast) return length
            for (i in length - 1 downTo maxOf(0, length - 100_000)) if (b[i] == '\n'.code.toByte()) return if (charset == Charsets.UTF_16LE && i + 2 <= length) i + 2 else i + 1
            if (charset != Charsets.UTF_8) return length and 1.inv()
            var lead = length - 1
            while (lead > 0 && lead > length - 4 && b[lead].toInt() and 0xC0 == 0x80) lead--
            val first = b[lead].toInt() and 0xFF
            val size = if (first >= 0xF0) 4 else if (first >= 0xE0) 3 else if (first >= 0xC0) 2 else 1
            return if (lead > 0 && lead + size > length) lead else length
        }
    }
}
