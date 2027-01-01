package org.folderworx.ops

import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location

/**
 * Names for renaming several files at once. In [pattern], {name} is the old name without its
 * extension and {n} counts up; the extension is kept.
 */
data class RenamePlan(val pattern: String = "{name}", val find: String = "", val replace: String = "", val start: Int = 1) {
    fun preview(entries: List<Entry>): List<Pair<Entry, String>> {
        val width = (start + entries.size - 1).toString().length
        return entries.mapIndexed { i, e ->
            val full = e.location.name
            val dot = if (e.isDir) -1 else full.lastIndexOf('.')
            val stem = if (dot > 0) full.substring(0, dot) else full
            val ext = if (dot > 0) full.substring(dot) else ""
            val edited = if (find.isEmpty()) stem else stem.replace(find, replace)
            // One pass, so a "{n}" inside the old name stays as it is.
            // The lambda's result is used literally.
            e to TOKEN.replace(pattern) { m ->
                if (m.value == "{n}") (start + i).toString().padStart(width, '0') else edited
            } + ext
        }
    }

    companion object {
        private val TOKEN = Regex("\\{(name|n)\\}")

        /** What is wrong with these names, or null. [others] are names in the folder that are not being renamed. */
        fun problem(preview: List<Pair<Entry, String>>, others: Set<String>): String? {
            val names = preview.map { it.second.lowercase() }
            val taken = others.mapTo(HashSet()) { it.lowercase() }
            return when {
                preview.any { !Location.isSafeName(it.second) } -> "Some names are empty or contain “/”."
                names.toSet().size != names.size -> "Some files would get the same name. Add {n} to number them."
                names.any { it in taken } -> "Some names are already used in this folder."
                else -> null
            }
        }
    }
}
