package org.folderworx.ui

import android.content.ClipData
import android.content.ClipDescription
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import org.folderworx.integration.FileProvider
import org.folderworx.integration.Mime
import org.folderworx.vfs.Entry

internal fun startDrag(view: View, entries: List<Entry>) {
    if (entries.isEmpty()) return
    val files = entries.filter { !it.isDir }
    val clip = if (files.isEmpty()) ClipData.newPlainText("Folders", entries.joinToString("\n") { it.location.path })
    else ClipData(ClipDescription("Files", files.map { Mime.of(it.location.name) }.distinct().toTypedArray()), ClipData.Item(FileProvider.uriFor(files[0].location))).apply {
        // Android limits how much a drag can carry.
        files.drop(1).take(200).forEach { addItem(ClipData.Item(FileProvider.uriFor(it.location))) }
    }
    val shadow = DragLabel(view, entries.singleOrNull()?.name ?: items(entries.size))
    view.startDragAndDrop(clip, shadow, DraggedFiles(entries.map { it.location }), View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ)
}

/** What follows the finger: the file's name, or how many there are. It floats above the fingertip. */
private class DragLabel(view: View, text: String) : View.DragShadowBuilder(view) {
    private val d = view.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 15 * d; color = Color.WHITE }
    private val label = TextUtils.ellipsize(text, TextPaint(paint), 220 * d, TextUtils.TruncateAt.MIDDLE).toString()
    private val width = paint.measureText(label) + 28 * d

    override fun onProvideShadowMetrics(size: Point, touch: Point) {
        size.set(width.toInt(), (40 * d).toInt())
        touch.set(size.x / 2, (64 * d).toInt())
    }

    override fun onDrawShadow(canvas: Canvas) {
        val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xEE2A4D7E.toInt() }
        canvas.drawRoundRect(0f, 0f, width, 40 * d, 12 * d, 12 * d, back)
        canvas.drawText(label, 14 * d, 25.5f * d, paint)
    }
}
