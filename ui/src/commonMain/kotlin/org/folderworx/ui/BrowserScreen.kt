package org.folderworx.ui

import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.VerticalSplit
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.ViewModule
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.data.Layout
import org.folderworx.data.Prefs
import org.folderworx.ops.fraction
import org.folderworx.ops.Work
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.Location
import org.folderworx.vfs.Sort
import org.folderworx.vfs.SortBy

@Composable
fun BrowserScreen(model: BrowserModel, prefs: Prefs, shell: Shell) {
    val snackbar = remember { SnackbarHostState() }

    LifecycleResumeEffect(Unit) {
        model.tabs.getOrNull(model.tab)?.refresh()
        model.second?.refresh()
        onPauseOrDispose { }
    }
    LaunchedEffect(Unit) {
        model.messages.collect { m ->
            launch {
                snackbar.currentSnackbarData?.dismiss()
                val r = snackbar.showSnackbar(m.text, if (m.undo != null) "Undo" else null, duration = if (m.undo != null) SnackbarDuration.Long else SnackbarDuration.Short)
                if (r == SnackbarResult.ActionPerformed) m.undo?.let(model::undo)
            }
        }
    }

    CompositionLocalProvider(LocalDark provides isDark(model.graph.platform, prefs), LocalGraph provides model.graph) {
        Surface(Modifier.fillMaxSize()) {
            model.usageAt?.let { at ->
                UsageScreen(model, shell, at) { model.usageAt = null }
                return@Surface
            }
            model.comparing?.let { job ->
                CompareScreen(model, prefs, job) { model.comparing = null }
                return@Surface
            }
            if (model.settings) {
                SettingsScreen(model.graph, prefs) { model.settings = false }
                return@Surface
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val total = maxWidth
                val portrait = maxHeight > maxWidth
                val drawer = rememberDrawerState(DrawerValue.Closed)
                val focus = LocalFocusManager.current
                val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
                val scope = rememberCoroutineScope()
                val fixedSidebar = total >= 700.dp
                val drop: (DragAndDropEvent, Location) -> Boolean = { e, to -> dropped(model, shell, e, to) }
                val sidebar: @Composable () -> Unit = {
                    Sidebar(model, prefs, shell, drop, onSettings = { model.settings = true }) { scope.launch { drawer.close() } }
                }
                BackHandler(model.pane.canGoBack || model.pane.selection.isNotEmpty() || model.pane.query.isNotEmpty() || model.pane.filter.active || typing) {
                    if (typing) focus.clearFocus() else model.pane.back()
                }
                BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }

                val main: @Composable () -> Unit = {
                    Main(model, prefs, shell, if (fixedSidebar) null else ({ scope.launch { drawer.open() }; Unit }), portrait, drop, snackbar)
                }
                if (fixedSidebar) Row(Modifier.fillMaxSize()) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.width(if (total >= 1000.dp) 256.dp else 216.dp).fillMaxHeight()) { sidebar() }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Box(Modifier.weight(1f)) { main() }
                } else ModalNavigationDrawer({ ModalDrawerSheet(Modifier.width(300.dp)) { sidebar() } }, drawerState = drawer) { main() }
            }
            Dialogs(model, prefs, shell)
        }
    }
}

private fun dropped(model: BrowserModel, shell: Shell, event: DragAndDropEvent, to: Location): Boolean {
    model.graph.platform.dragged(event)?.let { own ->
        val sources = own.locations.filter { it.parent != to && it != to }
        if (sources.isEmpty()) return false
        // Within one volume or server a drag moves; across them it copies. Either way it is confirmed first.
        val same = sources.all { it.sameTree(to) && model.graph.volumes.volumeOf(it) == model.graph.volumes.volumeOf(to) }
        model.dialog = Dialog.ConfirmTransfer(sources, to, same)
        return true
    }
    model.import(to, shell.accept(event) ?: return false)
    return true
}

@Composable
private fun Main(
    model: BrowserModel, prefs: Prefs, shell: Shell, openMenu: (() -> Unit)?, portrait: Boolean,
    drop: (DragAndDropEvent, Location) -> Boolean, snackbar: SnackbarHostState,
) {
    val focus = LocalFocusManager.current
    Column(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).statusBarsPadding().imePadding()
            .onKeyEvent { k ->
                if (k.type != KeyEventType.KeyDown || !k.isCtrlPressed) return@onKeyEvent false
                when (k.key) {
                    Key.C -> model.clip(false)
                    Key.X -> model.clip(true)
                    Key.V -> model.paste()
                    Key.A -> model.pane.selectAll()
                    else -> return@onKeyEvent false
                }
                true
            },
    ) {
        TopRow(model, model.pane, openMenu, if (openMenu == null && model.mode is Mode.Browse) model else null)
        when (val m = model.mode) {
            is Mode.Pick -> Banner(if (m.multiple) "Choose files" else "Choose a file")
            is Mode.SaveHere -> Banner(if (m.count == 1) "Choose a folder to save the file in" else "Choose a folder to save ${m.count} files in")
            Mode.Browse -> Unit
        }
        if (model.tabs.size > 1) Tabs(model)

        val second = model.second
        if (second == null) PaneView(model, model.tabs[model.tab], prefs, shell, null, drop, Modifier.weight(1f).fillMaxWidth(), openMenu != null)
        else {
            val panes: @Composable (Modifier) -> Unit = { mod ->
                PaneView(model, model.tabs[model.tab], prefs, shell, !model.secondActive, drop, mod.onTouch { if (model.secondActive) { focus.clearFocus(); model.secondActive = false } })
                PaneView(model, second, prefs, shell, model.secondActive, drop, mod.onTouch { if (!model.secondActive) { focus.clearFocus(); model.secondActive = true } })
            }
            if (portrait) Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) { panes(Modifier.weight(1f).fillMaxWidth()) }
            else Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(3.dp)) { panes(Modifier.weight(1f).fillMaxHeight()) }
        }

        SnackbarHost(snackbar)
        OperationStrip(model)
        // While typing, the results get the room instead.
        val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        if (!typing || model.pane.selection.isNotEmpty()) Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Box(Modifier.fillMaxWidth().navigationBarsPadding()) {
                when (val m = model.mode) {
                    is Mode.Pick -> PickBar(model, shell, m)
                    is Mode.SaveHere -> SaveBar(model, shell)
                    Mode.Browse -> when {
                        model.pane.place == Place.Bin -> BinBar(model)
                        model.second != null -> TwoPaneBar(model, shell)
                        model.pane.selection.isNotEmpty() -> SelectionBar(model, shell, prefs.favorites)
                        else -> NormalBar(model, prefs)
                    }
                }
            }
        }
    }
}

/** Notices a touch without taking it away from whatever is underneath. */
private fun Modifier.onTouch(action: () -> Unit) = pointerInput(action) {
    awaitPointerEventScope {
        while (true) if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) action()
    }
}

@Composable
private fun Banner(text: String) = Surface(color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.fillMaxWidth()) {
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun TopRow(model: BrowserModel, pane: PaneModel, openMenu: (() -> Unit)?, panes: BrowserModel?) {
    val field = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    DisposableEffect(model) { model.searchNow = { runCatching { field.requestFocus() } }; onDispose { model.searchNow = {} } }
    LaunchedEffect(model.searchAsked) { if (model.searchAsked > 0) field.requestFocus() }
    Row(Modifier.fillMaxWidth().padding(start = if (openMenu == null) 12.dp else 4.dp, end = 12.dp, top = 8.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        if (openMenu != null) IconButton(openMenu) { Icon(Icons.Default.Menu, "Places") }
        Row(
            Modifier.weight(1f).height(48.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(24.dp))
                .pointerInput(Unit) { detectTapGestures { field.requestFocus(); keyboard?.show() } }.padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Box(Modifier.weight(1f)) {
                if (pane.query.isEmpty()) Text("Search files", color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                BasicTextField(
                    pane.query, pane::type, Modifier.fillMaxWidth().focusRequester(field).onFocusChanged { model.inSearch = it.isFocused }.semantics { contentDescription = "Search files" }, singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                )
            }
            if (pane.query.isNotEmpty()) IconButton({ pane.clearSearch(); focus.clearFocus() }) { Icon(Icons.Default.Close, "Clear search") }
        }
        // A wide screen has room for this next to the search box. On a phone it is under More.
        if (panes != null) IconButton({ panes.toggleTwoPanes() }) {
            val on = panes.second != null
            Icon(Icons.Default.VerticalSplit, if (on) "One folder" else "Two folders", tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Tabs(model: BrowserModel) = Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
    model.tabs.forEachIndexed { i, t ->
        val on = i == model.tab
        MenuArea(model, {
            entry("Close tab", model.tabs.size > 1) { model.closeTab(i) }
            entry("Close the others", model.tabs.size > 1) { model.closeOtherTabs(i) }
            line()
            entry("New tab") { model.addTab() }
            (t.place as? Place.Folder)?.let { copyAddress(it.location) }
        }) { Row(
            Modifier.height(40.dp).background(if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(10.dp))
                .clickable { model.showTab(i) }.padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(titleOf(t.place, model), style = MaterialTheme.typography.labelLarge, maxLines = 1)
            IconButton({ model.closeTab(i) }, Modifier.size(40.dp)) { Icon(Icons.Default.Close, "Close tab", Modifier.size(16.dp)) }
        } }
    }
}

fun titleOf(p: Place, model: BrowserModel): String = when (p) {
    Place.Home -> "Start"
    Place.Bin -> "Trash"
    is Place.Folder -> nameOf(p.location, model)
}

/** The way to a folder. An archive hangs below the folder it lies in. */
fun trail(l: Location): List<Location> =
    if (l.scheme != Location.ARCHIVE) l.ancestry() else trail(ArchiveFileSystem.container(l).let { it.parent ?: it }) + l.ancestry()

/** Without the system folders above a storage volume, which mean nothing to anyone. */
fun shownTrail(l: Location, model: BrowserModel): List<Location> {
    val all = trail(l)
    val volume = all.lastOrNull { it.isLocal }?.let { model.graph.volumes.volumeOf(it) }?.location
    return all.filter { !it.isLocal || volume == null || volume.contains(it) }
}

fun nameOf(l: Location, model: BrowserModel): String = if (l.scheme == Location.ARCHIVE && l.isRoot) ArchiveFileSystem.container(l).name else
    model.graph.volumes.volumeOf(l)?.takeIf { it.location == l }?.name
        ?: if (l.isRoot && l.scheme == Location.PEER) model.graph.links.nameOf(l.authority) else if (l.isRoot) model.graph.servers.find(l.authority)?.name ?: if (l.scheme == Location.SAF) model.graph.platform.driveName(l) else "/" else l.name

@Composable
private fun PaneView(
    model: BrowserModel, pane: PaneModel, prefs: Prefs, shell: Shell, active: Boolean?,
    drop: (DragAndDropEvent, Location) -> Boolean, modifier: Modifier, shortcuts: Boolean = true,
) {
    val edge = if (active == true) Modifier.border(2.dp, MaterialTheme.colorScheme.primary) else Modifier
    Column(modifier.then(edge)) {
        Breadcrumbs(model, prefs, pane, drop)
        // With a mouse, nothing may move between the two clicks of a double-click.
        if (active != false || model.graph.platform.hasMouse) FilterChips(model, pane)
        val folder = pane.folder
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().then(if (folder != null) Modifier.dropTarget(folder, drop) else Modifier)) {
            val wide = maxWidth >= 600.dp
            val mouse = model.graph.platform.hasMouse
            var menu by remember { mutableStateOf<androidx.compose.ui.geometry.Offset?>(null) }
            if (mouse) ContextMenu(model, pane, shell, prefs, menu) { menu = null }
            val focus = LocalFocusManager.current
            val hits = pane.showsHits
            // Each place has its own scroll position, kept for when you come back.
            val key: Any = if (hits) "search" else pane.place
            androidx.compose.runtime.key(key) {
                val saved = pane.scroll[pane.place].takeIf { !hits }
                val state = rememberLazyGridState(saved?.first ?: 0, saved?.second ?: 0)
                val at = pane.place
                DisposableEffect(Unit) { onDispose { if (!hits) pane.scroll[at] = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset } }

                // Looking through the list means the typing is done.
                LaunchedEffect(state.isScrollInProgress) { if (state.isScrollInProgress) focus.clearFocus() }
                val rows = remember(pane.hits, pane.entries, pane.recent, key, pane.query) {
                    when {
                        hits && pane.query.isBlank() -> pane.hits.sortedByDescending { it.entry.modified }.map { ListRow.File(it.entry, true) }
                        hits -> buildList<ListRow> {
                            var last: Where? = null
                            for (h in pane.hits) {
                                if (h.where != last && pane.folder != null) add(ListRow.Title(h.where.label))
                                last = h.where
                                add(ListRow.File(h.entry, h.where != Where.HERE))
                            }
                        }
                        at == Place.Home -> pane.recent.map { ListRow.File(it, true) }
                        else -> pane.entries.map { ListRow.File(it, false) }
                    }
                }
                Column {
                    if (wide && !hits && folder != null && pane.view.layout == Layout.DETAILS) ColumnTitles(model, pane)
                    if (pane.loading || pane.searching || mouse && pane.refreshing) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp)) else Spacer(Modifier.height(2.dp))
                    if (pane.searching && pane.query.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Searching… ${pane.hits.size} found", Modifier.weight(1f).padding(start = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton({ pane.stopSearch() }) { Text("Stop") }
                    }
                    pane.searchNote?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall) }
                    Pullable(pane, !mouse, Modifier.weight(1f).onRightClick { pane.selection = emptySet(); menu = it }) {
                        when {
                            at == Place.Bin && !hits -> BinList(pane, Modifier.fillMaxSize()) { menu = it }
                            pane.error != null && !hits -> {
                                val net = model.graph.platform.localNetwork { pane.refresh() }
                                // Android gives no clear error for this; connections just never answer.
                                if (folder?.isNetwork == true && model.graph.servers.find(folder.authority)?.seemsLocal != false && !net.allowed)
                                    Notice("Android has not allowed FolderWorX to reach devices on your own network.", Modifier.fillMaxSize(), "Allow") { net.ask() }
                                else Notice(pane.error!!, Modifier.fillMaxSize()) { pane.refresh() }
                            }
                            rows.isEmpty() && !pane.loading && !pane.searching && at != Place.Home ->
                                Notice(if (hits) "Nothing found." else if (pane.filter.active) "Nothing here matches the filter." else "This folder is empty.", Modifier.fillMaxSize())
                            else -> { pane.grid = state; FileList(
                                rows, if (at == Place.Home && !hits) Layout.DETAILS else pane.view.layout, wide, state, pane.selection, pane.selection.isNotEmpty() && !mouse,
                                onOpen = { focus.clearFocus(); model.open(shell, it) },
                                onSelect = { s -> if (model.mode is Mode.Browse) pane.selection = s else if ((model.mode as? Mode.Pick)?.multiple == true) pane.selection = s },
                                onDrop = drop,
                                clicks = if (!mouse) null else Clicks(
                                    prefs.singleClick, { it.location in pane.selection }, { focus.clearFocus(); model.open(shell, it) },
                                    only = { focus.clearFocus(); pane.pick(it.location, false) },
                                    toggle = { focus.clearFocus(); pane.toggle(it.location); pane.cursor = it.location; pane.anchor = it.location },
                                    range = { focus.clearFocus(); pane.pick(it.location, true) },
                                    menu = { _, p -> menu = p },
                                ),
                                onEmptyMenu = { menu = it },
                                header = if (at == Place.Home && !hits) ({ HomeHeader(model, prefs, shell, shortcuts) }) else null,
                                modifier = Modifier.fillMaxSize(),
                            ) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Notice(text: String, modifier: Modifier, button: String = "Try again", retry: (() -> Unit)? = null) = Column(
    // Scrolls so that it can be pulled down to refresh, too.
    modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    if (retry != null) TextButton(retry) { Text(button) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Breadcrumbs(model: BrowserModel, prefs: Prefs, pane: PaneModel, drop: (DragAndDropEvent, Location) -> Boolean) {
    val scroll = rememberScrollState()
    Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ pane.back() }, enabled = pane.canGoBack || pane.showsHits || pane.selection.isNotEmpty()) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        if (pane.address != null) { AddressField(model, pane, Modifier.weight(1f)); return@Row }
        val mouse = LocalPlatform.current.hasMouse
        // The empty part of the line is for typing, as in other file managers.
        Row(Modifier.weight(1f).then(if (mouse) Modifier.pointerInput(pane) { detectTapGestures { model.askAddress(pane) } } else Modifier).horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
            val folder = pane.folder
            if (folder == null) Text(titleOf(pane.place, model), Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.titleSmall)
            else {
                val steps = shownTrail(folder, model)
                steps.forEachIndexed { i, l ->
                    if (i > 0) Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    MenuArea(model, { folder(l, prefs) { pane.go(Place.Folder(l)) }; line(); entry("Type an address…") { model.askAddress(pane) } }) { Text(
                        nameOf(l, model), maxLines = 1,
                        style = if (i == steps.lastIndex) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                        color = if (i == steps.lastIndex) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.dropTarget(l, drop)
                            .combinedClickable(onLongClickLabel = "Copy or type a path", onLongClick = { model.askAddress(pane, l) }) { pane.go(Place.Folder(l)) }
                            .heightIn(min = 44.dp).padding(horizontal = 8.dp, vertical = 12.dp),
                    ) }
                }
            }
        }
        val roomy = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } >= 600.dp
        if (roomy) IconButton({ model.askAddress(pane) }) { Icon(Icons.Default.Edit, "Type an address", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        pane.folder?.let { f ->
            val on = f in prefs.favorites
            IconButton({ model.toggleFavorite(f) }) {
                Icon(if (on) Icons.Default.Star else Icons.Default.StarBorder, if (on) "Remove from favorites" else "Add to favorites", tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (pane.canGoForward) IconButton({ pane.forward() }) { Icon(Icons.AutoMirrored.Filled.ArrowForward, "Forward") }
        val n = pane.selection.size
        if (roomy) IconButton({ pane.pull() }) { Icon(Icons.Default.Refresh, "Refresh", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        val note = if (n > 0) "$n selected" else if (pane.folder != null && !pane.showsHits && !pane.loading) items(pane.total) else ""
        if (note.isNotEmpty()) Text(note, Modifier.padding(horizontal = 14.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    LaunchedEffect(pane.place, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
}

/** The path as text. Enter goes there, Escape leaves it as it was. */
@Composable
private fun AddressField(model: BrowserModel, pane: PaneModel, modifier: Modifier) {
    val focus = remember { FocusRequester() }
    val place = remember { pane.place }
    LaunchedEffect(Unit) { focus.requestFocus() }
    // Having gone elsewhere some other way, it would be out of date.
    LaunchedEffect(pane.place) { if (pane.place != place) pane.address = null }
    DisposableEffect(Unit) { onDispose { model.inAddress = false; pane.address = null } }
    val value = pane.address ?: return
    Row(
        modifier.padding(end = 12.dp).height(40.dp).border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)).padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            if (value.text.isEmpty()) Text("A folder, or an address such as sftp://server/folder", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            BasicTextField(
                value, { pane.address = it }, Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { model.inAddress = it.isFocused }.semantics { contentDescription = "Address" }, singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onGo = { pane.address?.let { model.goTo(it.text, pane) } }),
            )
        }
        IconButton({ pane.address = null }, Modifier.size(36.dp)) { Icon(Icons.Default.Close, "Cancel", Modifier.size(18.dp)) }
        IconButton({ pane.address?.let { model.goTo(it.text, pane) } }, Modifier.size(36.dp)) { Icon(Icons.AutoMirrored.Filled.ArrowForward, "Go", Modifier.size(18.dp)) }
    }
}

/** Pulling the list down refreshes it. Not with a mouse, whose wheel would pull at it by accident. */
@Composable
private fun Pullable(pane: PaneModel, byTouch: Boolean, modifier: Modifier, content: @Composable BoxScope.() -> Unit) =
    if (byTouch) PullToRefreshBox(pane.refreshing, { pane.pull() }, modifier, content = content) else Box(modifier, content = content)

@Composable
private fun FilterChips(model: BrowserModel, pane: PaneModel) {
    if (pane.place == Place.Bin) return
    val f = pane.filter
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(f.age != null || f.size != null, { model.dialog = Dialog.Filters }, { Icon(Icons.Default.Tune, "Date and size", Modifier.size(18.dp)) })
        listOf(f.age?.label, f.size?.label).filterNotNull().forEach { t -> Text(t, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
        // Android apps are nothing to look for on a PC.
        for (k in FileKind.filters) if (k != FileKind.APK || !LocalPlatform.current.hasMouse) FilterChip(f.kind == k, { pane.changeFilter(f.copy(kind = if (f.kind == k) null else k)) }, { Text(k.label) })
    }
}

@Composable
private fun ColumnTitles(model: BrowserModel, pane: PaneModel) {
    val sort = pane.view.sort
    @Composable
    fun title(by: SortBy, modifier: Modifier) = Row(
        modifier.clickable { pane.changeView(pane.view.copy(sort = Sort(by, if (sort.by == by) !sort.ascending else by == SortBy.NAME || by == SortBy.TYPE))) }.heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val on = sort.by == by
        Text(by.label, style = MaterialTheme.typography.labelLarge, color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        if (on) Icon(if (sort.ascending) Icons.Default.ArrowUpward else Icons.Default.ArrowDownward, if (sort.ascending) "ascending" else "descending", Modifier.padding(start = 4.dp).size(14.dp), tint = MaterialTheme.colorScheme.primary)
    }
    MenuArea(model, {
        for (by in SortBy.entries) entry("Sort by ${by.label.lowercase()}", sort.by != by) { pane.changeView(pane.view.copy(sort = Sort(by, by == SortBy.NAME || by == SortBy.TYPE))) }
        line()
        entry("Reverse the order") { pane.changeView(pane.view.copy(sort = sort.copy(ascending = !sort.ascending))) }
        entry("Sort and view…") { model.dialog = Dialog.ViewOptions }
    }) { Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        title(SortBy.NAME, Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        title(SortBy.SIZE, Modifier.width(SizeWidth))
        title(SortBy.TYPE, Modifier.width(TypeWidth))
        title(SortBy.MODIFIED, Modifier.width(DateWidth))
        Spacer(Modifier.width(22.dp))
    } }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

// Bottom bars: an icon over a word, so nothing has to be guessed.

@Composable
fun RowScope.BarButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .35f)
    Column(
        Modifier.weight(1f).height(56.dp).clickable(enabled, onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = color)
        Text(label, color = color, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Clip)
    }
}

@Composable
private fun RowScope.MoreMenu(model: BrowserModel, content: @Composable (close: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.weight(1f)) {
        Row { BarButton(Icons.Default.MoreVert, "More") { open = true } }
        DropdownMenu(open, { open = false }) { MenuIsOpen(model) { open = false }; content { open = false } }
    }
}

@Composable
private fun NormalBar(model: BrowserModel, prefs: Prefs) = Row(Modifier.fillMaxWidth()) {
    val pane = model.pane
    val folder = pane.folder
    val writable = folder != null && model.graph.vfs[folder].writable
    BarButton(Icons.Default.CreateNewFolder, "New", writable) { model.dialog = Dialog.NewItem(folder!!) }
    BarButton(Icons.Default.ContentPaste, "Paste", writable && model.clipboard != null) { model.paste() }
    BarButton(Icons.AutoMirrored.Filled.Sort, "Sort", folder != null) { model.dialog = Dialog.ViewOptions }
    val next = Layout.entries[(pane.view.layout.ordinal + 1) % Layout.entries.size]
    BarButton(Icons.Default.ViewModule, "View", folder != null) { pane.changeView(pane.view.copy(layout = next)) }
    MoreMenu(model) { close ->
        @Composable
        fun entry(text: String, enabled: Boolean = true, action: () -> Unit) = DropdownMenuItem({ Text(text) }, { close(); action() }, enabled = enabled)
        entry("Select all", pane.visible().isNotEmpty()) { pane.selectAll() }
        if (folder != null && folder.scheme == Location.ARCHIVE) entry("Extract everything") { model.extractHere(ArchiveFileSystem.container(folder)) }
        entry("Two folders side by side") { model.toggleTwoPanes() }
        entry("New tab") { model.addTab() }
        entry("Go to address…") { model.askAddress() }
        if (folder != null && model.hasTerminal(folder)) entry(terminalLabel(folder)) { model.openTerminal(folder) }
        if (folder != null) {
            entry(if (folder in prefs.favorites) "Remove from favorites" else "Add to favorites") { model.toggleFavorite(folder) }
            entry("Storage used here") { model.usageAt = folder }
            if (model.graph.platform.canPin) entry("Add to home screen") { model.pinShortcut(folder) }
            entry("Folder properties") { model.graph.vfs.let { v -> model.pane.properties(model, folder) } }
        }
        entry(if (prefs.showHidden) "Hide hidden files" else "Show hidden files") { model.graph.scope.launch { model.graph.settings.setShowHidden(!prefs.showHidden) } }
        entry("Refresh") { pane.pull() }
    }
}

fun PaneModel.properties(model: BrowserModel, l: Location) {
    model.graph.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { model.graph.vfs.stat(l) }.getOrNull()?.let { model.dialog = Dialog.Properties(listOf(it)) }
    }
}

@Composable
private fun SelectionBar(model: BrowserModel, shell: Shell, favorites: List<Location>) = Row(Modifier.fillMaxWidth()) {
    val pane = model.pane
    val s = pane.selected
    val files = s.isNotEmpty() && s.none { it.isDir }
    val writable = s.isNotEmpty() && s.all { model.graph.vfs[it.location].writable }
    if (model.graph.platform.canShare) BarButton(Icons.Default.Share, "Share", files) { model.unlocked(s.map { it.location }) { shell.share(s) } }
    else BarButton(Icons.AutoMirrored.Filled.OpenInNew, "Open with", s.size == 1 && files) { model.chooseApp(s[0]) }
    BarButton(Icons.Default.ContentCopy, "Copy") { model.clip(false) }
    BarButton(Icons.AutoMirrored.Filled.DriveFileMove, "Move", writable) { model.clip(true) }
    BarButton(Icons.Default.DriveFileRenameOutline, "Rename", writable) { model.askRename() }
    BarButton(Icons.Default.Delete, "Delete", writable) { model.askDelete(s) }
    MoreMenu(model) { close ->
        @Composable
        fun entry(text: String, enabled: Boolean = true, action: () -> Unit) = DropdownMenuItem({ Text(text) }, { close(); action() }, enabled = enabled)
        entry("Open with…", s.size == 1 && files) { model.chooseApp(s[0]) }
        if (s.size == 1 && !s[0].isDir && FileKind.isBrowsableArchive(s[0].location.name)) entry("Extract") { model.extractHere(s[0].location) }
        val dir = pane.folder ?: s.firstOrNull()?.location?.parent
        entry("Compress to ZIP…", s.isNotEmpty() && dir != null && model.graph.vfs[dir].writable) { model.dialog = Dialog.NewZip(s, dir!!) }
        entry("Show in folder", s.size == 1 && (pane.showsHits || pane.place == Place.Home)) { model.showInFolder(s[0]) }
        entry("Properties") { model.dialog = Dialog.Properties(s) }
        entry("Select all") { pane.selectAll() }
        entry("Select none") { pane.selection = emptySet() }
        if (s.size == 1) entry(if (s[0].location in favorites) "Remove from favorites" else "Add to favorites") { model.toggleFavorite(s[0].location); pane.selection = emptySet() }
        entry("Copy or move using two folders", pane.folder != null) { model.toggleTwoPanesKeeping() }
    }
}

fun BrowserModel.toggleTwoPanesKeeping() {
    val s = pane.selection
    toggleTwoPanes()
    pane.selection = s
}

@Composable
private fun TwoPaneBar(model: BrowserModel, shell: Shell) = Row(Modifier.fillMaxWidth()) {
    val pane = model.pane
    val target = model.otherPane?.folder
    val s = pane.selected
    val into = target != null && model.graph.vfs[target].writable && s.isNotEmpty()
    val writable = s.isNotEmpty() && s.all { model.graph.vfs[it.location].writable }
    BarButton(Icons.Default.ContentCopy, "Copy", into) { model.dialog = Dialog.ConfirmTransfer(s.map { it.location }, target!!, false) }
    BarButton(Icons.AutoMirrored.Filled.DriveFileMove, "Move", into && writable) { model.dialog = Dialog.ConfirmTransfer(s.map { it.location }, target!!, true) }
    BarButton(Icons.Default.CreateNewFolder, "New", pane.folder != null) { pane.folder?.let { model.dialog = Dialog.NewItem(it) } }
    BarButton(Icons.Default.Delete, "Delete", writable) { model.askDelete(s) }
    BarButton(Icons.Default.SwapHoriz, "Swap") { model.swapPanes() }
    MoreMenu(model) { close ->
        @Composable
        fun entry(text: String, enabled: Boolean = true, action: () -> Unit) = DropdownMenuItem({ Text(text) }, { close(); action() }, enabled = enabled)
        entry("Compare and sync…", pane.folder != null && target != null && pane.folder != target) { model.dialog = Dialog.CompareOptions }
        entry("Back to one folder") { model.toggleTwoPanes() }
        entry("Show this folder in the other pane", pane.folder != null) { pane.folder?.let { model.otherPane?.go(Place.Folder(it)) } }
        entry("Rename", writable) { model.askRename() }
        if (model.graph.platform.canShare) entry("Share", s.isNotEmpty() && s.none { it.isDir }) { shell.share(s) }
        entry("Open with…", s.size == 1 && !s[0].isDir) { model.chooseApp(s[0]) }
        entry("Properties", s.isNotEmpty()) { model.dialog = Dialog.Properties(s) }
        entry("Select all") { pane.selectAll() }
        entry("Sort and view", pane.folder != null) { model.dialog = Dialog.ViewOptions }
    }
}

@Composable
private fun BinBar(model: BrowserModel) = Row(Modifier.fillMaxWidth()) {
    val pane = model.pane
    val chosen = pane.trashed.filter { it.entry.location in pane.selection }
    BarButton(Icons.Default.Add, "Restore", chosen.isNotEmpty()) { model.graph.jobs.start(Work.Restore(chosen)); pane.selection = emptySet() }
    BarButton(Icons.Default.Delete, if (chosen.isEmpty()) "Empty trash" else "Delete for good", pane.trashed.isNotEmpty()) { model.dialog = Dialog.EmptyTrash }
}

@Composable
private fun PickBar(model: BrowserModel, shell: Shell, m: Mode.Pick) = Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    OutlinedButton({ shell.finish() }, Modifier.weight(1f)) { Text("Cancel") }
    val s = model.pane.selected.filter { !it.isDir }
    if (m.multiple) Button({ shell.deliver(s.map { it.location }) }, Modifier.weight(1f), enabled = s.isNotEmpty()) { Text(if (s.isEmpty()) "Choose" else "Choose ${s.size}") }
}

@Composable
private fun SaveBar(model: BrowserModel, shell: Shell) = Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    val folder = model.pane.folder
    OutlinedButton({ shell.finish() }, Modifier.weight(1f)) { Text("Cancel") }
    IconButton({ model.dialog = Dialog.NewItem(folder!!) }, enabled = folder != null) { Icon(Icons.Default.CreateNewFolder, "New folder") }
    Button({ shell.save(folder!!) }, Modifier.weight(1f), enabled = folder != null && model.graph.vfs[folder].writable) { Text("Save here") }
}

/** What is being copied or moved right now. Tap for details. */
@Composable
private fun OperationStrip(model: BrowserModel) {
    val jobs by model.graph.jobs.jobs.collectAsStateWithLifecycle()
    // Work that is over in a blink should not make the screen jump.
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(jobs.isEmpty()) { if (jobs.isEmpty()) show = false else { kotlinx.coroutines.delay(400); show = true } }
    AnimatedVisibility(show && jobs.isNotEmpty()) {
        val job = jobs.firstOrNull { it.active } ?: jobs.firstOrNull() ?: return@AnimatedVisibility
        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).clickable { model.dialog = Dialog.Operations }) {
            if (job.active) LinearProgressIndicator({ job.progress.fraction / 1000f }, Modifier.fillMaxWidth())
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (job.active) job.title else "${items(job.failures.size)} had problems. ${model.graph.platform.tap.replaceFirstChar { it.uppercase() }} to see.", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                if (jobs.size > 1) Text("+${jobs.size - 1}", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
