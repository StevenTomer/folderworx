package org.folderworx.desktop

import androidx.compose.ui.graphics.ImageBitmap
import org.folderworx.integration.Mime
import org.folderworx.net.Server
import org.folderworx.ui.AppChoice
import org.folderworx.ui.Opener
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileKind
import java.io.File
import java.io.IOException
import java.util.Locale

/** File types as the desktop knows them, from the shared MIME database. */
object XdgTypes {
    private class Glob(val weight: Int, val type: String)
    private val byExtension by lazy {
        val m = HashMap<String, Glob>()
        for (d in Folders.shared.asReversed()) runCatching {
            File(d, "mime/globs2").forEachLine { l ->
                val p = l.split(':')
                if (p.size < 3 || !p[2].startsWith("*.") || p[2].drop(2).any { it in "*?[" }) return@forEachLine
                val g = Glob(p[0].toIntOrNull() ?: return@forEachLine, p[1])
                val ext = p[2].drop(2).lowercase()
                if (m[ext].let { it == null || g.weight > it.weight }) m[ext] = g
            }
        }
        m.mapValues { it.value.type }
    }
    fun of(extension: String): String? = byExtension[extension]

    private val parents by lazy {
        val m = HashMap<String, MutableList<String>>()
        for (d in Folders.shared) runCatching { File(d, "mime/subclasses").forEachLine { l -> l.split(' ').let { if (it.size == 2) m.getOrPut(it[0]) { ArrayList() } += it[1] } } }
        m
    }
    /** The type itself, then the more general ones it belongs to. */
    fun family(type: String): List<String> {
        val out = LinkedHashSet(listOf(type))
        val next = ArrayDeque(listOf(type))
        while (next.isNotEmpty()) next.removeFirst().let { t -> (parents[t].orEmpty() + if (t.startsWith("text/") && t != "text/plain") listOf("text/plain") else emptyList()).forEach { if (out.add(it)) next += it } }
        return out.toList()
    }
}

class DesktopApp(val id: String, val name: String, val exec: List<String>, val icon: String?, val types: Set<String>, val shown: Boolean, val terminal: Boolean, val file: File, val isTerminal: Boolean = false) {
    /** The command line for one file. Null if this program does not take files. */
    fun command(path: String): List<String>? {
        var used = false
        val out = ArrayList<String>()
        for (w in exec) when (w) {
            "%f", "%F" -> { out += path; used = true }
            "%u", "%U" -> { out += File(path).toPath().toUri().toString(); used = true }
            "%i" -> icon?.let { out += listOf("--icon", it) }
            "%c" -> out += name
            "%k" -> out += file.path
            else -> if (!Regex("%[dDnNvm]").matches(w)) out += Regex("%([fFuUck%])").replace(w) { m ->
                when (m.groupValues[1]) { "%" -> "%"; "c" -> name; "k" -> file.path; "f", "F" -> { used = true; path } else -> { used = true; File(path).toPath().toUri().toString() } }
            }
        }
        // Programs that forget to say where the file goes get it at the end, as other desktops do.
        if (!used) out += path
        return out.ifEmpty { null }
    }

    companion object {
        fun read(id: String, f: File): DesktopApp? = runCatching {
            val m = HashMap<String, String>()
            var inside = false
            f.forEachLine { l -> if (l.startsWith("[")) inside = l.trim() == "[Desktop Entry]" else if (inside && '=' in l && !l.startsWith("#")) m.putIfAbsent(l.substringBefore('=').trim(), l.substringAfter('=').trim()) }
            if (m["Type"] != "Application" || m["Hidden"] == "true") return null
            m["TryExec"]?.let { t -> if (find(t) == null) return null }
            val lang = Locale.getDefault()
            val name = m["Name[${lang.language}_${lang.country}]"] ?: m["Name[${lang.language}]"] ?: m["Name"] ?: return null
            DesktopApp(id, unescape(name), words(unescape(m["Exec"] ?: return null)), m["Icon"], m["MimeType"].orEmpty().split(';').filter { it.isNotBlank() }.toSet(), m["NoDisplay"] != "true", m["Terminal"] == "true", f, "TerminalEmulator" in m["Categories"].orEmpty().split(';'))
        }.getOrNull()

        fun find(program: String): File? = if (program.startsWith("/")) File(program).takeIf { it.canExecute() } else System.getenv("PATH").orEmpty().split(':').map { File(it, program) }.find { it.isFile && it.canExecute() }

        private fun unescape(s: String) = Regex("""\\(.)""").replace(s) { when (it.groupValues[1]) { "s" -> " "; "n" -> "\n"; "t" -> "\t"; "r" -> "\r"; "\\" -> "\\"; else -> it.value } }

        /** Splits a command line with its quotes. */
        fun words(s: String): List<String> {
            val out = ArrayList<String>()
            val w = StringBuilder()
            var any = false
            var quoted = false
            var i = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' -> { quoted = !quoted; any = true }
                    c == '\\' && i + 1 < s.length && (quoted && s[i + 1] in "\"`$\\" || !quoted) -> { w.append(s[++i]); any = true }
                    c.isWhitespace() && !quoted -> { if (any) out += w.toString(); w.clear(); any = false }
                    else -> { w.append(c); any = true }
                }
                i++
            }
            if (any) out += w.toString()
            return out
        }
    }
}

/** The programs on this computer, and which of them opens what. */
class XdgApps : Opener {
    private class Known(val at: Long, val apps: Map<String, DesktopApp>, val defaults: Map<String, List<String>>, val added: Map<String, List<String>>, val removed: Map<String, List<String>>)
    @Volatile private var known: Known? = null

    /** Read again after a while, as programs come and go. */
    private fun known(): Known = known?.takeIf { System.nanoTime() - it.at < 60_000_000_000 } ?: read().also { known = it }

    private fun read(): Known {
        val apps = LinkedHashMap<String, DesktopApp>()
        val seen = HashSet<String>()
        for (d in Folders.shared) {
            val root = File(d, "applications")
            root.walkTopDown().maxDepth(3).filter { it.name.endsWith(".desktop") }.forEach { f ->
                val id = f.relativeTo(root).path.replace('/', '-')
                if (seen.add(id) && id != OWN) DesktopApp.read(id, f)?.let { apps[id] = it }
            }
        }
        val desktops = System.getenv("XDG_CURRENT_DESKTOP").orEmpty().lowercase().split(':').filter { it.isNotEmpty() }
        val places = listOf(Folders.configHome) + (System.getenv("XDG_CONFIG_DIRS")?.ifBlank { null } ?: "/etc/xdg").split(':').map(::File) + Folders.shared.map { File(it, "applications") }
        val lists = HashMap<String, HashMap<String, MutableList<String>>>()
        for (p in places) for (name in desktops.map { "$it-mimeapps.list" } + "mimeapps.list") runCatching {
            var part = ""
            File(p, name).forEachLine { l ->
                if (l.startsWith("[")) part = l.trim('[', ']', ' ')
                else if ('=' in l) lists.getOrPut(part) { HashMap() }.getOrPut(l.substringBefore('=').trim()) { ArrayList() } += l.substringAfter('=').split(';').map { it.trim() }.filter { it.isNotEmpty() }
            }
        }
        return Known(System.nanoTime(), apps, lists["Default Applications"].orEmpty(), lists["Added Associations"].orEmpty(), lists["Removed Associations"].orEmpty())
    }

    fun app(id: String) = known().apps[id]

    private fun fitting(type: String): List<DesktopApp> {
        val k = known()
        val out = LinkedHashSet<DesktopApp>()
        for (t in XdgTypes.family(type)) {
            val not = k.removed[t].orEmpty().toSet()
            (k.defaults[t].orEmpty() + k.added[t].orEmpty()).mapNotNull { k.apps[it] }.filter { it.id !in not }.forEach(out::add)
            k.apps.values.filter { a -> (t in a.types || t.substringBefore('/') + "/*" in a.types) && a.id !in not }.sortedBy { it.terminal }.forEach(out::add)
        }
        return out.toList()
    }

    /** Texts that the system has no name for, such as "README", are still texts. */
    fun typeOf(e: Entry) = if (e.isDir) "inode/directory" else Mime.of(e.location.name).let { if (it == "application/octet-stream" && FileKind.of(e) == FileKind.TEXT) "text/plain" else it }

    override fun choices(e: Entry, anyType: Boolean): List<AppChoice> {
        val l = if (anyType) known().apps.values.filter { it.shown && it.types.isNotEmpty() }.sortedBy { it.name.lowercase() } else fitting(typeOf(e))
        return l.distinctBy { it.name to it.exec }.map { AppChoice(it.id, it.name, it.icon?.let(AppIcons::find)) }
    }

    override fun systemDefault(e: Entry): String? {
        val k = known()
        val type = typeOf(e)
        if (type == "application/octet-stream") return null
        return XdgTypes.family(type).firstNotNullOfOrNull { t -> k.defaults[t]?.firstOrNull { it in k.apps } } ?: fitting(type).firstOrNull()?.id
    }

    /** False if the program is gone or does not start. */
    fun start(id: String, path: String): Boolean {
        val a = app(id) ?: return false
        var c = a.command(path) ?: return false
        if (a.terminal) c = (terminal() ?: return false) + c
        return run(c, File(path).parentFile)
    }

    override fun terminals(): List<AppChoice> {
        val l = known().apps.values.filter { it.isTerminal && it.shown && it.exec.isNotEmpty() && program(it) !in ELSEWHERE }.sortedBy { it.name.lowercase() }
        // Several are just called "Terminal".
        return l.map { a -> AppChoice(a.id, if (l.count { it.name == a.name } > 1) "${a.name} (${program(a)})" else a.name, a.icon?.let(AppIcons::find)) }
    }

    override fun openTerminal(app: String, path: String): Boolean = run(inFolder((app(app) ?: return false).exec, path), File(path))

    override val hasSsh get() = DesktopApp.find("ssh") != null
    override fun openSsh(app: String, server: Server, path: String?): Boolean {
        val exec = (app(app) ?: return false).exec
        val f = try { scriptFile(ssh(server, path)) } catch (_: IOException) { return false }
        return run(running(exec, listOf("sh", f.path))).also { if (!it) f.delete() }
    }

    private fun terminal(): List<String>? = listOf(listOf("xdg-terminal-exec"), listOf("gnome-terminal", "--"), listOf("ptyxis", "--"), listOf("konsole", "-e"), listOf("xfce4-terminal", "-x"), listOf("x-terminal-emulator", "-e"), listOf("xterm", "-e"))
        .find { DesktopApp.find(it[0]) != null }

    companion object {
        const val OWN = "folderworx.desktop"

        private fun program(a: DesktopApp) = a.exec[0].substringAfterLast('/')
        /** They only show a window that is already there, or start another one of these. */
        private val ELSEWHERE = setOf("yakuake", "guake", "tilda", "exo-open")

        /** Most start where they are told to by their own option. Without it, one that is already running would use its own folder. */
        fun inFolder(exec: List<String>, path: String): List<String> {
            val c = exec.filter { !Regex("%[a-zA-Z]").matches(it) }
            return when (c[0].substringAfterLast('/')) {
                "terminator", "gnome-terminal", "xfce4-terminal", "mate-terminal", "tilix", "lxterminal", "foot", "ghostty", "kgx" -> c + "--working-directory=$path"
                "ptyxis" -> c.filter { it != "--new-window" } + listOf("--new-window", "--working-directory=$path")
                "konsole", "qterminal" -> c + listOf("--workdir", path)
                "alacritty" -> c + listOf("--working-directory", path)
                "kitty" -> c + "--directory=$path"
                "wezterm" -> listOf(c[0], "start", "--cwd", path)
                else -> c
            }
        }

        /** The command that starts another one in a new window. */
        fun running(exec: List<String>, command: List<String>): List<String> {
            val c = exec.filter { !Regex("%[a-zA-Z]").matches(it) }
            return when (c[0].substringAfterLast('/')) {
                "gnome-terminal", "kgx" -> c + "--" + command
                "ptyxis" -> c.filter { it != "--new-window" } + listOf("--new-window", "--") + command
                "terminator", "xfce4-terminal", "mate-terminal" -> c + "-x" + command
                "foot", "kitty" -> c + command
                "wezterm" -> listOf(c[0], "start", "--") + command
                // These want it in one piece.
                "tilix", "lxterminal", "qterminal" -> c + listOf("-e", command.joinToString(" ", transform = ::quote))
                else -> c + "-e" + command
            }
        }

        private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

        /** Signs in and goes to the folder. Where that can't be entered, there is still a shell, in the person's own folder. */
        fun ssh(s: Server, path: String?): String {
            val c = listOf("ssh", "-t", "-p", "${s.port}") + (if (s.user.isEmpty()) emptyList() else listOf("-l", s.user)) + listOf("--", s.host) +
                if (path == null) emptyList() else listOf("cd ${quote(path)}; exec \"\$SHELL\" -l")
            // 255 is ssh's own way to say that it did not work. The window would close before anybody could read why.
            return "rm -f -- \"$0\"\n${c.joinToString(" ", transform = ::quote)}\n[ $? -ne 255 ] || { printf '\\nPress Enter to close this window. '; read -r x; }\n"
        }

        /** Terminals change what is special on a command line, such as "$", each in its own way. In a file, nothing happens to it. The script removes it. */
        private fun scriptFile(text: String): File {
            val dir = System.getenv("XDG_RUNTIME_DIR")?.let(::File)?.takeIf { it.isDirectory && it.canWrite() } ?: Folders.cache.also { it.makePrivateFolder() }
            return java.nio.file.Files.createTempFile(dir.toPath(), "folderworx-", ".sh").toFile().apply { writeText(text) }
        }

        /** What only this app needs to find its own parts must not reach other programs. */
        fun clean(env: MutableMap<String, String>, own: String = System.getProperty("java.home")) {
            env.keys.removeAll { it.startsWith("_JPACKAGE") }
            val root = File(own).parentFile?.parent ?: return
            val rest = env["LD_LIBRARY_PATH"]?.split(':')?.filter { it.isNotEmpty() && !it.startsWith("$root/") } ?: return
            if (rest.isEmpty()) env.remove("LD_LIBRARY_PATH") else env["LD_LIBRARY_PATH"] = rest.joinToString(":")
        }

        fun run(command: List<String>, at: File? = null): Boolean = try {
            ProcessBuilder(command).apply { clean(environment()) }.directory(at?.takeIf { it.isDirectory } ?: File(Folders.home)).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null"))).start()
            true
        } catch (_: IOException) {
            false
        }
    }
}

/** The pictures of programs, from the icon themes. */
object AppIcons {
    private val found = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<ImageBitmap>>()
    fun find(name: String): ImageBitmap? = found.getOrPut(name) { java.util.Optional.ofNullable(file(name)?.let { runCatching { Pictures.icon(it, 96) }.getOrNull() }) }.orElse(null)

    private fun file(name: String): File? {
        if (name.startsWith("/")) return File(name).takeIf { it.isFile }
        val sizes = listOf("128x128", "96x96", "256x256", "scalable", "64x64", "48x48", "512x512", "32x32")
        for (d in Folders.shared) for (s in sizes) for (x in listOf("png", "svg")) File(d, "icons/hicolor/$s/apps/$name.$x").let { if (it.isFile) return it }
        for (d in Folders.shared) for (x in listOf("png", "svg")) File(d, "pixmaps/$name.$x").let { if (it.isFile) return it }
        for (t in listOf("Adwaita", "breeze", "Papirus")) for (x in listOf("48x48/apps", "apps/48", "scalable/apps", "symbolic/apps")) for (e in listOf("png", "svg")) File("/usr/share/icons/$t/$x/$name.$e").let { if (it.isFile) return it }
        return null
    }
}
