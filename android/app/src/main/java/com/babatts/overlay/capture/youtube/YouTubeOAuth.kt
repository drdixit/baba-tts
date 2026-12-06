package com.babatts.overlay.capture.youtube

import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Google's OAuth web sign-in for installed apps (PKCE, custom URI scheme). Unlike Android's
 * Play Services account picker, Google's web page lets the user choose both their Gmail account
 * and any YouTube channel on it (including Brand Account channels). No Android APIs, so it can
 * be unit tested directly on JVM.
 */
object YouTubeOAuth {
    /** The "Baba TTS release" Android OAuth client (with Custom URI scheme enabled). Client IDs are public. */
    const val CLIENT_ID = "7677916876-soig1akf48sa067olrtudv8o5ej69dik.apps.googleusercontent.com"
    const val REDIRECT_SCHEME = "com.babatts.overlay"
    const val REDIRECT_PATH = "/oauth2redirect"
    const val REDIRECT_URI = "$REDIRECT_SCHEME:$REDIRECT_PATH"
    const val AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
    const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    const val REVOKE_URL = "https://oauth2.googleapis.com/revoke"

    private val random = SecureRandom()

    /** A random URL-safe string with [bytes] bytes of entropy. */
    fun randomToken(bytes: Int = 32): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }

    fun codeChallenge(verifier: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    /**
     * `select_account consent` makes Google show both its Google account picker and the YouTube
     * Brand Account / channel picker every time, and always returns a refresh token.
     */
    fun authorizationUrl(state: String, verifier: String): String {
        val params = linkedMapOf(
            "client_id" to CLIENT_ID,
            "redirect_uri" to REDIRECT_URI,
            "response_type" to "code",
            "scope" to YouTubeLiveApi.YOUTUBE_SCOPE,
            "state" to state,
            "code_challenge" to codeChallenge(verifier),
            "code_challenge_method" to "S256",
            "prompt" to "select_account consent"
        )
        return AUTH_URL + "?" + formBody(params)
    }

    fun codeExchangeParams(code: String, verifier: String): Map<String, String> = linkedMapOf(
        "client_id" to CLIENT_ID,
        "code" to code,
        "code_verifier" to verifier,
        "redirect_uri" to REDIRECT_URI,
        "grant_type" to "authorization_code"
    )

    fun refreshParams(refreshToken: String): Map<String, String> = linkedMapOf(
        "client_id" to CLIENT_ID,
        "refresh_token" to refreshToken,
        "grant_type" to "refresh_token"
    )

    fun formBody(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    sealed class Redirect {
        data class Code(val code: String) : Redirect()
        /** The user closed or declined Google's page. */
        object Denied : Redirect()
        data class Failed(val error: String) : Redirect()
    }

    /** Accepts only `com.babatts.overlay:/oauth2redirect` with no host. */
    fun isRedirect(scheme: String?, host: String?, path: String?): Boolean =
        scheme == REDIRECT_SCHEME && host.isNullOrEmpty() && path == REDIRECT_PATH

    /**
     * Reads Google's answer from the redirect's query parameters. The state must match the one
     * sent, or the answer came from somewhere else and is ignored.
     */
    fun parseRedirect(query: Map<String, String?>, expectedState: String?): Redirect {
        if (expectedState.isNullOrEmpty() || query["state"] != expectedState) return Redirect.Failed("state_mismatch")
        val error = query["error"]
        if (!error.isNullOrEmpty()) return if (error == "access_denied") Redirect.Denied else Redirect.Failed(error)
        val code = query["code"]
        return if (code.isNullOrEmpty()) Redirect.Failed("missing_code") else Redirect.Code(code)
    }

    /**
     * Allows an incoming OAuth redirect when it matches the active browser hand-off state OR when
     * no other auth/capture preparation flow is busy (preventing a stale external browser tab
     * from colliding with a new silent Go Live or capture prep flow).
     */
    fun shouldAcceptRedirect(
        redirectState: String?,
        activeBrowserState: String?,
        otherFlowBusy: Boolean
    ): Boolean {
        val matchesActive = !activeBrowserState.isNullOrEmpty() && redirectState == activeBrowserState
        return matchesActive || !otherFlowBusy
    }

    data class Tokens(val accessToken: String, val expiresInSeconds: Long, val refreshToken: String?)

    /** Parses a token endpoint response; null if it holds no access token. */
    fun parseTokens(json: String): Tokens? = try {
        val obj = JSONObject(json)
        val access = obj.optString("access_token")
        if (access.isEmpty()) {
            null
        } else {
            Tokens(
                accessToken = access,
                expiresInSeconds = obj.optLong("expires_in", 3600L).coerceAtLeast(60L),
                refreshToken = if (obj.isNull("refresh_token")) null else obj.optString("refresh_token").ifEmpty { null }
            )
        }
    } catch (_: JSONException) {
        null
    }

    /** The `error` field of a token endpoint error response, or null. */
    fun parseError(json: String): String? = try {
        JSONObject(json).optString("error").ifEmpty { null }
    } catch (_: JSONException) {
        null
    }
}
