package org.folderworx.data

import org.folderworx.vfs.Location

data class Volume(val name: String, val location: Location, val removable: Boolean, val total: Long, val free: Long)

/** The storage of this device. */
interface Volumes {
    fun list(): List<Volume>
    fun roots(): List<String>
    fun volumeOf(l: Location): Volume?
    /** Where a person's own files are. */
    val internal: Location
    /** The usual name of a place that has several. */
    fun real(l: Location): Location
}
