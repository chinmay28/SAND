package com.sandvault.app.core.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class OAuthCallbackTest {
    @Test
    fun theRedirectIsCaughtOnce() {
        OAuthCallback(port = 0).use { cb ->
            var got: Map<String, String>? = null
            val t = thread { got = cb.await(10_000) }
            val conn = URL(cb.redirectUri + "?code=abc%2F1&state=xyz").openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            assertTrue(conn.inputStream.bufferedReader().readText().contains("SAND Vault"))
            t.join()
            assertEquals(mapOf("code" to "abc/1", "state" to "xyz"), got)
        }
    }

    @Test
    fun aPastedAddressIsRead() {
        assertEquals("c", OAuthCallback.parse("http://127.0.0.1:8123/api/providers/oauth/callback?code=c&state=s")!!["code"])
        assertNull(OAuthCallback.parse("no query here"))
    }

    @Test
    fun theAuthorizationAddressCarriesWhatTheServerSends() {
        val (verifier, challenge) = OAuth.pkce()
        assertTrue(verifier.length >= 43)
        val url = OAuth.authUrl(OAuth.GOOGLE, "id.apps", OAuth.REDIRECT_URI, "st", challenge)
        for (part in listOf("response_type=code", "client_id=id.apps", "access_type=offline", "prompt=consent",
            "code_challenge_method=S256", "redirect_uri=http%3A%2F%2F127.0.0.1%3A8123%2Fapi%2Fproviders%2Foauth%2Fcallback")) {
            assertTrue(part, url.contains(part))
        }
        val dbx = OAuth.authUrl(OAuth.DROPBOX, "key", OAuth.REDIRECT_URI, "st", null)
        assertTrue(dbx.contains("token_access_type=offline"))
    }
}
