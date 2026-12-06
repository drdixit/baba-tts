package com.babatts.overlay

import com.babatts.overlay.capture.youtube.YouTubeAuthHelper
import com.babatts.overlay.capture.youtube.YouTubeOAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URLDecoder

class YouTubeAuthHelperTest {

    @Test
    fun codeChallengeMatchesRfc7636Example() {
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            YouTubeOAuth.codeChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        )
    }

    @Test
    fun randomTokensAreUrlSafeAndUnique() {
        val a = YouTubeOAuth.randomToken(48)
        val b = YouTubeOAuth.randomToken(48)
        assertNotEquals(a, b)
        assertTrue(Regex("^[A-Za-z0-9_-]{64}$").matches(a))
    }

    @Test
    fun authorizationUrlForcesAccountAndBrandChannelChooserWithPkce() {
        val url = YouTubeOAuth.authorizationUrl("st", "verifier")
        val params = url.substringAfter('?').split('&').associate {
            val (k, v) = it.split('=', limit = 2)
            k to URLDecoder.decode(v, "UTF-8")
        }
        assertTrue(url.startsWith(YouTubeOAuth.AUTH_URL + "?"))
        assertEquals(YouTubeOAuth.CLIENT_ID, params["client_id"])
        assertEquals("com.babatts.overlay:/oauth2redirect", params["redirect_uri"])
        assertEquals("code", params["response_type"])
        assertEquals("https://www.googleapis.com/auth/youtube", params["scope"])
        assertEquals("st", params["state"])
        assertEquals("S256", params["code_challenge_method"])
        assertEquals(YouTubeOAuth.codeChallenge("verifier"), params["code_challenge"])
        assertEquals("select_account consent", params["prompt"])
        assertNull(params["login_hint"])
        assertTrue("spaces are %20, not +", !url.contains('+'))
    }

    @Test
    fun tokenRequestParamsBuildCodeAndRefreshPayloads() {
        val codeParams = YouTubeOAuth.codeExchangeParams("auth-code", "pkce-verifier")
        assertEquals(YouTubeOAuth.CLIENT_ID, codeParams["client_id"])
        assertEquals("auth-code", codeParams["code"])
        assertEquals("pkce-verifier", codeParams["code_verifier"])
        assertEquals("com.babatts.overlay:/oauth2redirect", codeParams["redirect_uri"])
        assertEquals("authorization_code", codeParams["grant_type"])

        val refreshParams = YouTubeOAuth.refreshParams("ref-tok")
        assertEquals(YouTubeOAuth.CLIENT_ID, refreshParams["client_id"])
        assertEquals("ref-tok", refreshParams["refresh_token"])
        assertEquals("refresh_token", refreshParams["grant_type"])
    }

    @Test
    fun redirectNeedsMatchingState() {
        assertEquals(
            YouTubeOAuth.Redirect.Code("abc"),
            YouTubeOAuth.parseRedirect(mapOf("state" to "s1", "code" to "abc"), "s1")
        )
        assertEquals(
            YouTubeOAuth.Redirect.Failed("state_mismatch"),
            YouTubeOAuth.parseRedirect(mapOf("state" to "evil", "code" to "abc"), "s1")
        )
        assertEquals(
            YouTubeOAuth.Redirect.Failed("state_mismatch"),
            YouTubeOAuth.parseRedirect(mapOf("state" to "s1", "code" to "abc"), null)
        )
        assertEquals(
            YouTubeOAuth.Redirect.Denied,
            YouTubeOAuth.parseRedirect(mapOf("state" to "s1", "error" to "access_denied"), "s1")
        )
        assertEquals(
            YouTubeOAuth.Redirect.Failed("missing_code"),
            YouTubeOAuth.parseRedirect(mapOf("state" to "s1"), "s1")
        )
    }

    @Test
    fun parsesTokenAndErrorResponses() {
        val t = YouTubeOAuth.parseTokens("""{"access_token":"a","expires_in":3599,"refresh_token":"r"}""")!!
        assertEquals("a", t.accessToken)
        assertEquals(3599L, t.expiresInSeconds)
        assertEquals("r", t.refreshToken)
        assertNull(YouTubeOAuth.parseTokens("""{"access_token":"a","refresh_token":null}""")!!.refreshToken)
        assertNull(YouTubeOAuth.parseTokens("""{"error":"invalid_grant"}"""))
        assertNull(YouTubeOAuth.parseTokens("not json"))
        assertEquals("invalid_grant", YouTubeOAuth.parseError("""{"error":"invalid_grant"}"""))
        assertNull(YouTubeOAuth.parseError("<html>"))
    }

    @Test
    fun isRedirectAcceptsOnlyExactCustomSchemeAndPath() {
        val good = java.net.URI.create("com.babatts.overlay:/oauth2redirect?code=1&state=2")
        assertTrue(YouTubeOAuth.isRedirect(good.scheme, good.host, good.path))
        val badHost = java.net.URI.create("com.babatts.overlay://host/oauth2redirect")
        assertFalse(YouTubeOAuth.isRedirect(badHost.scheme, badHost.host, badHost.path))
        val badScheme = java.net.URI.create("https://example.com/oauth2redirect")
        assertFalse(YouTubeOAuth.isRedirect(badScheme.scheme, badScheme.host, badScheme.path))
        assertFalse(YouTubeAuthHelper.isRedirect(null))
    }

    @Test
    fun mapAuthFailureMessageHandlesAuthAndNetworkExceptions() {
        assertEquals("Custom error", YouTubeAuthHelper.mapAuthFailureMessage(YouTubeAuthHelper.AuthException("Custom error")))
        assertEquals(YouTubeAuthHelper.MSG_NETWORK, YouTubeAuthHelper.mapAuthFailureMessage(IOException("offline")))
        assertTrue(YouTubeAuthHelper.mapAuthFailureMessage(IllegalStateException("boom")).contains("boom"))
    }
}
