package com.babatts.overlay.capture.youtube

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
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
    private const val PENDING_MAX_AGE_MS = 30L * 60 * 1000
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
        /** Google answered with an error other than a revoked sign-in. */
        data class Failed(val message: String) : Silent()
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** Guards cached token & generation; never held during network calls. */
    private val stateLock = Any()
    /** Serializes token refreshes so parallel callers share one result. */
    private val refreshLock = Any()
    private var cachedToken: String? = null
    private var cachedExpiresAt = 0L
    /** Bumped by commit and sign-out so an in-flight refresh can't resurrect old state. */
    private var generation = 0L

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Exactly `com.babatts.overlay:/oauth2redirect`: right scheme and path, no host. */
    fun isRedirect(uri: Uri?): Boolean =
        uri != null && YouTubeOAuth.isRedirect(uri.scheme, uri.host, uri.path)

    /** True when a refresh token is stored, so tokens can be had without Google's page. */
    fun hasStoredSignIn(context: Context): Boolean =
        !prefs(context).getString(PREF_REFRESH_TOKEN, null).isNullOrBlank()

    internal fun currentGeneration(): Long = synchronized(stateLock) { generation }

    /**
     * Starts a sign-in: remembers a fresh state and PKCE verifier (they survive the app being
     * killed while the browser is open) and returns Google's OAuth URL.
     */
    fun beginSignIn(context: Context): Uri {
        val state = YouTubeOAuth.randomToken(16)
        val verifier = YouTubeOAuth.randomToken(48)
        prefs(context).edit {
            putString(PREF_PENDING_STATE, state)
            putString(PREF_PENDING_VERIFIER, verifier)
            putLong(PREF_PENDING_STARTED_AT, System.currentTimeMillis())
        }
        return YouTubeOAuth.authorizationUrl(state, verifier).toUri()
    }

    private fun pendingState(context: Context): String? {
        val p = prefs(context)
        val age = System.currentTimeMillis() - p.getLong(PREF_PENDING_STARTED_AT, 0L)
        return p.getString(PREF_PENDING_STATE, null)?.takeIf { it.isNotEmpty() && age in 0..PENDING_MAX_AGE_MS }
    }

    /**
     * True only for Google's answer to the sign-in this app started: right scheme, path, and state.
     */
    fun isAnswerToPendingSignIn(context: Context, uri: Uri?): Boolean {
        if (!isRedirect(uri)) return false
        val expected = pendingState(context) ?: return false
        return uri?.getQueryParameter("state") == expected
    }

    /**
     * Takes the pending sign-in for Google's answer [uri]: returns its PKCE verifier and clears it
     * so the same redirect cannot be replayed.
     */
    fun claimPendingSignIn(context: Context, uri: Uri?): String? {
        if (!isAnswerToPendingSignIn(context, uri)) return null
        val verifier = prefs(context).getString(PREF_PENDING_VERIFIER, null)
        cancelPendingSignIn(context)
        return verifier?.takeIf { it.isNotEmpty() }
    }

    fun cancelPendingSignIn(context: Context) {
        prefs(context).edit {
            remove(PREF_PENDING_STATE)
            remove(PREF_PENDING_VERIFIER)
            remove(PREF_PENDING_STARTED_AT)
        }
    }

    /**
     * Exchanges Google's answer for tokens. Nothing is saved yet: the caller verifies the picked
     * channel and calls [commitSignIn], so a failed switch leaves the active channel intact.
     */
    fun completeSignInBlocking(redirect: Uri, verifier: String): NewSignIn {
        val query = redirect.queryParameterNames.associateWith { redirect.getQueryParameter(it) }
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

    /** Saves a verified sign-in, replacing the previous one atomically when generation matches. */
    fun commitSignIn(context: Context, signIn: NewSignIn, expectedGen: Long? = null): Boolean {
        val encrypted = AndroidKeyStoreStreamKeyCipher.encrypt(signIn.refreshToken)
            ?: throw AuthException("Couldn't store the sign-in securely on this phone.")
        synchronized(stateLock) {
            if (expectedGen != null && generation != expectedGen) return false
            generation++
            prefs(context).edit { putString(PREF_REFRESH_TOKEN, encrypted) }
            cachedToken = signIn.accessToken
            cachedExpiresAt = signIn.expiresAtElapsed
            return true
        }
    }

    /** Returns an access token silently, refreshing if needed. */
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
                dropRefreshTokenIf(context, gen, encrypted)
                return Silent.NeedsSignIn
            }
            return try {
                val tokens = postToken(YouTubeOAuth.refreshParams(refresh))
                synchronized(stateLock) {
                    if (gen != generation) {
                        // A newer sign-in committed while this refresh was in flight; use its token if live.
                        val live = cachedToken
                        if (live != null && SystemClock.elapsedRealtime() < cachedExpiresAt - EXPIRY_MARGIN_MS) {
                            return Silent.Token(live)
                        }
                        return Silent.NeedsSignIn
                    }
                    cachedToken = tokens.accessToken
                    cachedExpiresAt = SystemClock.elapsedRealtime() + tokens.expiresInSeconds * 1000
                    tokens.refreshToken?.let { rotated ->
                        AndroidKeyStoreStreamKeyCipher.encrypt(rotated)?.let {
                            prefs(context).edit { putString(PREF_REFRESH_TOKEN, it) }
                        }
                    }
                }
                Silent.Token(tokens.accessToken)
            } catch (e: RevokedException) {
                Log.w(TAG, "Stored YouTube sign-in no longer works")
                dropRefreshTokenIf(context, gen, encrypted)
                Silent.NeedsSignIn
            } catch (e: AuthException) {
                Log.w(TAG, "Token refresh failed: ${e.message}")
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
                p.edit { remove(PREF_REFRESH_TOKEN) }
            }
        }
    }

    /** Like [silentTokenBlocking], returning null for any failure. */
    fun authorizeSilentlyBlocking(context: Context, failedTokenToClear: String? = null): String? =
        (silentTokenBlocking(context, failedTokenToClear) as? Silent.Token)?.accessToken

    /** A token for the streaming service and background broadcast cleanup. */
    fun tokenForSessionBlocking(context: Context): String? = authorizeSilentlyBlocking(context)

    /** Forgets a cached access token so it is never handed out again. */
    fun clearTokenBlocking(@Suppress("UNUSED_PARAMETER") context: Context, accessToken: String) {
        synchronized(stateLock) {
            if (cachedToken == accessToken) cachedToken = null
        }
    }

    /**
     * Signs out: wipes stored tokens locally and revokes the grant at Google in the background.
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
            p.edit { remove(PREF_REFRESH_TOKEN) }
        }
        cancelPendingSignIn(context)
        if (encrypted == null && access == null) return
        revokeInBackground { encrypted?.let { AndroidKeyStoreStreamKeyCipher.decrypt(it) } ?: access }
    }

    /**
     * Drops an uncommitted sign-in without revoking at Google (revoking cancels the whole user+client
     * grant, which would also kill an already-active channel on the same account).
     */
    @Suppress("UNUSED_PARAMETER")
    fun discardSignIn(signIn: NewSignIn) = Unit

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
