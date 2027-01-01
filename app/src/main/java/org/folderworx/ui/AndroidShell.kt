package org.folderworx.ui

import android.app.Activity
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import org.folderworx.AndroidGraph
import org.folderworx.vfs.ContentFileSystem
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location

class AndroidShell(private val activity: Activity, private val graph: AndroidGraph) : Shell {
    override fun openText(l: Location) = activity.startActivity(TextActivity.intent(activity, l))
    override fun open(e: Entry, app: String) = graph.opener.open(activity, e, app)
    override fun share(entries: List<Entry>) = graph.opener.share(activity, entries)

    override fun accept(event: DragAndDropEvent): (() -> List<Location>)? {
        val e = event.toAndroidDragEvent()
        val uris = (0 until (e.clipData?.itemCount ?: 0)).mapNotNull { e.clipData.getItemAt(it).uri }
        if (uris.isEmpty()) return null
        activity.requestDragAndDropPermissions(e)
        return { uris.map { ContentFileSystem.location(graph.context, it) } }
    }

    override fun finish() = activity.finish()
    override fun deliver(files: List<Location>) = (activity as PickActivity).deliver(files)
    override fun save(to: Location) = (activity as PickActivity).save(to)
}
