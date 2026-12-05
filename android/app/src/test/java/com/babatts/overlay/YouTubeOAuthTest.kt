package com.babatts.overlay

import com.babatts.overlay.capture.CameraFacing
import com.babatts.overlay.capture.ScreenCaptureManager
import com.babatts.overlay.capture.youtube.YouTubeOAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class YouTubeOAuthTest {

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
    fun authorizationUrlAsksForChannelPickerAndPkce() {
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
        assertTrue("spaces are %20, not +", !url.contains('+'))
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
    fun parsesTokenResponses() {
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
    fun cameraFacingFallsBackToTheCameraThePhoneHas() {
        val both = setOf(CameraFacing.FRONT, CameraFacing.BACK)
        assertEquals(CameraFacing.BACK, ScreenCaptureManager.resolveCameraFacing(both, CameraFacing.BACK))
        assertEquals(CameraFacing.BACK, ScreenCaptureManager.resolveCameraFacing(setOf(CameraFacing.BACK), CameraFacing.FRONT))
        assertEquals(CameraFacing.FRONT, ScreenCaptureManager.resolveCameraFacing(setOf(CameraFacing.FRONT), CameraFacing.BACK))
        assertNull(ScreenCaptureManager.resolveCameraFacing(emptySet(), CameraFacing.FRONT))
        assertEquals(CameraFacing.FRONT, CameraFacing.fromPref(null))
        assertEquals(CameraFacing.BACK, CameraFacing.fromPref("back"))
    }

    @Test
    fun backCameraIsNeverMirrored() {
        // The camera service mirrors the front camera itself; the shader only undoes that.
        assertEquals(false, com.babatts.overlay.capture.CaptureConfig.cameraNeedsFlip(frontFacing = true, mirror = true))
        assertEquals(true, com.babatts.overlay.capture.CaptureConfig.cameraNeedsFlip(frontFacing = true, mirror = false))
        assertEquals(false, com.babatts.overlay.capture.CaptureConfig.cameraNeedsFlip(frontFacing = false, mirror = true))
        assertEquals(false, com.babatts.overlay.capture.CaptureConfig.cameraNeedsFlip(frontFacing = false, mirror = false))
    }
}
