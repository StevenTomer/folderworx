package org.folderworx.desktop

import org.folderworx.net.Vault
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Seals secrets with a key from [key], a file that only this person can read. */
class FileVault(private val key: File) : Vault {
    private val secret by lazy {
        if (!key.exists()) {
            key.parentFile.makePrivateFolder()
            // Private from the start, not only after it has been written.
            Files.createFile(key.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            Files.write(key.toPath(), ByteArray(32).also { SecureRandom().nextBytes(it) })
        }
        SecretKeySpec(key.readBytes(), "AES")
    }

    override fun seal(secret: ByteArray, tie: ByteArray): ByteArray = Cipher.getInstance(AES).run {
        init(Cipher.ENCRYPT_MODE, this@FileVault.secret)
        updateAAD(tie)
        iv + doFinal(secret)
    }

    override fun open(sealed: ByteArray, tie: ByteArray): ByteArray = Cipher.getInstance(AES).run {
        init(Cipher.DECRYPT_MODE, this@FileVault.secret, GCMParameterSpec(128, sealed, 0, 12))
        updateAAD(tie)
        doFinal(sealed, 12, sealed.size - 12)
    }

    private companion object { const val AES = "AES/GCM/NoPadding" }
}
