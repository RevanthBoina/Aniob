package com.aniob.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aniob.app.AniobApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * ADR-0001 contract: the store must never write the API key to the plaintext preferences
 * file — not as plaintext, and not under a software-derived key with an adjacent salt.
 * Whatever level the test environment supports (Keystore-backed under Robolectric may be
 * SESSION_ONLY), the plaintext file must contain no key material after a save or a clear.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = AniobApplication::class, sdk = [33])
class AniobSecretStoreSecurityTest {

    private fun plainPrefs(context: Context) =
        context.getSharedPreferences("aniob_prefs", Context.MODE_PRIVATE)

    @Test
    fun savedKeyNeverLandsInPlaintextPrefs() {
        val app = ApplicationProvider.getApplicationContext<AniobApplication>()
        val store = AniobSecretStore(app)
        try {
            store.setOmniRouteApiKey("sk-test-secret-material")
            val prefs = plainPrefs(app)
            assertFalse(prefs.contains("omniroute_api_key"))
            assertFalse(prefs.contains("omniroute_api_key_aes_gcm"))
            assertFalse(prefs.contains("omniroute_fallback_salt"))
            // And whatever level this environment offers, the key round-trips this session.
            assertEquals("sk-test-secret-material", store.getOmniRouteApiKey())
            assertTrue(store.isAvailable)
        } finally {
            store.setOmniRouteApiKey("")
        }
    }

    @Test
    fun clearingTheKeyRemovesItEverywhere() {
        val app = ApplicationProvider.getApplicationContext<AniobApplication>()
        val store = AniobSecretStore(app)
        store.setOmniRouteApiKey("sk-test-secret-material")
        store.setOmniRouteApiKey("")
        assertEquals("", store.getOmniRouteApiKey())
        val prefs = plainPrefs(app)
        assertFalse(prefs.contains("omniroute_api_key"))
        assertFalse(prefs.contains("omniroute_api_key_aes_gcm"))
    }
}
