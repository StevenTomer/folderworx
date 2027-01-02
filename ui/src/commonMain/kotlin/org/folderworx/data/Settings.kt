package org.folderworx.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.folderworx.vfs.Location
import org.folderworx.vfs.Sort
import org.folderworx.vfs.SortBy
import org.json.JSONArray
import org.json.JSONObject

enum class Layout(val label: String) { DETAILS("Details"), COMPACT("Compact list"), GRID("Thumbnails") }
enum class ThemeChoice(val label: String) { SYSTEM("Same as the system"), LIGHT("Light"), DARK("Dark") }

data class FolderView(val layout: Layout = Layout.DETAILS, val sort: Sort = Sort()) {
    fun encode() = "${layout.name},${sort.by.name},${sort.ascending}"

    companion object {
        fun decode(s: String): FolderView? = runCatching {
            val (l, b, a) = s.split(',')
            FolderView(Layout.valueOf(l), Sort(SortBy.valueOf(b), a.toBoolean()))
        }.getOrNull()
    }
}

data class Opened(val location: Location, val at: Long)

data class Prefs(
    val welcomeDone: Boolean = false,
    val showHidden: Boolean = false,
    val theme: ThemeChoice = ThemeChoice.SYSTEM,
    val dynamicColor: Boolean = true,
    /** With a mouse: one click opens instead of two. */
    val singleClick: Boolean = false,
    /** On a PC: whether to leave the Wi-Fi network for a private one with a phone. Asked when unset. */
    val leavesWifi: Boolean? = null,
    /** On a PC: the program that folders open in for typing commands. Asked when unset. */
    val terminal: String? = null,
    /** Opens here instead of the start screen. */
    val startFolder: Location? = null,
    val favorites: List<Location> = emptyList(),
    val opened: List<Opened> = emptyList(),
    /** File extension to "package/activity", or [BUILT_IN]. */
    val openWith: Map<String, String> = emptyMap(),
    val views: Map<String, FolderView> = emptyMap(),
    val defaultView: FolderView = FolderView(),
) {
    fun viewFor(l: Location?) = l?.let { views[it.toString()] } ?: defaultView
}

const val BUILT_IN = "built-in"

class Settings(private val store: DataStore<Preferences>, private val defaultFavorites: () -> List<Location>) {
    private object K {
        val welcome = booleanPreferencesKey("welcome_done")
        val hidden = booleanPreferencesKey("show_hidden")
        val theme = stringPreferencesKey("theme")
        val dynamic = booleanPreferencesKey("dynamic_color")
        val single = booleanPreferencesKey("single_click")
        val leaves = booleanPreferencesKey("leaves_wifi")
        val terminal = stringPreferencesKey("terminal")
        val start = stringPreferencesKey("start_folder")
        val favorites = stringPreferencesKey("favorites")
        val opened = stringPreferencesKey("opened")
        val openWith = stringPreferencesKey("open_with")
        val views = stringPreferencesKey("views")
        val defaultView = stringPreferencesKey("default_view")
    }

    val prefs: Flow<Prefs> = store.data.map { p ->
        Prefs(
            welcomeDone = p[K.welcome] ?: false,
            showHidden = p[K.hidden] ?: false,
            theme = p[K.theme]?.let { t -> ThemeChoice.entries.find { it.name == t } } ?: ThemeChoice.SYSTEM,
            dynamicColor = p[K.dynamic] ?: true,
            singleClick = p[K.single] ?: false,
            leavesWifi = p[K.leaves],
            terminal = p[K.terminal],
            startFolder = p[K.start]?.let(Location::parse),
            favorites = p[K.favorites]?.let(::strings)?.mapNotNull(Location::parse) ?: defaultFavorites(),
            opened = p[K.opened]?.let(::decodeOpened).orEmpty(),
            openWith = p[K.openWith]?.let(::pairs).orEmpty(),
            views = p[K.views]?.let(::pairs).orEmpty().mapNotNull { (k, v) -> FolderView.decode(v)?.let { k to it } }.toMap(),
            defaultView = p[K.defaultView]?.let(FolderView::decode) ?: FolderView(),
        )
    }

    suspend fun setWelcomeDone() = store.edit { it[K.welcome] = true }
    suspend fun setShowHidden(on: Boolean) = store.edit { it[K.hidden] = on }
    suspend fun setTheme(t: ThemeChoice) = store.edit { it[K.theme] = t.name }
    suspend fun setDynamicColor(on: Boolean) = store.edit { it[K.dynamic] = on }
    suspend fun setSingleClick(on: Boolean) = store.edit { it[K.single] = on }
    suspend fun setLeavesWifi(on: Boolean?) = store.edit { if (on == null) it.remove(K.leaves) else it[K.leaves] = on }
    suspend fun setTerminal(app: String) = store.edit { it[K.terminal] = app }
    suspend fun setStartFolder(l: Location?) = store.edit { if (l == null) it.remove(K.start) else it[K.start] = l.toString() }
    suspend fun setFavorites(list: List<Location>) = store.edit { p ->
        p[K.favorites] = JSONArray(list.map { it.toString() }).toString()
    }

    suspend fun addOpened(l: Location) = store.edit { p ->
        val rest = p[K.opened]?.let(::decodeOpened).orEmpty().filter { it.location != l }
        val all = (listOf(Opened(l, System.currentTimeMillis())) + rest).take(60)
        p[K.opened] = JSONArray(all.map { "${it.at} ${it.location}" }).toString()
    }

    suspend fun clearOpened() = store.edit { it.remove(K.opened) }

    suspend fun setOpenWith(extension: String, app: String?) = store.edit { p ->
        val m = p[K.openWith]?.let(::pairs).orEmpty().toMutableMap()
        if (app == null) m.remove(extension) else m[extension] = app
        p[K.openWith] = JSONObject(m as Map<*, *>).toString()
    }

    suspend fun clearOpenWith() = store.edit { it.remove(K.openWith) }

    /** Remembers the view of one folder. The oldest are forgotten after 500. */
    suspend fun setView(l: Location, view: FolderView) = store.edit { p ->
        val m = LinkedHashMap(p[K.views]?.let(::pairs).orEmpty())
        m.remove(l.toString())
        m[l.toString()] = view.encode()
        while (m.size > 500) m.remove(m.keys.first())
        p[K.views] = JSONObject(m as Map<*, *>).toString()
    }

    /** One view for every folder. */
    suspend fun setViewEverywhere(view: FolderView) = store.edit {
        it.remove(K.views)
        it[K.defaultView] = view.encode()
    }

    private fun strings(json: String) = JSONArray(json).let { a -> List(a.length()) { a.getString(it) } }
    private fun pairs(json: String) = JSONObject(json).let { o -> o.keys().asSequence().associateWith { o.getString(it) } }
    private fun decodeOpened(json: String) = strings(json).mapNotNull { s ->
        Location.parse(s.substringAfter(' '))?.let { Opened(it, s.substringBefore(' ').toLongOrNull() ?: 0) }
    }
}
