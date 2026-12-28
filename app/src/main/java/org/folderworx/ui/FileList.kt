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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.folderworx.AppGraph
import org.folderworx.data.Layout
import org.folderworx.integration.FileProvider
import org.folderworx.integration.Mime
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.Location
import kotlin.math.abs
import kotlin.math.roundToInt

val LocalDark = compositionLocalOf { false }
val LocalGraph = compositionLocalOf<AppGraph> { error("no graph") }

fun FileKind.icon(): ImageVector = when (this) {
    FileKind.FOLDER -> Icons.Default.Folder
    FileKind.DOCUMENT -> Icons.Default.Description
    FileKind.IMAGE -> Icons.Default.Image
    FileKind.VIDEO -> Icons.Default.Movie
    FileKind.AUDIO -> Icons.Default.MusicNote
    FileKind.ARCHIVE -> Icons.Default.FolderZip
    FileKind.APK -> Icons.Default.Android
    FileKind.TEXT -> Icons.AutoMirrored.Filled.Article
    FileKind.OTHER -> Icons.AutoMirrored.Filled.InsertDriveFile
}

/** What is being dragged inside the app. Other apps only see the clip data. */
class DraggedFiles(val locations: List<Location>)

sealed interface ListRow {
    val key: String
    data class Title(val text: String) : ListRow { override val key get() = "title $text" }
    data class File(val entry: Entry, val showPath: Boolean) : ListRow { override val key get() = entry.location.toString() }
}

/** The files, in whichever layout, with selection, dragging and fast scrolling. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileList(
    rows: List<ListRow>,
    layout: Layout,
    wide: Boolean,
    state: LazyGridState,
    selection: Set<Location>,
    selecting: Boolean,
    onOpen: (Entry) -> Unit,
    onSelect: (Set<Location>) -> Unit,
    onDrop: (DragAndDropEvent, Location) -> Boolean,
    header: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val files = remember(rows) { rows.filterIsInstance<ListRow.File>().map { it.entry } }
    val density = LocalDensity.current
    val currentSelection by rememberUpdatedState(selection)
    val currentRows by rememberUpdatedState(rows)
    val select by rememberUpdatedState(onSelect)
    val scope = rememberCoroutineScope()
    val view = LocalView.current

    Box(modifier) {
        LazyVerticalGrid(
            columns = if (layout == Layout.GRID) GridCells.Adaptive(116.dp) else GridCells.Fixed(1),
            state = state,
            contentPadding = PaddingValues(start = if (layout == Layout.GRID) 8.dp else 0.dp, end = if (layout == Layout.GRID) 16.dp else 0.dp, bottom = 16.dp),
            modifier = Modifier.fillMaxSize().then(
                // While selecting, sliding a finger down the icons selects everything it passes.
                if (selecting && layout != Layout.GRID) Modifier.pointerInput(Unit) {
                    val strip = with(density) { 64.dp.toPx() }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        if (down.position.x > strip) return@awaitEachGesture
                        fun rowAt(y: Float) = state.layoutInfo.visibleItemsInfo.firstOrNull { y >= it.offset.y && y < it.offset.y + it.size.height }?.index
                        val offset = if (header != null) 1 else 0
                        val from = rowAt(down.position.y) ?: return@awaitEachGesture
                        val before = currentSelection
                        var sliding = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val c = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) break
                            val dy = c.position.y - down.position.y
                            if (!sliding && abs(dy) > viewConfiguration.touchSlop && abs(dy) > abs(c.position.x - down.position.x)) sliding = true
                            if (sliding) {
                                c.consume()
                                val to = rowAt(c.position.y) ?: continue
                                val range = (minOf(from, to)..maxOf(from, to)).mapNotNull { (currentRows.getOrNull(it - offset) as? ListRow.File)?.entry?.location }
                                select(before + range)
                                val edge = with(density) { 56.dp.toPx() }
                                if (c.position.y > size.height - edge) scope.launch { state.scroll { scrollBy(edge / 3) } }
                                if (c.position.y < edge) scope.launch { state.scroll { scrollBy(-edge / 3) } }
                            }
                        }
                    }
                } else Modifier,
            ),
        ) {
            if (header != null) item(key = "header", span = { GridItemSpan(maxLineSpan) }) { header() }
            items(rows, key = { it.key }, span = { if (it is ListRow.Title) GridItemSpan(maxLineSpan) else GridItemSpan(1) }, contentType = { it.javaClass }) { row ->
                when (row) {
                    is ListRow.Title -> SectionTitle(row.text)
                    is ListRow.File -> {
                        val e = row.entry
                        val chosen = e.location in selection
                        val tile = Modifier
                            .combinedClickable(
                                onLongClickLabel = "Select",
                                onLongClick = {
                                    // A long press selects. Keep moving and the selection comes along.
                                    val now = if (e.location in currentSelection) currentSelection else currentSelection + e.location
                                    select(now)
                                    startDrag(view, files.filter { it.location in now })
                                },
                            ) { if (selecting) onSelect(if (chosen) selection - e.location else selection + e.location) else onOpen(e) }
                            .then(if (e.isDir) Modifier.dropTarget(e.location, onDrop) else Modifier)
                            .semantics { selected = chosen }
                        when (layout) {
                            Layout.GRID -> GridTile(e, chosen, selecting, row.showPath, tile)
                            Layout.DETAILS -> if (wide && !row.showPath) WideRow(e, chosen, selecting, tile) else TwoLineRow(e, chosen, selecting, row.showPath, tile)
                            Layout.COMPACT -> CompactRow(e, chosen, selecting, row.showPath, tile)
                        }
                    }
                }
            }
        }
        FastScroller(state, rows.size, Modifier.align(Alignment.CenterEnd))
    }
}

private fun startDrag(view: View, entries: List<Entry>) {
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

/** Accepts files dragged from this app or another one, and lights up while they hover. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.dropTarget(to: Location, onDrop: (DragAndDropEvent, Location) -> Boolean): Modifier {
    var over by remember { mutableStateOf(false) }
    val drop by rememberUpdatedState(onDrop)
    val target = remember(to) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { over = true }
            override fun onExited(event: DragAndDropEvent) { over = false }
            override fun onEnded(event: DragAndDropEvent) { over = false }
            override fun onDrop(event: DragAndDropEvent) = drop(event, to)
        }
    }
    return dragAndDropTarget({ e ->
        val own = e.toAndroidDragEvent().localState as? DraggedFiles
        own == null || own.locations.none { it == to || it.contains(to) }
    }, target).then(if (over) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = .25f)) else Modifier)
}

@Composable
fun SectionTitle(text: String) = Text(
    text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp),
)

/** A thumbnail when there is one, otherwise the icon for this kind of file. */
@Composable
fun FileIcon(e: Entry, size: Dp, modifier: Modifier = Modifier) {
    val kind = FileKind.of(e)
    val thumbs = LocalGraph.current.thumbnails
    val px = with(LocalDensity.current) { size.roundToPx() }
    val picture by produceState(if (thumbs.possible(e)) thumbs.cached(e, px) else null, e, px) {
        if (value == null && thumbs.possible(e)) value = thumbs.load(e, px)
    }
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        val p = picture
        if (p != null) {
            Image(
                p.asImageBitmap(), null, contentScale = if (kind == FileKind.APK) ContentScale.Fit else ContentScale.Crop,
                // Pages are recognized by their top, pictures by their middle.
                alignment = if (kind == FileKind.DOCUMENT) Alignment.TopCenter else Alignment.Center,
                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(size / 10)).then(
                    if (kind == FileKind.APK) Modifier else Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(size / 10)),
                ),
            )
            if (kind == FileKind.VIDEO && size > 60.dp) Icon(kind.icon(), null, Modifier.align(Alignment.BottomStart).padding(4.dp).size(18.dp), tint = androidx.compose.ui.graphics.Color.White)
        } else Icon(kind.icon(), null, Modifier.size(minOf(size * .8f, 64.dp)), tint = kindColor(kind, LocalDark.current))
    }
}

@Composable
private fun background(chosen: Boolean) = if (chosen) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent

@Composable
private fun Mark(chosen: Boolean) = Icon(
    if (chosen) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked, null,
    tint = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.size(22.dp),
)

/** "12 items" for a folder, counted when it comes into view. */
@Composable
private fun folderCount(e: Entry): String? {
    if (!e.isDir || !e.location.isLocal) return null
    val hidden = LocalGraph.current.prefs.collectAsStateWithLifecycle().value?.showHidden == true
    val n by produceState<Int?>(null, e, hidden) {
        value = withContext(Dispatchers.IO) { runCatching { java.io.File(e.location.path).list()?.count { hidden || !it.startsWith(".") } }.getOrNull() }
    }
    return n?.let(::items)
}

fun placeOf(l: Location, graph: AppGraph): String {
    val dir = l.parent ?: return ""
    val v = graph.volumes.volumeOf(dir) ?: return dir.path
    return v.name + dir.path.removePrefix(v.location.path).replace("/", " › ")
}

@Composable
private fun TwoLineRow(e: Entry, chosen: Boolean, selecting: Boolean, showPath: Boolean, modifier: Modifier) {
    Row(
        Modifier.fillMaxWidth().background(background(chosen)).then(modifier).heightIn(min = 60.dp).padding(start = 16.dp, end = 20.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileIcon(e, 40.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(e.name, style = MaterialTheme.typography.bodyLarge, maxLines = 8, overflow = TextOverflow.Ellipsis)
            val facts = listOfNotNull(if (e.isDir) folderCount(e) else formatSize(e.size), formatDate(e.modified).ifEmpty { null })
            Text(facts.joinToString("  ·  "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            if (showPath) Text(
                placeOf(e.location, LocalGraph.current), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.StartEllipsis,
            )
        }
        if (selecting) { Spacer(Modifier.width(8.dp)); Mark(chosen) }
    }
}

val SizeWidth = 96.dp
val TypeWidth = 90.dp
val DateWidth = 130.dp

@Composable
private fun WideRow(e: Entry, chosen: Boolean, selecting: Boolean, modifier: Modifier) {
    val small = MaterialTheme.typography.bodyMedium
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().background(background(chosen)).then(modifier).heightIn(min = 48.dp).padding(start = 16.dp, end = 24.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileIcon(e, 32.dp)
        Spacer(Modifier.width(14.dp))
        Text(e.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f), maxLines = 8, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(12.dp))
        Text(if (e.isDir) folderCount(e).orEmpty() else formatSize(e.size), Modifier.width(SizeWidth), dim, style = small, maxLines = 1)
        Text(if (e.isDir) "Folder" else e.extension.uppercase().ifEmpty { "File" }, Modifier.width(TypeWidth), dim, style = small, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(formatDate(e.modified), Modifier.width(DateWidth), dim, style = small, maxLines = 1)
        // Always the same width, so the columns stay put when selecting starts.
        Box(Modifier.size(22.dp)) { if (selecting) Mark(chosen) }
    }
}

@Composable
private fun CompactRow(e: Entry, chosen: Boolean, selecting: Boolean, showPath: Boolean, modifier: Modifier) {
    Row(
        Modifier.fillMaxWidth().background(background(chosen)).then(modifier).heightIn(min = 48.dp).padding(start = 16.dp, end = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileIcon(e, 26.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(e.name, style = MaterialTheme.typography.bodyMedium, maxLines = 8, overflow = TextOverflow.Ellipsis)
            if (showPath) Text(placeOf(e.location, LocalGraph.current), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.StartEllipsis)
        }
        Spacer(Modifier.width(10.dp))
        if (!e.isDir) Text(formatSize(e.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (selecting) { Spacer(Modifier.width(8.dp)); Mark(chosen) }
    }
}

@Composable
private fun GridTile(e: Entry, chosen: Boolean, selecting: Boolean, showPath: Boolean, modifier: Modifier) {
    Column(
        Modifier.padding(3.dp).clip(RoundedCornerShape(10.dp)).background(background(chosen)).then(modifier).padding(5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
            FileIcon(e, maxWidth)
            if (selecting) Box(Modifier.align(Alignment.TopEnd).padding(4.dp).background(MaterialTheme.colorScheme.surface, CircleShape)) { Mark(chosen) }
        }
        Text(
            e.name, style = MaterialTheme.typography.bodySmall, maxLines = 3, minLines = 2, overflow = TextOverflow.Ellipsis,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(top = 4.dp),
        )
        if (showPath) Text(e.location.parent?.name.orEmpty(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A handle on the right for long lists. */
@Composable
private fun FastScroller(state: LazyGridState, count: Int, modifier: Modifier) {
    val info by remember(state) {
        derivedStateOf {
            val l = state.layoutInfo
            val shown = l.visibleItemsInfo
            if (shown.isEmpty() || l.totalItemsCount < shown.size * 3) null
            else Triple(shown.first().index.toFloat() / (l.totalItemsCount - shown.size).coerceAtLeast(1), l.totalItemsCount, shown.size)
        }
    }
    val i = info ?: return
    val scope = rememberCoroutineScope()
    var grabbed by remember { mutableStateOf<Float?>(null) }
    BoxWithConstraints(modifier.fillMaxHeight().width(28.dp).padding(vertical = 4.dp)) {
        val handle = 52.dp
        val travel = with(LocalDensity.current) { (maxHeight - handle).toPx() }.coerceAtLeast(1f)
        val at = grabbed ?: i.first.coerceIn(0f, 1f)
        LaunchedEffect(count) { grabbed = null }
        Box(
            Modifier.align(Alignment.TopEnd).offset { IntOffset(0, (at * travel).roundToInt()) }.width(28.dp).height(handle)
                .pointerInput(travel) {
                    detectVerticalDragGestures(
                        onDragStart = { grabbed = info?.first?.coerceIn(0f, 1f) },
                        onDragEnd = { grabbed = null }, onDragCancel = { grabbed = null },
                    ) { change, dy ->
                        change.consume()
                        val to = ((grabbed ?: 0f) + dy / travel).coerceIn(0f, 1f)
                        grabbed = to
                        info?.let { scope.launch { state.scrollToItem((to * (it.second - it.third)).roundToInt().coerceAtLeast(0)) } }
                    }
                }.semantics { contentDescription = "Scroll handle" },
            contentAlignment = Alignment.CenterEnd,
        ) {
            Box(
                Modifier.padding(end = 4.dp).width(if (grabbed != null) 9.dp else 6.dp).height(handle)
                    .background(if (grabbed != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = .6f), CircleShape),
            )
        }
    }
}
