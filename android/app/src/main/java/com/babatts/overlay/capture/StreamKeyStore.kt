package com.babatts.overlay.capture

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface StreamKeyCipher {
    fun encrypt(plaintext: String): String?
    fun decrypt(encoded: String): String?
}

interface KeyValueStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

class SharedPrefsKeyValueStorage(
    private val prefs: SharedPreferences
) : KeyValueStorage {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/**
 * Packs/unpacks `base64(iv + ciphertext)` payloads and handles stream-key encryption/migration
 * without ever persisting or logging plaintext keys.
 */
class StreamKeyStore(
    private val storage: KeyValueStorage,
    private val cipher: StreamKeyCipher
) {

    companion object {
        const val PREF_LEGACY_PLAINTEXT_KEY = "capture_youtube_stream_key"
        const val PREF_ENCRYPTED_KEY = "capture_youtube_stream_key_enc"
        const val GCM_IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128

        fun packPayload(iv: ByteArray, ciphertext: ByteArray): String {
            require(iv.size == GCM_IV_LENGTH_BYTES) { "Expected $GCM_IV_LENGTH_BYTES-byte GCM IV" }
            require(ciphertext.isNotEmpty()) { "Ciphertext cannot be empty" }
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            return Base64.getEncoder().encodeToString(combined)
        }

        fun unpackPayload(encoded: String): Pair<ByteArray, ByteArray>? {
            if (encoded.isBlank()) return null
            return try {
                val decoded = Base64.getDecoder().decode(encoded.trim())
                if (decoded.size <= GCM_IV_LENGTH_BYTES) return null
                val iv = decoded.copyOfRange(0, GCM_IV_LENGTH_BYTES)
                val ciphertext = decoded.copyOfRange(GCM_IV_LENGTH_BYTES, decoded.size)
                iv to ciphertext
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    /**
     * Loads the saved stream key.
     * - If the legacy plaintext preference exists, encrypts it, stores the ciphertext, and deletes
     *   the plaintext entry.
     * - If decryption fails (corrupt data, invalidated key, restored backup), deletes the stored
     *   entry and returns an empty string.
     */
    fun load(): String {
        val legacy = storage.getString(PREF_LEGACY_PLAINTEXT_KEY)
        if (legacy != null) {
            val trimmedLegacy = legacy.trim()
            if (trimmedLegacy.isNotEmpty()) {
                val encrypted = cipher.encrypt(trimmedLegacy)
                if (encrypted != null) {
                    storage.putString(PREF_ENCRYPTED_KEY, encrypted)
                    storage.remove(PREF_LEGACY_PLAINTEXT_KEY)
                    return trimmedLegacy
                }
                // Encryption failed (e.g., transient KeyStore error): never retain plaintext.
                storage.remove(PREF_LEGACY_PLAINTEXT_KEY)
                storage.remove(PREF_ENCRYPTED_KEY)
                return ""
            } else {
                storage.remove(PREF_LEGACY_PLAINTEXT_KEY)
            }
        }

        val encoded = storage.getString(PREF_ENCRYPTED_KEY)?.takeIf { it.isNotBlank() } ?: return ""
        val decrypted = cipher.decrypt(encoded)
        if (decrypted == null) {
            storage.remove(PREF_ENCRYPTED_KEY)
            return ""
        }
        return decrypted
    }

    fun save(keyOrUrl: String) {
        val trimmed = keyOrUrl.trim()
        storage.remove(PREF_LEGACY_PLAINTEXT_KEY)
        if (trimmed.isEmpty()) {
            storage.remove(PREF_ENCRYPTED_KEY)
            return
        }
        val encrypted = cipher.encrypt(trimmed)
        if (encrypted != null) {
            storage.putString(PREF_ENCRYPTED_KEY, encrypted)
        } else {
            storage.remove(PREF_ENCRYPTED_KEY)
        }
    }
}

/**
 * AES-256-GCM cipher backed by an AndroidKeyStore key with no user-authentication requirement.
 */
object AndroidKeyStoreStreamKeyCipher : StreamKeyCipher {

    private const val TAG = "StreamKeyCipher"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "baba_capture_stream_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    @Synchronized
    override fun encrypt(plaintext: String): String? {
        return try {
            val secretKey = getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            StreamKeyStore.packPayload(cipher.iv, ciphertext)
        } catch (e: Exception) {
            Log.w(TAG, "Stream key encryption failed: ${e.javaClass.simpleName}")
            null
        }
    }

    @Synchronized
    override fun decrypt(encoded: String): String? {
        val unpacked = StreamKeyStore.unpackPayload(encoded) ?: return null
        val (iv, ciphertext) = unpacked
        return try {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val key = (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
                ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(StreamKeyStore.GCM_TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "Stream key decryption failed; clearing stored key (${e.javaClass.simpleName})")
            null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }
}
