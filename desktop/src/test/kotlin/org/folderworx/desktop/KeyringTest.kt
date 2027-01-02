package org.folderworx.desktop

import org.folderworx.net.Secrets
import org.folderworx.net.Server
import org.folderworx.net.ServerStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class KeyringTest {
    @org.junit.Before fun onlyOnLinux() = org.junit.Assume.assumeFalse(org.folderworx.vfs.Location.isWindows)
    @get:Rule val tmp = TemporaryFolder()
    private val server = Server("1", "sftp", "nas", "10.0.0.1", user = "me")

    @Test fun withoutAPasswordStoreAPrivateFileHasToDo() {
        val v = DesktopVault(Keyring { throw IOException("no bus") }, File(tmp.root, "d/key"))
        assertTrue(v.isPlain)
        ServerStore(tmp.root, v).save(server, Secrets("hush", "a key"))
        assertEquals(Secrets("hush", "a key"), ServerStore(tmp.root, DesktopVault(Keyring { throw IOException("no bus") }, File(tmp.root, "d/key"))).secrets(server))
        assertFalse(tmp.root.walk().filter { it.isFile }.any { "hush" in it.readText(Charsets.ISO_8859_1) })
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(File(tmp.root, "d/key").toPath())))
    }

    /** Only run where there is a password store that may be written to: FWX_TEST_KEYRING=1. */
    @Test fun withAPasswordStore() {
        assumeTrue(System.getenv("FWX_TEST_KEYRING") == "1")
        val key = File(tmp.root, "key")
        val v = DesktopVault(Keyring(), key)
        assertFalse(v.isPlain)
        ServerStore(tmp.root, v).save(server, Secrets("hush"))
        assertFalse(key.exists())
        // Another start of the app.
        assertEquals(Secrets("hush"), ServerStore(tmp.root, DesktopVault(Keyring(), key)).secrets(server))
        // The same files are of no use without the password store.
        assertNull(ServerStore(tmp.root, DesktopVault(Keyring { throw IOException("no bus") }, key)).secrets(server))
    }
}
