package org.folderworx.desktop

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.GDI32
import com.sun.jna.platform.win32.Guid.GUID
import com.sun.jna.platform.win32.WinDef.HBITMAP
import com.sun.jna.platform.win32.WinGDI
import com.sun.jna.platform.win32.WinGDI.BITMAP
import com.sun.jna.platform.win32.WinGDI.BITMAPINFO
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Suppress("FunctionName")
private interface Shell : Library {
    fun SHAssocEnumHandlers(extension: WString, filter: Int, handlers: PointerByReference): Int
    fun SHCreateItemFromParsingName(path: WString, context: Pointer?, kind: GUID.ByReference, item: PointerByReference): Int
    fun ShellExecuteW(window: Pointer?, verb: WString?, file: WString, parameters: WString?, folder: WString?, show: Int): Pointer?
}

@Suppress("FunctionName")
private interface Ole : Library {
    fun CoInitializeEx(reserved: Pointer?, kind: Int): Int
    fun CoTaskMemFree(p: Pointer?)
}

@Suppress("FunctionName")
private interface Light : Library {
    fun AssocQueryStringW(flags: Int, what: Int, about: WString, verb: WString?, out: CharArray, size: IntByReference): Int
    fun SHLoadIndirectString(source: WString, out: CharArray, size: Int, reserved: Pointer?): Int
}

/** What Windows' own Explorer uses to open files and to draw them. */
object WindowsShell {
    private val shell by lazy { Native.load("shell32", Shell::class.java) }
    private val ole by lazy { Native.load("ole32", Ole::class.java) }
    private val light by lazy { Native.load("shlwapi", Light::class.java) }

    /** Most of this only works on threads that were made ready for it, and that stay the same. */
    private fun worker(name: String, kind: Int, threads: Int) = Executors.newFixedThreadPool(threads) { r -> Thread({ ole.CoInitializeEx(null, kind); r.run() }, name).apply { isDaemon = true } }
    private val one by lazy { worker("windows shell", 2, 1) }
    private val painters by lazy { worker("windows pictures", 2, 2) }

    private fun <T> java.util.concurrent.ExecutorService.ask(seconds: Long, otherwise: T, what: () -> T): T {
        val f = submit(Callable(what))
        return try { f.get(seconds, TimeUnit.SECONDS) } catch (_: ExecutionException) { otherwise } catch (_: java.util.concurrent.TimeoutException) { otherwise }
    }

    /** An object of Windows, whose functions are only known by their number. */
    private class Com(val p: Pointer) : AutoCloseable {
        fun call(number: Int, vararg more: Any?): Int = Function.getFunction(p.getPointer(0).getPointer(number * 8L), Function.ALT_CONVENTION).invokeInt(arrayOf(p, *more))
        override fun close() { call(2) }
        fun text(number: Int, vararg more: Any?): String? {
            val r = PointerByReference()
            if (call(number, r, *more) < 0) return null
            val t = r.value ?: return null
            return t.getWideString(0).also { ole.CoTaskMemFree(t) }
        }
    }
    private fun id(s: String) = GUID.ByReference(GUID.fromString(s))
    private val ITEM = "{43826D1E-E718-42EE-BC55-A1E261C37BFE}"
    private val PICTURE = "{BCC18B79-BA16-442F-80C4-8A59C30C463B}"
    private val DATA = "{0000010E-0000-0000-C000-000000000046}"
    private val AS_DATA = "{B8C0BD9F-ED24-455C-83E6-D5390C4FE8C4}"

    private fun item(path: String, kind: String): Com? = PointerByReference().let { r -> if (shell.SHCreateItemFromParsingName(WString(path), null, id(kind), r) < 0) null else r.value?.let(::Com) }

    /** A program that can open files. [id] stays the same. */
    class Handler(val id: String, val name: String, val recommended: Boolean)

    private fun <T> handlers(extension: String, each: (Com) -> T?): List<T> {
        val r = PointerByReference()
        if (shell.SHAssocEnumHandlers(WString(extension), 0, r) < 0) return emptyList()
        val found = ArrayList<T>()
        Com(r.value ?: return emptyList()).use { all ->
            while (true) {
                val next = PointerByReference()
                if (all.call(3, 1, next, null) != 0) break
                Com(next.value ?: break).use { h -> each(h)?.let(found::add) }
            }
        }
        return found
    }

    /** [extension] with its dot. */
    fun handlers(extension: String): List<Handler> = one.ask(10, emptyList()) {
        handlers(extension) { h -> val id = h.text(3); val name = h.text(4); if (id.isNullOrEmpty() || name.isNullOrEmpty()) null else Handler(id, name, h.call(6) == 0) }
    }

    /** Opens a file with one of them. */
    fun open(path: String, extension: String, handler: String): Boolean = one.ask(20, false) {
        var done = false
        handlers(extension) { h ->
            if (!done && h.text(3) == handler) item(path, ITEM)?.use { i ->
                val d = PointerByReference()
                if (i.call(3, null, id(AS_DATA), id(DATA), d) >= 0) d.value?.let(::Com)?.use { data -> done = h.call(8, data.p) >= 0 }
            }
            null
        }
        done
    }

    /** Like a double-click in Explorer. */
    fun start(file: String, parameters: String? = null, folder: String? = null): Boolean = one.ask(30, true) {
        // 1223: the person was asked and said no, which is not a failure.
        val r = Pointer.nativeValue(shell.ShellExecuteW(null, null, WString(file), parameters?.let(::WString), folder?.let(::WString), 1))
        r > 32 || Native.getLastError() == 1223
    }

    /** Whether Windows knows what to do with such files without asking. */
    fun hasDefault(extension: String): Boolean {
        val b = CharArray(1024)
        // 0x400: not the program that only asks for a program.
        return light.AssocQueryStringW(0x400, 4, WString(extension), null, b, IntByReference(b.size)) == 0
    }

    /** Names in Windows can stand for texts in the person's language. */
    fun text(s: String): String { val b = CharArray(1024); return if (s.startsWith("@") && light.SHLoadIndirectString(WString(s), b, b.size, null) == 0) Native.toString(b) else s }

    /** What Explorer shows for a file. With [only], null unless it is made from what is in the file. */
    fun picture(path: String, px: Int, only: Boolean): Image? = painters.ask(15, null) {
        item(path, PICTURE)?.use { i ->
            val r = PointerByReference()
            val size = px.toLong() shl 32 or px.toLong()
            // 1: bigger is fine. 8: the thumbnail, not the icon. 4: the icon.
            if (i.call(3, size, 1 or if (only) 8 else 4, r) < 0) null else r.value?.let { h -> val b = HBITMAP(h); try { image(b) } finally { GDI32.INSTANCE.DeleteObject(b) } }
        }
    }

    private fun image(h: HBITMAP): Image? {
        val b = BITMAP()
        if (GDI32.INSTANCE.GetObject(h, b.size(), b.pointer) == 0) return null
        b.read()
        val w = b.bmWidth.toInt(); val height = b.bmHeight.toInt()
        if (w <= 0 || height <= 0 || w > 4096 || height > 4096) return null
        val info = BITMAPINFO()
        info.bmiHeader.biWidth = w; info.bmiHeader.biHeight = -height
        info.bmiHeader.biPlanes = 1; info.bmiHeader.biBitCount = 32; info.bmiHeader.biCompression = WinGDI.BI_RGB
        val m = Memory(w * 4L * height)
        val dc = GDI32.INSTANCE.CreateCompatibleDC(null)
        try { if (GDI32.INSTANCE.GetDIBits(dc, h, 0, height, m, info, WinGDI.DIB_RGB_COLORS) == 0) return null } finally { GDI32.INSTANCE.DeleteDC(dc) }
        val bytes = m.getByteArray(0, m.size().toInt())
        // Photos and the like come without saying how solid they are.
        val solid = (3 until bytes.size step 4).all { bytes[it].toInt() == 0 }
        return Image.makeRaster(ImageInfo(w, height, ColorType.BGRA_8888, if (solid) ColorAlphaType.OPAQUE else ColorAlphaType.PREMUL), bytes, w * 4)
    }
}
