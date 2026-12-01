package com.babatts.overlay

import com.babatts.overlay.capture.KeyValueStorage
import com.babatts.overlay.capture.StreamKeyCipher
import com.babatts.overlay.capture.StreamKeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class StreamKeyStoreTest {

    private class InMemoryStorage : KeyValueStorage {
        val map = mutableMapOf<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
    }

    private class FakeCipher(var failDecrypt: Boolean = false) : StreamKeyCipher {
        override fun encrypt(plaintext: String): String {
            val iv = ByteArray(StreamKeyStore.GCM_IV_LENGTH_BYTES) { (it + 1).toByte() }
            val ct = plaintext.toByteArray(Charsets.UTF_8).map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
            return StreamKeyStore.packPayload(iv, ct)
        }

        override fun decrypt(encoded: String): String? {
            if (failDecrypt) return null
            val (_, ct) = StreamKeyStore.unpackPayload(encoded) ?: return null
            return String(ct.map { (it.toInt() xor 0x5A).toByte() }.toByteArray(), Charsets.UTF_8)
        }
    }

    @Test
    fun payloadPackingRoundTripsIvAndCiphertext() {
        val iv = ByteArray(12) { it.toByte() }
        val ciphertext = byteArrayOf(10, 20, 30, 40, 50)
        val encoded = StreamKeyStore.packPayload(iv, ciphertext)

        val unpacked = StreamKeyStore.unpackPayload(encoded)
        assertNotNull(unpacked)
        assertEquals(iv.toList(), unpacked!!.first.toList())
        assertEquals(ciphertext.toList(), unpacked.second.toList())

        assertNull(StreamKeyStore.unpackPayload(""))
        assertNull(StreamKeyStore.unpackPayload("not-base64!!!"))
        // 12 bytes with zero ciphertext bytes must be rejected
        assertNull(StreamKeyStore.unpackPayload(Base64.getEncoder().encodeToString(ByteArray(12))))
    }

    @Test
    fun saveEncryptsAndLoadDecryptsWithoutLeavingPlaintext() {
        val storage = InMemoryStorage()
        val cipher = FakeCipher()
        val store = StreamKeyStore(storage, cipher)

        store.save("  abcd-efgh-1234  ")
        assertFalse(storage.map.containsKey(StreamKeyStore.PREF_LEGACY_PLAINTEXT_KEY))
        val storedCipher = storage.map[StreamKeyStore.PREF_ENCRYPTED_KEY]
        assertNotNull(storedCipher)
        assertFalse(storedCipher!!.contains("abcd-efgh-1234"))
        assertEquals("abcd-efgh-1234", store.load())

        // Saving blank clears stored entry
        store.save("   ")
        assertFalse(storage.map.containsKey(StreamKeyStore.PREF_ENCRYPTED_KEY))
        assertEquals("", store.load())
    }

    @Test
    fun loadMigratesLegacyPlaintextAndDeletesPlaintextEntry() {
        val storage = InMemoryStorage()
        storage.putString(StreamKeyStore.PREF_LEGACY_PLAINTEXT_KEY, "legacy-yt-key-999")
        val cipher = FakeCipher()
        val store = StreamKeyStore(storage, cipher)

        val loaded = store.load()
        assertEquals("legacy-yt-key-999", loaded)
        assertFalse(storage.map.containsKey(StreamKeyStore.PREF_LEGACY_PLAINTEXT_KEY))
        assertTrue(storage.map.containsKey(StreamKeyStore.PREF_ENCRYPTED_KEY))

        // Subsequent load reads encrypted value cleanly
        assertEquals("legacy-yt-key-999", store.load())
    }

    @Test
    fun decryptionFailureClearsStoredValueAndReturnsEmpty() {
        val storage = InMemoryStorage()
        val cipher = FakeCipher()
        val store = StreamKeyStore(storage, cipher)

        store.save("secret-stream-key")
        assertTrue(storage.map.containsKey(StreamKeyStore.PREF_ENCRYPTED_KEY))

        // Simulate restored backup / invalidated keystore key
        cipher.failDecrypt = true
        assertEquals("", store.load())
        assertFalse(storage.map.containsKey(StreamKeyStore.PREF_ENCRYPTED_KEY))
    }
}
