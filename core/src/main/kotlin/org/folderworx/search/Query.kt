package org.folderworx.search

import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileKind

enum class Age(val label: String, val days: Int) { DAY("Last 24 hours", 1), WEEK("Last 7 days", 7), MONTH("Last 30 days", 30), YEAR("Last year", 365) }

enum class SizeRange(val label: String, val bytes: LongRange) {
    SMALL("Under 1 MB", 0L until 1_000_000L),
    MEDIUM("1 to 100 MB", 1_000_000L until 100_000_000L),
    LARGE("100 MB to 1 GB", 100_000_000L until 1_000_000_000L),
    HUGE("Over 1 GB", 1_000_000_000L..Long.MAX_VALUE),
}

data class Filter(val kind: FileKind? = null, val age: Age? = null, val size: SizeRange? = null) {
    val active get() = kind != null || age != null || size != null

    fun accepts(e: Entry, now: Long = System.currentTimeMillis()): Boolean =
        (kind == null || kind.accepts(e)) &&
            (age == null || e.modified >= now - age.days * 86_400_000L) &&
            (size == null || !e.isDir && e.size in size.bytes)
}

/** What was typed: every word must be somewhere in the name. "*" and "?" work as wildcards. */
class NameQuery(text: String) {
    private val words = text.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    private val patterns = words.map { w ->
        if ('*' !in w && '?' !in w) null
        else Regex(w.map { c -> when (c) { '*' -> ".*"; '?' -> "."; else -> Regex.escape(c.toString()) } }.joinToString(""))
    }
    val isEmpty get() = words.isEmpty()
    /** Parts without wildcards, for asking an index. */
    val literals = words.flatMap { it.split('*', '?') }.filter { it.isNotEmpty() }

    fun matches(name: String): Boolean {
        val n = name.lowercase()
        return words.indices.all { i -> patterns[i]?.matches(n) ?: (words[i] in n) }
    }

    /** Lower is better: exact name, then start of the name, then start of a word, then anywhere. */
    fun rank(name: String): Int {
        val n = name.lowercase()
        val w = words.firstOrNull() ?: return 0
        val at = n.indexOf(w)
        return when {
            n == w || n.substringBeforeLast('.') == w -> 0
            at == 0 -> 1
            at > 0 && !n[at - 1].isLetterOrDigit() -> 2
            else -> 3
        }
    }
}
