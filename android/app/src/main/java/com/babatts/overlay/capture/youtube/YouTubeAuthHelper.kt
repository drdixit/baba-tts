package com.babatts.overlay.capture.youtube

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.babatts.overlay.capture.AndroidKeyStoreStreamKeyCipher
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * YouTube sign-in through Google's web page (see [YouTubeOAuth]). The refresh token is stored
 * encrypted with an Android Keystore key; access tokens live in memory only.
 * The blocking functions must run off the main thread; [signOut] is safe on the main thread.
 */
object YouTubeAuthHelper {

    private const val TAG = "YouTubeAuthHelper"
    /** Excluded from backups: the Keystore key that decrypts it never leaves the phone. */
    private const val PREFS = "baba_youtube_auth"
    private const val PREF_REFRESH_TOKEN = "refresh_token_enc"
    private const val PREF_PENDING_STATE = "pending_state"
    private const val PREF_PENDING_VERIFIER = "pending_verifier"
    private const val PREF_PENDING_STARTED_AT = "pending_started_at"
    /** Google's sign-in page is abandoned after this long. */
    private const val PENDING_MAX_AGE_MS = 30L * 60 * 1000
    /** A token this close to expiry is refreshed first. */
    private const val EXPIRY_MARGIN_MS = 2L * 60 * 1000

    const val MSG_CANCELLED = "Google sign-in was cancelled"
    const val MSG_NETWORK = "Network error during Google sign-in. Check your connection and try again."

    class AuthException(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** Tokens from a finished sign-in that aren't saved yet: see [commitSignIn]. */
    class NewSignIn internal constructor(
        val accessToken: String,
        internal val refreshToken: String,
        internal val expiresAtElapsed: Long
    )

    sealed class Silent {
        data class Token(val accessToken: String) : Silent()
        /** No usable stored sign-in: the user has to go through Google's page. */
        object NeedsSignIn : Silent()
        /** The stored sign-in is fine but Google couldn't be reached. */
        object NetworkError : Silent()
        /** Google answered with an error other than a revoked sign-in (e.g. a client setup problem). */
        data class Failed(val message: String) : Silent()
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** Guards the fields below; never held during network calls. */
    private val stateLock = Any()
    /** One refresh at a time, so parallel callers share the result instead of all asking Google. */
    private val refreshLock = Any()
    private var cachedToken: String? = null
    private var cachedExpiresAt = 0L
    /** Bumped by every sign-in and sign-out, so a refresh that started before can't undo it. */
    private var generation = 0L

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Exactly `com.babatts.overlay:/oauth2redirect`: right scheme and path, no host. */
    fun isRedirect(uri: Uri?): Boolean =
        uri != null && uri.scheme == YouTubeOAuth.REDIRECT_SCHEME && uri.host.isNullOrEmpty() &&
            uri.path == YouTubeOAuth.REDIRECT_PATH

    /** True when a refresh token is stored, so tokens can be had without Google's page. */
    fun hasStoredSignIn(context: Context): Boolean =
        !prefs(context).getString(PREF_REFRESH_TOKEN, null).isNullOrBlank()

    /**
     * Starts a sign-in: remembers a fresh state and PKCE verifier (they survive the app being
     * killed while the browser is open) and returns the Google page to open.
     */
    fun beginSignIn(context: Context): Uri {
        val state = YouTubeOAuth.randomToken(16)
        val verifier = YouTubeOAuth.randomToken(48)
        prefs(context).edit()
            .putString(PREF_PENDING_STATE, state)
            .putString(PREF_PENDING_VERIFIER, verifier)
            .putLong(PREF_PENDING_STARTED_AT, System.currentTimeMillis())
            .apply()
        return Uri.parse(YouTubeOAuth.authorizationUrl(state, verifier))
    }

    private fun pendingState(context: Context): String? {
        val p = prefs(context)
        val age = System.currentTimeMillis() - p.getLong(PREF_PENDING_STARTED_AT, 0L)
        return p.getString(PREF_PENDING_STATE, null)?.takeIf { it.isNotEmpty() && age in 0..PENDING_MAX_AGE_MS }
    }

    /**
     * True only for Google's answer to the sign-in this app started: right scheme and path, and
     * the state it sent. Anything else (a stale tab, another app) is ignored without a word.
     */
    fun isAnswerToPendingSignIn(context: Context, uri: Uri?): Boolean {
        if (!isRedirect(uri)) return false
        val expected = pendingState(context) ?: return false
        return uri?.getQueryParameter("state") == expected
    }

    /**
     * Takes the pending sign-in for Google's answer [uri]: returns its PKCE verifier and forgets
     * it, so the same answer can't be used twice (a browser that delivers it again is ignored).
     * Null when [uri] isn't the answer to the pending sign-in. Call on the main thread.
     */
    fun claimPendingSignIn(context: Context, uri: Uri?): String? {
        if (!isAnswerToPendingSignIn(context, uri)) return null
        val verifier = prefs(context).getString(PREF_PENDING_VERIFIER, null)
        cancelPendingSignIn(context)
        return verifier?.takeIf { it.isNotEmpty() }
    }

    fun cancelPendingSignIn(context: Context) {
        prefs(context).edit()
            .remove(PREF_PENDING_STATE)
            .remove(PREF_PENDING_VERIFIER)
            .remove(PREF_PENDING_STARTED_AT)
            .apply()
    }

    /**
     * Exchanges Google's answer for tokens. Nothing is saved yet: the caller checks which channel
     * the user picked and then calls [commitSignIn], so a failed switch keeps the current channel.
     * Throws [AuthException] with a message for the user.
     */
    fun completeSignInBlocking(redirect: Uri, verifier: String): NewSignIn {
        val query = redirect.queryParameterNames.associateWith { redirect.getQueryParameter(it) }
        // The state was checked by [claimPendingSignIn]; pass it through so parseRedirect agrees.
        val answer = YouTubeOAuth.parseRedirect(query, query["state"])
        val code = when (answer) {
            YouTubeOAuth.Redirect.Denied -> throw AuthException(MSG_CANCELLED)
            is YouTubeOAuth.Redirect.Failed -> throw AuthException("Google sign-in failed (${answer.error}).")
            is YouTubeOAuth.Redirect.Code -> answer.code
        }
        val tokens = try {
            postToken(YouTubeOAuth.codeExchangeParams(code, verifier))
        } catch (e: RevokedException) {
            throw AuthException("Google sign-in expired. Try again.", e)
        }
        val refresh = tokens.refreshToken
            ?: throw AuthException("Google didn't allow offline access. Try signing in again.")
        return NewSignIn(
            accessToken = tokens.accessToken,
            refreshToken = refresh,
            expiresAtElapsed = SystemClock.elapsedRealtime() + tokens.expiresInSeconds * 1000
        )
    }

    /** Saves a sign-in once its channel is confirmed; it replaces the previous one. */
    fun commitSignIn(context: Context, signIn: NewSignIn) {
        val encrypted = AndroidKeyStoreStreamKeyCipher.encrypt(signIn.refreshToken)
            ?: throw AuthException("Couldn't store the sign-in securely on this phone.")
        synchronized(stateLock) {
            generation++
            prefs(context).edit().putString(PREF_REFRESH_TOKEN, encrypted).apply()
            cachedToken = signIn.accessToken
            cachedExpiresAt = signIn.expiresAtElapsed
        }
    }

    /**
     * An access token without showing any screen, refreshed when needed. [failedTokenToClear] is
     * a token YouTube just rejected; it is never handed out again.
     */
    fun silentTokenBlocking(context: Context, failedTokenToClear: String? = null): Silent {
        synchronized(refreshLock) {
            val gen: Long
            val encrypted: String?
            synchronized(stateLock) {
                if (!failedTokenToClear.isNullOrBlank() && cachedToken == failedTokenToClear) cachedToken = null
                val cached = cachedToken
                if (cached != null && SystemClock.elapsedRealtime() < cachedExpiresAt - EXPIRY_MARGIN_MS) {
                    return Silent.Token(cached)
                }
                gen = generation
                encrypted = prefs(context).getString(PREF_REFRESH_TOKEN, null)
            }
            if (encrypted.isNullOrBlank()) return Silent.NeedsSignIn
            val refresh = AndroidKeyStoreStreamKeyCipher.decrypt(encrypted)
            if (refresh == null) {
                // Unreadable (e.g. the Keystore key is gone): forget it so the app asks again.
                dropRefreshTokenIf(context, gen, encrypted)
                return Silent.NeedsSignIn
            }
            return try {
                val tokens = postToken(YouTubeOAuth.refreshParams(refresh))
                synchronized(stateLock) {
                    // Signed out or signed in again meanwhile: this result belongs to the old sign-in.
                    if (gen != generation) return Silent.NeedsSignIn
                    cachedToken = tokens.accessToken
                    cachedExpiresAt = SystemClock.elapsedRealtime() + tokens.expiresInSeconds * 1000
                    tokens.refreshToken?.let { rotated ->
                        AndroidKeyStoreStreamKeyCipher.encrypt(rotated)?.let {
                            prefs(context).edit().putString(PREF_REFRESH_TOKEN, it).apply()
                        }
                    }
                }
                Silent.Token(tokens.accessToken)
            } catch (e: RevokedException) {
                // The user removed access in their Google account, or the token expired.
                Log.w(TAG, "Stored YouTube sign-in no longer works")
                dropRefreshTokenIf(context, gen, encrypted)
                Silent.NeedsSignIn
            } catch (e: AuthException) {
                Log.w(TAG, "Token refresh failed: ${e.message}")
                // Only a connection problem is "network"; Google's own errors are shown as they are.
                if (e.cause is IOException) Silent.NetworkError else Silent.Failed(e.message ?: MSG_NETWORK)
            } catch (e: Exception) {
                Log.w(TAG, "Token refresh failed: ${e.javaClass.simpleName}")
                Silent.NetworkError
            }
        }
    }

    private fun dropRefreshTokenIf(context: Context, gen: Long, encrypted: String) {
        synchronized(stateLock) {
            val p = prefs(context)
            if (gen == generation && p.getString(PREF_REFRESH_TOKEN, null) == encrypted) {
                p.edit().remove(PREF_REFRESH_TOKEN).apply()
            }
        }
    }

    /** Like [silentTokenBlocking], but null for any failure. */
    fun authorizeSilentlyBlocking(context: Context, failedTokenToClear: String? = null): String? =
        (silentTokenBlocking(context, failedTokenToClear) as? Silent.Token)?.accessToken

    /** A token for the streaming service and other background work. */
    fun tokenForSessionBlocking(context: Context): String? = authorizeSilentlyBlocking(context)

    /** Forgets a cached access token so it is never handed out again. */
    fun clearTokenBlocking(@Suppress("UNUSED_PARAMETER") context: Context, accessToken: String) {
        synchronized(stateLock) {
            if (cachedToken == accessToken) cachedToken = null
        }
    }

    /**
     * Signs out: forgets every token here at once and asks Google to revoke them in the
     * background. Never waits on a refresh in progress; that refresh discards its result.
     */
    fun signOut(context: Context) {
        val encrypted: String?
        val access: String?
        synchronized(stateLock) {
            generation++
            access = cachedToken
            cachedToken = null
            cachedExpiresAt = 0L
            val p = prefs(context)
            encrypted = p.getString(PREF_REFRESH_TOKEN, null)
            p.edit().remove(PREF_REFRESH_TOKEN).apply()
        }
        cancelPendingSignIn(context)
        if (encrypted == null && access == null) return
        revokeInBackground { encrypted?.let { AndroidKeyStoreStreamKeyCipher.decrypt(it) } ?: access }
    }

    /** A sign-in that won't be used (wrong channel, failed check): asks Google to revoke it. */
    fun discardSignIn(signIn: NewSignIn) {
        revokeInBackground { signIn.refreshToken }
    }

    private fun revokeInBackground(token: () -> String?) {
        Thread({
            val toRevoke = token() ?: return@Thread
            try {
                val request = Request.Builder()
                    .url(YouTubeOAuth.REVOKE_URL)
                    .post(FormBody.Builder().add("token", toRevoke).build())
                    .build()
                client.newCall(request).execute().close()
            } catch (e: Exception) {
                Log.w(TAG, "Revoke failed (local sign-in already cleared): ${e.javaClass.simpleName}")
            }
        }, "yt-revoke").start()
    }

    private class RevokedException : IOException()

    private fun postToken(params: Map<String, String>): YouTubeOAuth.Tokens {
        val form = FormBody.Builder().apply { params.forEach { (k, v) -> add(k, v) } }.build()
        val request = Request.Builder().url(YouTubeOAuth.TOKEN_URL).post(form).build()
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    return YouTubeOAuth.parseTokens(body)
                        ?: throw AuthException("Google sent an unexpected answer. Try again.")
                }
                val error = YouTubeOAuth.parseError(body)
                if (error == "invalid_grant") throw RevokedException()
                throw AuthException("Google sign-in failed (${error ?: "HTTP ${response.code}"}).")
            }
        } catch (e: RevokedException) {
            throw e
        } catch (e: IOException) {
            throw AuthException(MSG_NETWORK, e)
        }
    }

    fun mapAuthFailureMessage(throwable: Throwable): String = when (throwable) {
        is AuthException -> throwable.message ?: MSG_CANCELLED
        is IOException -> MSG_NETWORK
        else -> "Google sign-in failed: ${throwable.localizedMessage ?: "Unknown error"}"
    }
}
