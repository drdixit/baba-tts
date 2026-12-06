package com.babatts.overlay

import android.accounts.Account
import com.babatts.overlay.capture.youtube.YouTubeAuthHelper
import com.babatts.overlay.capture.youtube.YouTubeLiveApi
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.common.api.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeoutException

class YouTubeAuthHelperTest {

    @Test
    fun buildAuthorizationRequestBindsExplicitAccountWhenProvided() {
        val acct = Account("streamer@gmail.com", YouTubeAuthHelper.GOOGLE_ACCOUNT_TYPE)
        val req = YouTubeAuthHelper.buildAuthorizationRequest(account = acct, chooseAccount = false)
        assertSame(acct, req.account)
        assertTrue(req.requestedScopes.contains(Scope(YouTubeLiveApi.YOUTUBE_SCOPE)))
    }

    @Test
    fun buildAuthorizationRequestWithoutAccountPromptsForAccount() {
        val req = YouTubeAuthHelper.buildAuthorizationRequest(account = null, chooseAccount = true)
        assertNull(req.account)
        assertTrue(req.requestedScopes.contains(Scope(YouTubeLiveApi.YOUTUBE_SCOPE)))
        assertEquals(AuthorizationRequest.Prompt.SELECT_ACCOUNT, req.prompt)
    }

    @Test
    fun sessionTokenMatchesAccountAndRejectsNullWildcard() {
        YouTubeAuthHelper.setSessionToken("tok-unknown", null)
        assertEquals("tok-unknown", YouTubeAuthHelper.cachedSessionToken(null))
        assertNull(YouTubeAuthHelper.cachedSessionToken("first@gmail.com"))

        YouTubeAuthHelper.setSessionToken("tok-1", "first@gmail.com")
        assertEquals("tok-1", YouTubeAuthHelper.cachedSessionToken("first@gmail.com"))
        assertNull(YouTubeAuthHelper.cachedSessionToken("second@gmail.com"))
        assertNull(YouTubeAuthHelper.cachedSessionToken(null))

        val genBefore = YouTubeAuthHelper.currentGeneration()
        YouTubeAuthHelper.setSessionToken(null, null)
        assertNull(YouTubeAuthHelper.cachedSessionToken("first@gmail.com"))
        assertTrue(YouTubeAuthHelper.currentGeneration() > genBefore)
    }

    @Test
    fun commitSessionTokenIfGenerationCommitsOnlyWhenGenerationMatches() {
        val startGen = YouTubeAuthHelper.setSessionToken("old-tok", "old@gmail.com")
        val committedGen = YouTubeAuthHelper.commitSessionTokenIfGeneration(
            expectedGen = startGen,
            token = "new-tok",
            accountName = "new@gmail.com"
        )
        assertEquals(startGen + 1, committedGen)
        assertEquals(committedGen, YouTubeAuthHelper.currentGeneration())
        assertEquals("new-tok", YouTubeAuthHelper.cachedSessionToken("new@gmail.com"))
        assertNull(YouTubeAuthHelper.cachedSessionToken("old@gmail.com"))

        // If generation was superseded (e.g. Clear login), stale commit must fail and not overwrite cache
        val staleResult = YouTubeAuthHelper.commitSessionTokenIfGeneration(
            expectedGen = startGen,
            token = "stale-tok",
            accountName = "stale@gmail.com"
        )
        assertNull(staleResult)
        assertEquals("new-tok", YouTubeAuthHelper.cachedSessionToken("new@gmail.com"))
        assertNull(YouTubeAuthHelper.cachedSessionToken("stale@gmail.com"))
    }

    @Test
    fun mapAuthFailureMessageCoversPlayServicesIoAndTimeoutErrors() {
        assertEquals(
            YouTubeAuthHelper.MSG_OAUTH_NOT_CONFIGURED,
            YouTubeAuthHelper.mapAuthFailureMessage(ApiException(Status(CommonStatusCodes.DEVELOPER_ERROR)))
        )
        assertEquals(
            YouTubeAuthHelper.MSG_CANCELLED,
            YouTubeAuthHelper.mapAuthFailureMessage(ApiException(Status(CommonStatusCodes.CANCELED)))
        )
        assertEquals(
            YouTubeAuthHelper.MSG_NETWORK,
            YouTubeAuthHelper.mapAuthFailureMessage(ApiException(Status(CommonStatusCodes.NETWORK_ERROR)))
        )
        assertEquals(
            YouTubeAuthHelper.MSG_NETWORK,
            YouTubeAuthHelper.mapAuthFailureMessage(IOException("offline"))
        )
        assertEquals(
            YouTubeAuthHelper.MSG_NETWORK,
            YouTubeAuthHelper.mapAuthFailureMessage(TimeoutException("timed out"))
        )
        assertTrue(
            YouTubeAuthHelper.mapAuthFailureMessage(ApiException(Status(CommonStatusCodes.SIGN_IN_REQUIRED)))
                .contains("Google account")
        )
    }
}
