package org.folderworx.net

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The key lives in Android's Keystore and can't leave the device. The app takes no part in backups. */
object AndroidVault : Vault {
    private const val AES = "AES/GCM/NoPadding"
    private const val ALIAS = "server-secrets"
    private const val IV = 12

    override fun seal(secret: ByteArray, tie: ByteArray): ByteArray {
        val c = Cipher.getInstance(AES)
        c.init(Cipher.ENCRYPT_MODE, key())
        c.updateAAD(tie)
        return c.iv + c.doFinal(secret)
    }

    override fun open(sealed: ByteArray, tie: ByteArray): ByteArray {
        val c = Cipher.getInstance(AES)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, IV))
        c.updateAAD(tie)
        return c.doFinal(sealed, IV, sealed.size - IV)
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build(),
            )
        }.generateKey()
    }
}
