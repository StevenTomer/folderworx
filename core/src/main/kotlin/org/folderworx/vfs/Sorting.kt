package org.folderworx.vfs

enum class SortBy(val label: String) { NAME("Name"), MODIFIED("Modified"), SIZE("Size"), TYPE("Type") }

data class Sort(val by: SortBy = SortBy.NAME, val ascending: Boolean = true) {
    /** Folders come first, whichever way the rest is sorted. */
    fun comparator(): Comparator<Entry> {
        val main: Comparator<Entry> = when (by) {
            SortBy.NAME -> byName
            SortBy.MODIFIED -> compareBy { it.modified }
            SortBy.SIZE -> compareBy { it.size }
            SortBy.TYPE -> compareBy { it.extension }
        }
        val directed = if (ascending) main else main.reversed()
        return compareByDescending<Entry> { it.isDir }.then(directed).then(byName)
    }

    companion object {
        val byName = Comparator<Entry> { a, b -> compareNatural(a.name, b.name) }

        /** Compares like a person would: ignoring case, and "file 2" before "file 10". */
        fun compareNatural(a: String, b: String): Int {
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                if (a[i].isAsciiDigit() && b[j].isAsciiDigit()) {
                    var i0 = i
                    var j0 = j
                    while (i < a.length && a[i].isAsciiDigit()) i++
                    while (j < b.length && b[j].isAsciiDigit()) j++
                    while (i0 < i - 1 && a[i0] == '0') i0++
                    while (j0 < j - 1 && b[j0] == '0') j0++
                    if (i - i0 != j - j0) return (i - i0).compareTo(j - j0)
                    while (i0 < i) {
                        if (a[i0] != b[j0]) return a[i0].compareTo(b[j0])
                        i0++; j0++
                    }
                } else {
                    val c = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                    if (c != 0) return c
                    i++; j++
                }
            }
            val rest = (a.length - i).compareTo(b.length - j)
            return if (rest != 0) rest else a.compareTo(b)
        }

        private fun Char.isAsciiDigit() = this in '0'..'9'
    }
}
