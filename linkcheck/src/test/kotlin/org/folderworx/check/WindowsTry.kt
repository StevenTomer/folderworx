package org.folderworx.check

/** Calls each Windows function once. Under Wine most of them fail, but none may crash. */
fun main() {
    fun t(name: String, what: () -> Any?) = println("$name: " + try { what() } catch (e: Throwable) { e })
    val r = WindowsRadio()
    t("connect") { r.routes.values.first()("00:11:22:33:44:55") }
    t("listen") { r.listen {}.close() }
    val w = WindowsWifi()
    t("wifi") { w.check() }
    val m = Class.forName("org.folderworx.check.WindowsWifi")
    fun field(n: String, v: Any) = m.getDeclaredField(n).apply { isAccessible = true }.set(w, v)
    field("id", com.sun.jna.Memory(16).apply { clear() })
    if (m.getDeclaredField("handle").apply { isAccessible = true }.get(w) == null) field("handle", com.sun.jna.Pointer.createConstant(1L))
    t("current") { m.getDeclaredMethod("current").apply { isAccessible = true }.invoke(w) }
    t("connect wifi") { m.getDeclaredMethod("connect", String::class.java).apply { isAccessible = true }.invoke(w, "x") }
    t("join") { w.join("n", "passwordpassword") }
    t("leave") { w.leave() }
}
