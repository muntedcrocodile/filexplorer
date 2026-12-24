// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-256-GCM with a non-exportable AndroidKeyStore key. Blob layout: 12-byte IV, then ciphertext+tag. */
class KeystoreCipher(private val alias: String = "filexplorer-remote-secrets") : SecretCipher {
    // Background transfers must work without a biometric prompt. Never regenerate
    // a missing key during reads, or rotate on transient device/Keystore failures.
    private fun key(alias: String, create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return gen.generateKey()
    }

    override fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray {
        val name = "$alias-v2"
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        try {
            c.init(Cipher.ENCRYPT_MODE, key(name, create = true))
        } catch (_: KeyPermanentlyInvalidatedException) {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(name)
            c.init(Cipher.ENCRYPT_MODE, key(name, create = true))
        }
        c.updateAAD(aad)
        val iv = c.iv
        require(iv.size == 12)
        return iv + c.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray, aad: ByteArray?): ByteArray {
        require(blob.size > 12 + 16) { "Corrupt secret" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        val name = if (aad == null) alias else "$alias-v2"
        c.init(Cipher.DECRYPT_MODE, key(name, create = false), GCMParameterSpec(128, blob, 0, 12))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(blob, 12, blob.size - 12)
    }
}
