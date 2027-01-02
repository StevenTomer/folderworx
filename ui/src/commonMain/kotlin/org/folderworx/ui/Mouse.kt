package org.folderworx.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.launch
import org.folderworx.vfs.Entry
import org.folderworx.vfs.Location

/** What a click on a file does when there is a mouse. */
class Clicks(
    /** Opens with one click instead of two. */
    val single: Boolean,
    val isSelected: (Entry) -> Boolean,
    val open: (Entry) -> Unit,
    /** Selects this one alone. */
    val only: (Entry) -> Unit,
    /** Ctrl: adds or removes one. */
    val toggle: (Entry) -> Unit,
    /** Shift: everything from the last one to this one. */
    val range: (Entry) -> Unit,
    /** The right button, at a place in the window. */
    val menu: (Entry, Offset) -> Unit,
)

/** Whether the mouse button went down on something that can be dragged away. */
class Hold { var on = false }

/** The part of a file by which it can be dragged. Everywhere else, dragging selects. */
fun Modifier.grip(hold: Hold) = pointerInput(hold) {
    awaitPointerEventScope { while (true) if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) hold.on = true }
}

/** Any button. What Compose has for this only sees the left one. */
internal suspend fun AwaitPointerEventScope.awaitPress(pass: PointerEventPass = PointerEventPass.Main): PointerInputChange {
    while (true) {
        val e = awaitPointerEvent(pass)
        if (e.type == PointerEventType.Press) e.changes.firstOrNull { it.changedToDownIgnoreConsumed() }?.let { return it }
    }
}

/** One click selects, two open. With a finger, one tap opens and a long press selects, as on a phone. */
@Composable
fun Modifier.clicks(e: Entry, clicks: Clicks): Modifier {
    val now by rememberUpdatedState(clicks)
    val inside = remember { MutableInteractionSource() }
    val hovered by inside.collectIsHoveredAsState()
    var at by remember { mutableStateOf<LayoutCoordinates?>(null) }
    return onGloballyPositioned { at = it }.hoverable(inside)
        .then(if (hovered) Modifier.background(MaterialTheme.colorScheme.onSurface.copy(alpha = .05f)) else Modifier)
        .pointerInput(e) {
            var last = 0L
            awaitEachGesture {
                val down = awaitPress()
                if (down.type == PointerType.Touch) {
                    var long = false
                    val up = try {
                        withTimeout(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() }
                    } catch (_: androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException) {
                        long = true
                        null
                    }
                    if (long) now.toggle(e) else if (up != null) { up.consume(); now.open(e) }
                    return@awaitEachGesture
                }
                val keys = currentEvent.keyboardModifiers
                val before = now.isSelected(e)
                when {
                    currentEvent.buttons.isSecondaryPressed -> {
                        if (!before) now.only(e)
                        now.menu(e, (at?.positionInRoot() ?: Offset.Zero) + down.position)
                        down.consume()
                        return@awaitEachGesture
                    }
                    !currentEvent.buttons.isPrimaryPressed -> return@awaitEachGesture
                    keys.isShiftPressed -> { now.range(e); return@awaitEachGesture }
                    // Already selected, this may be the start of dragging all of them.
                    !before && !keys.isCtrlPressed && !now.single -> now.only(e)
                }
                val second = down.uptimeMillis - last < viewConfiguration.doubleTapTimeoutMillis
                last = down.uptimeMillis
                // Not when the mouse has moved away or started dragging.
                val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                if ((up.position - down.position).getDistance() > viewConfiguration.touchSlop) return@awaitEachGesture
                when {
                    keys.isCtrlPressed -> { last = 0; now.toggle(e) }
                    now.single -> now.open(e)
                    second -> { last = 0; now.open(e) }
                    before -> now.only(e)
                }
            }
        }
}

/** Dragging from a spot without a name or icon selects what the box touches. A click below the files selects nothing. */
@Composable
fun Modifier.boxSelection(state: LazyGridState, files: (IntRange) -> List<Location>, selection: () -> Set<Location>, select: (Set<Location>) -> Unit, menu: (Offset) -> Unit, hold: Hold): Modifier {
    var box by remember { mutableStateOf<Rect?>(null) }
    var root by remember { mutableStateOf(Offset.Zero) }
    val color = MaterialTheme.colorScheme.primary
    val scope = rememberCoroutineScope()
    val now by rememberUpdatedState(Triple(files, selection, select))
    val open by rememberUpdatedState(menu)
    return onGloballyPositioned { root = it.positionInRoot() }.pointerInput(state) {
        awaitEachGesture {
            // Seen on the way out: whatever a file has used is not for the box.
            val down = awaitPress(PointerEventPass.Final)
            val held = hold.on.also { hold.on = false }
            fun chosenAt(i: Int) = now.first(i..i).isNotEmpty()
            fun items() = state.layoutInfo.visibleItemsInfo.map { it to Rect(Offset(it.offset.x.toFloat(), it.offset.y.toFloat()), it.size.toSize()) }
            if (down.type == PointerType.Touch || held) return@awaitEachGesture
            val onFile = items().any { it.second.contains(down.position) && chosenAt(it.first.index) }
            val (chosenFiles, chosen, choose) = now
            if (onFile && !(currentEvent.buttons.isPrimaryPressed && !currentEvent.keyboardModifiers.isShiftPressed)) return@awaitEachGesture
            if (currentEvent.buttons.isSecondaryPressed) { choose(emptySet()); open(root + down.position); return@awaitEachGesture }
            val before = if (currentEvent.keyboardModifiers.isCtrlPressed) chosen() else emptySet()
            if (!onFile) choose(before)
            val passed = HashSet<Location>()
            while (true) {
                val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                if (!c.pressed) break
                val b = Rect(minOf(down.position.x, c.position.x), minOf(down.position.y, c.position.y), maxOf(down.position.x, c.position.x), maxOf(down.position.y, c.position.y))
                if (box == null && b.width < viewConfiguration.touchSlop && b.height < viewConfiguration.touchSlop) continue
                c.consume()
                box = b
                val touched = items().filter { it.second.overlaps(b) }.flatMap { chosenFiles(it.first.index..it.first.index) }
                // What scrolled out of sight stays selected.
                passed.removeAll(items().flatMap { chosenFiles(it.first.index..it.first.index) }.toSet())
                passed += touched
                choose(before + passed)
                val edge = 24f * density
                if (c.position.y > size.height - edge) scope.launch { state.scrollBy(edge / 2) }
                if (c.position.y < edge) scope.launch { state.scrollBy(-edge / 2) }
            }
            box = null
        }
    }.drawWithContent {
        drawContent()
        box?.let {
            drawRect(color.copy(alpha = .15f), it.topLeft, Size(it.width, it.height))
            drawRect(color, it.topLeft, Size(it.width, it.height), style = Stroke(1f * density))
        }
    }
}
