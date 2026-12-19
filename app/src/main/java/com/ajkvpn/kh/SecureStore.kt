package com.ajkvpn.kh

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts sensitive preference values (server secrets, subscription URLs, the device private key) with an AES-256-GCM
 * key that lives in the Android Keystore and never leaves it. Android 6.0+ (API 23+).
 *
 * On Android 5.x (API 21-22) the Keystore cannot hold AES keys, so values stay in app-private storage unencrypted
 * (they are still protected by the app sandbox; backups are disabled). Values written by older app versions are plain
 * text and are read as-is, then re-saved encrypted.
 */
object SecureStore {
    private const val ALIAS = "ajkvpn_prefs_key_v1"
    private const val PREFIX = "enc1:"

    fun isEncrypted(v: String?): Boolean = v != null && v.startsWith(PREFIX)

    private fun key(): SecretKey? {
        if (Build.VERSION.SDK_INT < 23) return null
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            val existing = ks.getKey(ALIAS, null)
            if (existing is SecretKey) existing
            else {
                val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                kg.init(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
                kg.generateKey()
            }
        } catch (e: Exception) {
            null
        }
    }

    /** True when values can be encrypted on this device. */
    fun available(): Boolean = key() != null

    /** Encrypted text ("enc1:...") or, when the Keystore is unavailable, the plain text unchanged. */
    fun encrypt(plain: String): String {
        val k = key() ?: return plain
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, k)
            val iv = c.iv
            val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX + Base64.encodeToString(iv + ct, Base64.NO_WRAP)
        } catch (e: Exception) {
            plain
        }
    }

    /** Plain text for a stored value; null when it is missing or cannot be decrypted (e.g. the key was lost). */
    fun decrypt(stored: String?): String? {
        if (stored == null) return null
        if (!stored.startsWith(PREFIX)) return stored            // written by an older version
        val k = key() ?: return null
        return try {
            val all = Base64.decode(stored.substring(PREFIX.length), Base64.NO_WRAP)
            if (all.size < 13 + 16) return null
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, all, 0, 12))
            String(c.doFinal(all, 12, all.size - 12), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
