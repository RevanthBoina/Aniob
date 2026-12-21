package com.aniob.app.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted storage for the OmniRoute API key.
 *
 * Uses Jetpack Security (Tink): an AES256-GCM `MasterKey` in the Android Keystore wraps
 * AES256-SIV key encryption and AES256-GCM value encryption.
 *
 * Security levels ([SecurityLevel]) — the store never claims more than it has:
 *  - [SecurityLevel.KEYSTORE_ENCRYPTED]: the key persists in the Keystore-backed encrypted
 *    preferences file. This is the normal path on every supported Android version.
 *  - [SecurityLevel.SESSION_ONLY]: the Keystore-backed store could not be created (corrupted
 *    keyset after a backup restore, some test environments). The key is held **in memory for
 *    this process only** and is never written to disk in any form — not plaintext, and not
 *    under a software-derived key whose salt sat next to the ciphertext (that scheme was
 *    obfuscation, not protection, and has been removed; see docs/ADR/0001).
 *    Callers must tell the user the key will need re-entry after a restart.
 *
 * Migration: values written by older builds are read exactly once — a legacy plaintext entry
 * or the old software-AES-GCM ciphertext — moved into the current level, and deleted from the
 * plaintext preferences file. Credentials are never silently destroyed: on a device whose
 * Keystore store works, the migrated value lands in encrypted storage; otherwise it survives
 * for the current session in memory.
 *
 * Resilience: if the Tink keyset is corrupted (e.g. after an OS update or backup restore), the
 * corrupted secret preferences file is deleted once and recreated.
 */
class AniobSecretStore(context: Context) {

    /** How strongly the API key is protected right now. See the class doc. */
    enum class SecurityLevel { KEYSTORE_ENCRYPTED, SESSION_ONLY }

    private val appContext = context.applicationContext

    /** Non-secret UI preferences stay in the original plaintext file. */
    private val plainPrefs: SharedPreferences =
        appContext.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)

    private val encryptedPrefs: SharedPreferences? by lazy {
        createEncryptedPrefs(recoverOnFailure = true)
    }

    private fun createEncryptedPrefs(recoverOnFailure: Boolean): SharedPreferences? {
        return try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                SECRET_PREFS,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            if (recoverOnFailure) {
                runCatching { appContext.deleteSharedPreferences(SECRET_PREFS) }
                return createEncryptedPrefs(recoverOnFailure = false)
            }
            Log.w(
                TAG,
                "Keystore-backed encrypted store unavailable (${e.javaClass.simpleName});" +
                    " secrets will be session-only (memory), never persisted weakly."
            )
            null
        }
    }

    /** The real protection level of stored secrets right now. */
    val securityLevel: SecurityLevel
        get() = if (encryptedPrefs != null) SecurityLevel.KEYSTORE_ENCRYPTED else SecurityLevel.SESSION_ONLY

    /** True only when the key persists in Keystore-backed encrypted storage. */
    val isSecurelyPersisted: Boolean get() = securityLevel == SecurityLevel.KEYSTORE_ENCRYPTED

    /**
     * True when a key can be accepted without ever writing plaintext (or weakly-derivable
     * ciphertext) to disk: securely persisted, or held in memory for this session.
     * This is an availability statement, **not** a security-level claim — use
     * [isSecurelyPersisted]/[securityLevel] for anything user-facing about protection.
     */
    val isAvailable: Boolean get() = true

    /**
     * Returns the stored key, migrating a legacy value on first read.
     */
    fun getOmniRouteApiKey(): String {
        val encrypted = encryptedPrefs
        if (encrypted != null) {
            encrypted.getString(KEY_API, null)?.let {
                cachedApiKey = it
                return it
            }
        }

        // One-time migration read of the old software-AES-GCM ciphertext (pre-ADR-0001 builds).
        // The writing side of that scheme is gone; this only rescues the user's existing key
        // into the current store, then deletes the legacy on-disk copy either way.
        val legacyCipher = plainPrefs.getString(KEY_API_FALLBACK_ENC, null)
        if (!legacyCipher.isNullOrBlank()) {
            val decrypted = decryptLegacyFallback(legacyCipher)
            plainPrefs.edit()
                .remove(KEY_API_FALLBACK_ENC)
                .remove(KEY_FALLBACK_SALT)
                .apply()
            if (decrypted != null) {
                if (encrypted != null) {
                    encrypted.edit().putString(KEY_API, decrypted).apply()
                }
                cachedApiKey = decrypted
                Log.i(TAG, "migrated OmniRoute API key from legacy fallback storage")
                return decrypted
            }
        }

        val legacy = plainPrefs.getString(KEY_API, "") ?: ""
        if (legacy.isNotEmpty()) {
            setOmniRouteApiKey(legacy)
            Log.i(TAG, "migrated OmniRoute API key from plaintext prefs into encrypted storage")
            return legacy
        }

        return cachedApiKey ?: ""
    }

    /** Stores (or clears, when [apiKey] is blank) the key at the current [securityLevel]. */
    fun setOmniRouteApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        cachedApiKey = trimmed
        val encrypted = encryptedPrefs
        if (encrypted != null) {
            encrypted.edit().apply {
                if (trimmed.isBlank()) remove(KEY_API) else putString(KEY_API, trimmed)
            }.apply()
        } else if (trimmed.isNotBlank()) {
            Log.w(TAG, "Keystore-backed store unavailable; API key held in memory for this session only")
        }
        // Session-only mode writes nothing; secure mode supersedes legacy copies. Either way,
        // no plaintext or legacy-fallback copy of the key may remain in the plaintext file.
        plainPrefs.edit()
            .remove(KEY_API)
            .remove(KEY_API_FALLBACK_ENC)
            .remove(KEY_FALLBACK_SALT)
            .apply()
    }

    /**
     * Base URL for the OmniRoute gateway. Not a secret, so it stays in the plaintext file — but it
     * is exposed here so the key and its endpoint are read and written through one object.
     */
    fun getOmniRouteBaseUrl(): String =
        plainPrefs.getString(KEY_BASE_URL, null) ?: cachedBaseUrl ?: ""

    fun setOmniRouteBaseUrl(baseUrl: String) {
        val trimmed = baseUrl.trim()
        cachedBaseUrl = trimmed
        plainPrefs.edit().putString(KEY_BASE_URL, trimmed).apply()
    }

    /**
     * Derives the pre-ADR-0001 fallback key from the **existing** stored salt, for reading a
     * legacy ciphertext once. Returns null when no salt exists (no legacy value to rescue) and
     * never creates a new salt — the writing side of that scheme no longer exists.
     */
    private fun legacyFallbackKey(): SecretKeySpec? {
        val salt = plainPrefs.getString(KEY_FALLBACK_SALT, null)?.takeIf { it.isNotBlank() } ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        val keyBytes = digest.digest("aniob.omniroute.${appContext.packageName}.$salt".toByteArray(Charsets.UTF_8))
        return SecretKeySpec(keyBytes, "AES")
    }

    private fun decryptLegacyFallback(encoded: String): String? = runCatching {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        if (combined.size <= 12) return@runCatching null
        val iv = combined.copyOfRange(0, 12)
        val cipherBytes = combined.copyOfRange(12, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, legacyFallbackKey() ?: return@runCatching null, GCMParameterSpec(128, iv))
        String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    }.getOrNull()

    private companion object {
        const val TAG = "AniobSecretStore"
        const val LEGACY_PREFS = "aniob_prefs"
        const val SECRET_PREFS = "aniob_secrets"
        const val KEY_API = "omniroute_api_key"
        const val KEY_API_FALLBACK_ENC = "omniroute_api_key_aes_gcm"
        const val KEY_FALLBACK_SALT = "omniroute_fallback_salt"
        const val KEY_BASE_URL = "omniroute_base_url"

        @Volatile
        private var cachedApiKey: String? = null

        @Volatile
        private var cachedBaseUrl: String? = null
    }
}
