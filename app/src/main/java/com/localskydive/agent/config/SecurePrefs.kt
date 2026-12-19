package com.localskydive.agent.config

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AndroidKeyStore-backed AES/GCM/NoPadding helper for encrypting sensitive SharedPreferences values
 * (API keys, MCP auth token) at rest.
 *
 * Format: "enc:v1:" + Base64(12-byte IV || ciphertext+128-bit GCM tag)
 *
 * Fails gracefully if AndroidKeyStore is unavailable (e.g. edge firmware or JVM unit tests)
 * without crashing or losing user data. Never logs secret values.
 */
class SecurePrefs(
    private val prefs: SharedPreferences,
    private val keyProvider: (() -> SecretKey?)? = null
) {
    private val keyLock = Any()
    private val loggedUnavailable = AtomicBoolean(false)

    @Volatile
    private var cachedKey: SecretKey? = null

    /** True when AndroidKeyStore AES-GCM key is available and active. */
    fun isKeystoreEncryptionActive(): Boolean = resolveKey() != null

    /** True when [prefKey] currently holds a non-empty value encrypted with [ENCRYPTED_PREFIX]. */
    fun isKeyEncrypted(prefKey: String): Boolean =
        isEncryptedValue(prefs.getString(prefKey, null))

    /** True when [prefKey] currently holds a non-empty plaintext (unencrypted) secret. */
    fun hasPlaintextSecret(prefKey: String): Boolean {
        val raw = prefs.getString(prefKey, null)
        return !raw.isNullOrEmpty() && !isEncryptedValue(raw)
    }

    /**
     * Reads a secret string from [prefs].
     * - Encrypted values ("enc:v1:...") are decrypted; if decryption fails, [default] is returned
     *   (never raw ciphertext).
     * - Legacy non-empty plaintext values are transparently migrated to encrypted storage in place
     *   when AndroidKeyStore is active, while still returning the plaintext value even if KeyStore
     *   is unavailable.
     */
    fun getSecret(prefKey: String, default: String = ""): String {
        val raw = prefs.getString(prefKey, null) ?: return default
        if (raw.isEmpty()) return ""

        if (isEncryptedValue(raw)) {
            val key = resolveKey() ?: return default
            val decrypted = decryptWithKey(raw, key)
            if (decrypted == null) {
                Log.w(TAG, "Failed to decrypt preference key=$prefKey")
                return default
            }
            return decrypted
        }

        // Legacy plaintext value: migrate seamlessly without clobbering concurrent writes.
        val key = resolveKey()
        if (key != null) {
            synchronized(keyLock) {
                if (prefs.getString(prefKey, null) == raw) {
                    val encrypted = encryptWithKey(raw, key)
                    if (encrypted != null) {
                        prefs.edit().putString(prefKey, encrypted).apply()
                    }
                }
            }
        }
        return raw
    }

    /** Encrypts and saves [value] under [prefKey] (empty strings are stored cleared). */
    fun putSecret(prefKey: String, value: String) {
        synchronized(keyLock) {
            prefs.edit().putString(prefKey, encodeForStorage(value)).apply()
        }
    }

    /**
     * Returns an encrypted "enc:v1:..." representation for [value] when KeyStore is active,
     * "" for empty input, or plaintext fallback only when KeyStore is unavailable.
     * Calling this separately per key always generates a fresh random GCM IV.
     */
    fun encodeForStorage(value: String): String {
        if (value.isEmpty()) return ""
        val key = resolveKey() ?: return value
        return encryptWithKey(value, key) ?: value
    }

    /**
     * Proactively migrates every non-empty plaintext secret in [prefKeys] to encrypted storage.
     * Returns the count of keys migrated during this call.
     */
    fun migrateKeys(prefKeys: Collection<String>): Int {
        if (prefKeys.isEmpty()) return 0
        val pending = prefKeys.distinct().filter { hasPlaintextSecret(it) }
        if (pending.isEmpty()) return 0

        val key = resolveKey() ?: return 0
        var migrated = 0
        synchronized(keyLock) {
            val editor = prefs.edit()
            for (prefKey in pending) {
                val raw = prefs.getString(prefKey, null) ?: continue
                if (raw.isEmpty() || isEncryptedValue(raw)) continue
                val encrypted = encryptWithKey(raw, key) ?: continue
                editor.putString(prefKey, encrypted)
                migrated++
            }
            if (migrated > 0) {
                editor.apply()
            }
        }
        return migrated
    }

    private fun resolveKey(): SecretKey? {
        cachedKey?.let { return it }
        synchronized(keyLock) {
            cachedKey?.let { return it }
            val loaded = try {
                keyProvider?.invoke() ?: getOrCreateKeystoreKey()
            } catch (e: Exception) {
                if (loggedUnavailable.compareAndSet(false, true)) {
                    Log.w(TAG, "KeyStore unavailable; using fallback (${e.javaClass.simpleName})")
                }
                null
            }
            if (loaded != null) {
                cachedKey = loaded
            }
            return loaded
        }
    }

    private fun getOrCreateKeystoreKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(AES_KEY_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val TAG = "SecurePrefs"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AES_KEY_BITS = 256
        internal const val GCM_IV_BYTES = 12
        internal const val GCM_TAG_BITS = 128
        internal const val GCM_TAG_BYTES = GCM_TAG_BITS / 8

        const val KEY_ALIAS = "localskydive.secrets"
        const val ENCRYPTED_PREFIX = "enc:v1:"

        fun isEncryptedValue(raw: String?): Boolean =
            !raw.isNullOrEmpty() && raw.startsWith(ENCRYPTED_PREFIX)

        internal fun encryptWithKey(plaintext: String, key: SecretKey): String? {
            if (plaintext.isEmpty()) return ""
            return try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key)
                val iv = cipher.iv
                if (iv == null || iv.size != GCM_IV_BYTES) return null
                val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                val combined = ByteArray(iv.size + ciphertext.size)
                System.arraycopy(iv, 0, combined, 0, iv.size)
                System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
                ENCRYPTED_PREFIX + Base64.getEncoder().encodeToString(combined)
            } catch (_: Exception) {
                null
            }
        }

        internal fun decryptWithKey(encoded: String, key: SecretKey): String? {
            if (!isEncryptedValue(encoded)) return null
            return try {
                val payload = encoded.removePrefix(ENCRYPTED_PREFIX)
                val combined = Base64.getDecoder().decode(payload)
                if (combined.size <= GCM_IV_BYTES + GCM_TAG_BYTES) return null
                val cipher = Cipher.getInstance(TRANSFORMATION)
                val spec = GCMParameterSpec(GCM_TAG_BITS, combined, 0, GCM_IV_BYTES)
                cipher.init(Cipher.DECRYPT_MODE, key, spec)
                val plainBytes = cipher.doFinal(combined, GCM_IV_BYTES, combined.size - GCM_IV_BYTES)
                String(plainBytes, Charsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }
    }
}
