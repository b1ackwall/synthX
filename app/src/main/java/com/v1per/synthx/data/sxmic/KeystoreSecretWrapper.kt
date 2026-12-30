package com.v1per.synthx.data.sxmic

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [SecretWrapper] over a non-exportable AES-256 key in the Android Keystore (no user authentication), with
 * AES-GCM. Keystore keys never leave the device, so a copied or transferred pairing file cannot be decrypted;
 * [FileSxmicComputerStore] then reads it as damaged.
 *
 * Wrapped layout: one format byte, the 12-byte IV, then the GCM ciphertext and tag. The associated data names the
 * purpose, so this ciphertext cannot be swapped for another.
 */
class KeystoreSecretWrapper(private val alias: String = DEFAULT_ALIAS) : SecretWrapper {

    override fun wrap(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: generateKey())
        cipher.updateAAD(ASSOCIATED_DATA)
        val iv = cipher.iv
        if (iv.size != IV_BYTES) throw GeneralSecurityException("Unexpected GCM IV length ${iv.size}")
        return byteArrayOf(FORMAT) + iv + cipher.doFinal(plain)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        if (wrapped.size <= 1 + IV_BYTES || wrapped[0] != FORMAT) {
            throw SxmicKeyLostException("The wrapped device key has an unknown layout")
        }
        val key = existingKey() ?: throw SxmicKeyLostException("The device-key wrapping key does not exist")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, wrapped, 1, IV_BYTES))
        cipher.updateAAD(ASSOCIATED_DATA)
        return try {
            cipher.doFinal(wrapped, 1 + IV_BYTES, wrapped.size - 1 - IV_BYTES)
        } catch (e: AEADBadTagException) {
            throw SxmicKeyLostException("The wrapped device key was not made with this wrapping key", e)
        }
    }

    override fun destroy() {
        val keyStore = keyStore()
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun existingKey(): SecretKey? = keyStore().getKey(alias, null) as? SecretKey

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        const val DEFAULT_ALIAS = "sxmic_device_key_wrap"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_BITS = 256
        private const val TAG_BITS = 128
        private const val IV_BYTES = 12
        private const val FORMAT: Byte = 1
        private val ASSOCIATED_DATA = "synthX sxmic device key 1".toByteArray(Charsets.US_ASCII)
    }
}
