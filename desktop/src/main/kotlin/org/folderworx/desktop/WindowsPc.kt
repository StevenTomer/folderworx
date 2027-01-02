package org.folderworx.desktop

import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.Guid.GUID
import com.sun.jna.platform.win32.KnownFolders
import com.sun.jna.platform.win32.Shell32Util
import com.sun.jna.platform.win32.Win32Exception
import com.sun.jna.platform.win32.WinReg
import org.folderworx.net.Vault
import org.folderworx.ui.Library
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.file
import java.awt.SystemTray
import java.awt.TrayIcon
import java.io.File

class WindowsPc : Pc {
    override val name get() = "Windows"
    override val computer: String get() = System.getenv("COMPUTERNAME")?.ifBlank { null } ?: "PC"
    override val libraries = emptyList<Library>()
    override val archives get() = NativeArchives
    override val painter get() = WindowsPainter
    override val own: List<Location> by lazy {
        listOf(KnownFolders.FOLDERID_Downloads, KnownFolders.FOLDERID_Documents, KnownFolders.FOLDERID_Pictures, KnownFolders.FOLDERID_Music, KnownFolders.FOLDERID_Videos, KnownFolders.FOLDERID_Desktop)
            .mapNotNull { id: GUID -> runCatching { Location.local(Shell32Util.getKnownFolderPath(id)) }.getOrNull() }.filter { it.file.isDirectory }.distinct()
    }

    override fun files() = WindowsFileSystem()
    override fun volumes(home: String) = WindowsVolumes(home)
    override fun trash(files: LocalFileSystem) = WindowsTrash(files)
    override fun vault(data: File, asks: Boolean): Vault = WindowsVault
    override fun radio(data: File, welcome: (address: String) -> Boolean) = WindowsRadio()
    override fun wifi(ask: (network: String, device: String) -> Boolean) = WindowsWifi(ask)
    override fun opener() = WindowsApps()
    override fun isShared(path: String) = true
    override fun typeOf(extension: String) = runCatching { Advapi32Util.registryGetStringValue(WinReg.HKEY_CLASSES_ROOT, ".$extension", "Content Type") }.getOrNull()
    override fun isDark() = runCatching { Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "AppsUseLightTheme") == 0 }.getOrDefault(false)
    override fun browse(address: String) = (address.startsWith("https://") || address.startsWith("http://")) && WindowsShell.start(address)

    override fun tell(title: String, text: String) {
        runCatching {
            val tray = SystemTray.getSystemTray()
            val there = tray.trayIcons.firstOrNull()
            val icon = there ?: TrayIcon(javax.imageio.ImageIO.read(javaClass.getResource("/folderworx.png")), "FolderWorX").apply { isImageAutoSize = true }.also(tray::add)
            icon.displayMessage(title, text, TrayIcon.MessageType.WARNING)
            if (there == null) Thread { Thread.sleep(20_000); tray.remove(icon) }.apply { isDaemon = true }.start()
        }
    }
}

/** Windows seals secrets itself, with a key that belongs to the person's password. */
object WindowsVault : Vault {
    override fun seal(secret: ByteArray, tie: ByteArray): ByteArray = try { Crypt32Util.cryptProtectData(secret, tie, 1, "FolderWorX", null) } catch (e: Win32Exception) { throw java.security.GeneralSecurityException(e.message, e) }
    override fun open(sealed: ByteArray, tie: ByteArray): ByteArray = try { Crypt32Util.cryptUnprotectData(sealed, tie, 1, null) } catch (e: Win32Exception) { throw java.security.GeneralSecurityException(e.message, e) }
}
