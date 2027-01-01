package org.folderworx.data

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import org.folderworx.vfs.Location

class AndroidVolumes(private val context: Context) : Volumes {
    override fun list(): List<Volume> {
        val volumes = context.getSystemService(StorageManager::class.java).storageVolumes.mapNotNull { v ->
            val dir = v.directory ?: return@mapNotNull null
            if (v.state != Environment.MEDIA_MOUNTED && v.state != Environment.MEDIA_MOUNTED_READ_ONLY) return@mapNotNull null
            val stat = runCatching { StatFs(dir.path) }.getOrNull()
            Volume(
                if (v.isPrimary) "Internal storage" else v.getDescription(context),
                Location.local(dir.path), v.isRemovable, stat?.totalBytes ?: 0, stat?.availableBytes ?: 0,
            )
        }
        cached = volumes
        return volumes
    }

    @Volatile private var cached: List<Volume>? = null
    override fun roots(): List<String> = (cached ?: list()).map { it.location.path }

    override fun volumeOf(l: Location): Volume? = if (!l.isLocal) null else (cached ?: list()).firstOrNull { it.location.contains(l) }

    override val internal get() = Companion.internal
    override fun real(l: Location) = Companion.real(l)

    companion object {
        val internal get() = Location.local(Environment.getExternalStorageDirectory().path)
        /** Other names Android has for the internal storage lead to the usual one. */
        fun real(l: Location): Location {
            if (!l.isLocal) return l
            for (alias in listOf("/sdcard", "/mnt/sdcard", "/storage/self/primary"))
                if (l.path == alias || l.path.startsWith("$alias/")) return Location.local(internal.path + l.path.removePrefix(alias))
            return l
        }

        fun hasAccess() = Environment.isExternalStorageManager()
    }
}
