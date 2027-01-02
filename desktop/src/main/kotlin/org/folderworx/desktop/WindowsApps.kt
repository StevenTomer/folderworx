package org.folderworx.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.folderworx.net.Server
import org.folderworx.ui.AppChoice
import org.folderworx.vfs.Entry
import org.folderworx.vfs.localFile
import org.folderworx.vfs.shownPath
import org.jetbrains.skia.Image
import java.io.File
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** The programs on this computer, as Explorer offers them. */
class WindowsApps : PcOpener {
    private val icons = ConcurrentHashMap<String, Optional<ImageBitmap>>()
    private fun icon(path: String) = icons.getOrPut(path) { Optional.ofNullable(runCatching { if (File(path).exists()) WindowsShell.picture(path, 96, false)?.toComposeImageBitmap() else null }.getOrNull()) }.orElse(null)
    private fun ending(name: String) = name.substringAfterLast('.', "").let { if (it.isEmpty()) "." else ".$it" }

    override fun choices(e: Entry, anyType: Boolean): List<AppChoice> {
        val all = WindowsShell.handlers(ending(e.location.name))
        // Windows lists every program that ever opened anything. Those made for this kind are the ones it recommends.
        val l = all.filter { it.recommended }.ifEmpty { if (anyType) all else emptyList() }.let { good -> if (anyType) good + all.filter { !it.recommended } else good }
        return l.distinctBy { it.id }.map { AppChoice(it.id, it.name, icon(it.id)) } + if (anyType) listOf(AppChoice(ASK, "Another program…", null)) else emptyList()
    }

    override fun systemDefault(e: Entry): String? = DEFAULT.takeIf { e.extension in PROGRAMS || e.location.name.contains('.') && WindowsShell.hasDefault(ending(e.location.name)) }
    override fun has(id: String) = true

    override fun start(id: String, path: String): Boolean {
        val f = localFile(path)
        return when (id) {
            DEFAULT -> WindowsShell.start(f.path, folder = f.parent)
            ASK -> WindowsShell.start(system("rundll32.exe"), "shell32.dll,OpenAs_RunDLL ${f.path}")
            else -> WindowsShell.open(f.path, ending(f.name), id)
        }
    }

    private class Terminal(val id: String, val name: String, val program: File)
    private fun terminalPrograms(): List<Terminal> = listOfNotNull(
        find("wt.exe", "${System.getenv("LOCALAPPDATA")}\\Microsoft\\WindowsApps")?.let { Terminal("wt", "Windows Terminal", it) },
        find("pwsh.exe", "${System.getenv("ProgramFiles")}\\PowerShell\\7")?.let { Terminal("pwsh", "PowerShell 7", it) },
        File(system("WindowsPowerShell\\v1.0\\powershell.exe")).takeIf { it.exists() }?.let { Terminal("powershell", "Windows PowerShell", it) },
        Terminal("cmd", "Command Prompt", File(system("cmd.exe"))),
        File("${System.getenv("ProgramFiles")}\\Git\\git-bash.exe").takeIf { it.exists() }?.let { Terminal("git-bash", "Git Bash", it) },
    )
    private fun terminal(id: String) = terminalPrograms().find { it.id == id }
    override fun terminals() = terminalPrograms().map { AppChoice(it.id, it.name, icon(it.program.path)) }

    override fun openTerminal(app: String, path: String): Boolean {
        val t = terminal(app) ?: return false
        val folder = localFile(path).path
        return WindowsShell.start(t.program.path, if (app == "wt") "-d " + forTerminal(quote(folder)) else null, folder)
    }

    private val ssh get() = find("ssh.exe", system("OpenSSH"))
    override val hasSsh get() = ssh != null
    override fun openSsh(app: String, server: Server, path: String?): Boolean {
        val t = terminal(app) ?: return false
        val c = command(ssh?.path ?: return false, server, path) ?: return false
        return if (app == "wt") WindowsShell.start(t.program.path, forTerminal(c), Folders.home)
        // 255 is ssh's own way to say that it did not work. The window would close before anybody could read why.
        else WindowsShell.start(system("cmd.exe"), "/d /s /c \"$c & if errorlevel 255 pause\"", Folders.home)
    }

    companion object {
        const val DEFAULT = "windows:default"
        const val ASK = "windows:ask"
        val PROGRAMS = setOf("exe", "com", "bat", "cmd", "msi", "lnk", "url")
        fun system(name: String) = "${System.getenv("SystemRoot") ?: "C:\\Windows"}\\System32\\$name"
        private fun find(program: String, first: String): File? = (listOf(first) + System.getenv("PATH").orEmpty().split(';')).filter { it.isNotBlank() }.map { File(it.trim('"'), program) }
            .find { java.nio.file.Files.exists(it.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) }

        /** One argument, so that programs read it as it was. */
        fun quote(s: String): String {
            val b = StringBuilder("\"")
            var slashes = 0
            for (c in s) when (c) {
                '\\' -> slashes++
                '"' -> { repeat(slashes * 2 + 1) { b.append('\\') }; slashes = 0; b.append('"') }
                else -> { repeat(slashes) { b.append('\\') }; slashes = 0; b.append(c) }
            }
            repeat(slashes * 2) { b.append('\\') }
            return b.append('"').toString()
        }

        /** To Windows Terminal, a semicolon starts another tab. */
        fun forTerminal(s: String) = s.replace(";", "\\;")

        /** Signs in and goes to the folder. Null for what the command line could take for something else. */
        fun command(ssh: String, s: Server, path: String?): String? {
            fun isPlain(t: String) = t.none { it < ' ' || it in "\"%" }
            if (!isPlain(s.host) || !isPlain(s.user)) return null
            val there = path?.takeIf(::isPlain)
            val c = listOf(ssh, "-t", "-p", "${s.port}") + (if (s.user.isEmpty()) emptyList() else listOf("-l", s.user)) + listOf("--", s.host) +
                if (there == null) emptyList() else listOf("cd '${there.replace("'", "'\\''")}'; exec \$SHELL -l")
            return c.joinToString(" ", transform = ::quote)
        }
    }
}

object WindowsPainter : Painter {
    override val documents = setOf("pdf", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "djvu", "ps")
    override fun draw(path: String, modified: Long, px: Int, folder: File): Image? = WindowsShell.picture(shownPath(path), px.coerceAtLeast(96), true)
}
