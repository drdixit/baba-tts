package com.babatts.overlay

import com.babatts.overlay.capture.ScreenCaptureManager
import com.babatts.overlay.capture.youtube.BrowserLauncher
import com.babatts.overlay.capture.youtube.BrowserLauncher.BrowserCandidate
import com.babatts.overlay.capture.youtube.YouTubeAuthHelper
import com.babatts.overlay.capture.youtube.YouTubeOAuth
import com.babatts.overlay.ui.MainActivity
import com.babatts.overlay.ui.MainActivity.Companion.StreamKeyChatState
import com.babatts.overlay.ui.YouTubeChannelSheet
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

    @Test
    fun browserSelectionExcludesSelfDeduplicatesAndPutsChromeFirst() {
        val raw = listOf(
            BrowserCandidate("com.babatts.overlay", ".Redirect", "Baba TTS"),
            BrowserCandidate("android", ".ResolverActivity", "Android"),
            BrowserCandidate("org.mozilla.firefox", ".App", "Firefox"),
            BrowserCandidate("com.brave.browser", ".Main", "Brave"),
            BrowserCandidate("com.android.chrome", ".Main", "Chrome"),
            BrowserCandidate("com.android.chrome", ".Webapp", "Chrome Duplicate"),
            BrowserCandidate("com.chrome.beta", ".Main", "Chrome Beta"),
            BrowserCandidate("", ".Empty", "Empty"),
            BrowserCandidate("com.opera.browser", ".Opera", " ")
        )
        val picked = BrowserLauncher.selectBrowsers(raw, "com.babatts.overlay")
        assertEquals(
            listOf(
                "com.android.chrome",
                "com.chrome.beta",
                "com.brave.browser",
                "com.opera.browser",
                "org.mozilla.firefox"
            ),
            picked.map { it.packageName }
        )
        assertEquals("com.opera.browser", picked[3].label)
    }

    @Test
    fun browserSelectionPutsDeviceDefaultFirstWhenSet() {
        val raw = listOf(
            BrowserCandidate("com.android.chrome", ".Main", "Chrome"),
            BrowserCandidate("org.mozilla.firefox", ".App", "Firefox"),
            BrowserCandidate("com.sec.android.app.sbrowser", ".Main", "Samsung Internet")
        )
        val picked = BrowserLauncher.selectBrowsers(
            raw,
            ownPackageName = "com.babatts.overlay",
            defaultPackageName = "org.mozilla.firefox"
        )
        assertEquals(
            listOf("org.mozilla.firefox", "com.android.chrome", "com.sec.android.app.sbrowser"),
            picked.map { it.packageName }
        )
        // Ignored "android" resolver default falls back cleanly to Chrome-first ordering.
        val pickedResolver = BrowserLauncher.selectBrowsers(
            raw,
            ownPackageName = "com.babatts.overlay",
            defaultPackageName = "android"
        )
        assertEquals("com.android.chrome", pickedResolver.first().packageName)
    }

    @Test
    fun channelSubtitleFormatsHandleReconnectAndStreamKeyCleanly() {
        assertEquals("Sign in again", YouTubeChannelSheet.formatSubtitle("@babaji", needsReconnect = true, "Sign in again"))
        assertEquals("@babaji", YouTubeChannelSheet.formatSubtitle(" @babaji ", needsReconnect = false, "Sign in again"))
        assertEquals("", YouTubeChannelSheet.formatSubtitle("   ", needsReconnect = false, "Sign in again"))
        assertEquals(
            "Using stream key",
            YouTubeChannelSheet.formatSubtitle(
                handle = "@babaji",
                needsReconnect = true,
                reconnectLabel = "Sign in again",
                usingStreamKey = true,
                streamKeyLabel = "Using stream key"
            )
        )
    }

    @Test
    fun streamKeyModeRemainsIndependentFromYouTubeSignIn() {
        assertTrue(ScreenCaptureManager.resolveUseStreamKey(explicitPref = true, isSignedIn = true, hasStreamKey = false))
        assertFalse(ScreenCaptureManager.resolveUseStreamKey(explicitPref = false, isSignedIn = false, hasStreamKey = true))
        assertTrue(ScreenCaptureManager.resolveUseStreamKey(explicitPref = null, isSignedIn = false, hasStreamKey = true))
        assertFalse(ScreenCaptureManager.resolveUseStreamKey(explicitPref = null, isSignedIn = true, hasStreamKey = true))

        assertTrue(ScreenCaptureManager.shouldStreamWithSignedInChannel(useStreamKey = false, isSignedIn = true))
        assertFalse(ScreenCaptureManager.shouldStreamWithSignedInChannel(useStreamKey = true, isSignedIn = true))
        assertFalse(ScreenCaptureManager.shouldStreamWithSignedInChannel(useStreamKey = false, isSignedIn = false))
    }

    @Test
    fun streamKeyChatHintHandlesOffDraftReplaceSavedSignedInAndMissing() {
        assertEquals(
            StreamKeyChatState.CHAT_OFF,
            MainActivity.resolveStreamKeyChatHint(
                chatEnabled = false,
                savedChannelInput = "@saved",
                draftChannelInput = "@draft",
                signedIn = true,
                ownChannelTitle = "My Channel"
            ).state
        )

        val replacingDraft = MainActivity.resolveStreamKeyChatHint(
            chatEnabled = true,
            savedChannelInput = "@old",
            draftChannelInput = " @new ",
            signedIn = true,
            ownChannelTitle = "My Channel"
        )
        assertEquals(StreamKeyChatState.DRAFT_PENDING, replacingDraft.state)
        assertEquals("@new", replacingDraft.arg)

        val saved = MainActivity.resolveStreamKeyChatHint(
            chatEnabled = true,
            savedChannelInput = "@saved",
            draftChannelInput = "@saved",
            signedIn = true,
            ownChannelTitle = "My Channel"
        )
        assertEquals(StreamKeyChatState.SAVED_CUSTOM, saved.state)
        assertEquals("@saved", saved.arg)

        // Signed-out saved channel and blank/unapplied draft stay anchored on SAVED_CUSTOM.
        val signedOutSaved = MainActivity.resolveStreamKeyChatHint(
            chatEnabled = true,
            savedChannelInput = "@guest",
            draftChannelInput = "",
            signedIn = false,
            ownChannelTitle = ""
        )
        assertEquals(StreamKeyChatState.SAVED_CUSTOM, signedOutSaved.state)
        assertEquals("@guest", signedOutSaved.arg)

        val own = MainActivity.resolveStreamKeyChatHint(
            chatEnabled = true,
            savedChannelInput = "",
            draftChannelInput = "",
            signedIn = true,
            ownChannelTitle = "Baba Live"
        )
        assertEquals(StreamKeyChatState.SIGNED_IN_CHANNEL, own.state)
        assertEquals("Baba Live", own.arg)

        val missing = MainActivity.resolveStreamKeyChatHint(
            chatEnabled = true,
            savedChannelInput = "",
            draftChannelInput = "",
            signedIn = false,
            ownChannelTitle = ""
        )
        assertEquals(StreamKeyChatState.MISSING_CHANNEL, missing.state)
    }

    @Test
    fun redirectAcceptancePreventsStaleBrowserCollidingWithBusyFlow() {
        // Active browser hand-off matches even while START_CAPTURE is waiting.
        assertTrue(YouTubeOAuth.shouldAcceptRedirect("s1", activeBrowserState = "s1", otherFlowBusy = true))
        // Late redirect succeeds when app is idle.
        assertTrue(YouTubeOAuth.shouldAcceptRedirect("s1", activeBrowserState = null, otherFlowBusy = false))
        // Stale redirect is rejected while a silent Go Live or newer flow is busy.
        assertFalse(YouTubeOAuth.shouldAcceptRedirect("s1", activeBrowserState = null, otherFlowBusy = true))
        assertFalse(YouTubeOAuth.shouldAcceptRedirect("s1", activeBrowserState = "s2", otherFlowBusy = true))
    }
}
