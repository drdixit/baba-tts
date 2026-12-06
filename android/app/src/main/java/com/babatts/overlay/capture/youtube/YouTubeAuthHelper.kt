package com.babatts.overlay.capture.youtube

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.edit
import com.babatts.overlay.capture.ScreenCaptureManager
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.AccountPicker
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * YouTube authorization using Google Play Services [Identity.getAuthorizationClient] and the
 * system Google account picker ([AccountPicker]). Works natively via package name + signing SHA-1
 * without custom URI scheme redirects or browser session conflicts.
 *
 * The blocking functions must run off the main thread; [clearAllAndRevoke] is safe on the main thread.
 */
object YouTubeAuthHelper {

    private const val TAG = "YouTubeAuthHelper"
    /** Legacy v0.0.7/v0.0.8 web OAuth prefs file, wiped on clear login. */
    private const val LEGACY_WEB_AUTH_PREFS = "baba_youtube_auth"

    const val GOOGLE_ACCOUNT_TYPE = "com.google"
    const val MSG_CANCELLED = "Google sign-in was cancelled"
    const val MSG_NETWORK = "Network error during Google sign-in. Check your connection and try again."
    const val MSG_OAUTH_NOT_CONFIGURED =
        "Google sign-in isn't set up for this build. See README: YouTube sign-in setup"

    private const val STATUS_SIGN_IN_FAILED = 12500
    private const val STATUS_SIGN_IN_CANCELLED = 12501
    private const val STATUS_SIGN_IN_CURRENTLY_IN_PROGRESS = 12502
    private const val STATUS_DEVELOPER_CONSOLE_NOT_SET_UP = 28444

    sealed class Silent {
        data class Token(val accessToken: String) : Silent()
        /** No usable stored sign-in: the user has to choose or re-authorize an account. */
        object NeedsSignIn : Silent()
        /** The stored sign-in is fine but Google couldn't be reached. */
        object NetworkError : Silent()
        /** Google answered with an error other than missing consent (e.g. Play Services/client setup). */
        data class Failed(val message: String) : Silent()
    }

    /** Guards cached token & generation; never held during Play Services/network calls. */
    private val stateLock = Any()
    /** Serializes silent token refreshes so parallel callers share one result. */
    private val refreshLock = Any()
    private var cachedToken: String? = null
    private var cachedAccountName: String? = null
    /** Bumped on account commit and sign-out so an older in-flight refresh can't resurrect stale state. */
    private var generation = 0L

    /** Restores the Google account chosen at sign-in so requests never drift to another account. */
    fun savedAccount(context: Context): Account? =
        ScreenCaptureManager.loadYouTubeAccountName(context)?.let { Account(it, GOOGLE_ACCOUNT_TYPE) }

    /**
     * Builds the native Google account chooser intent. [setAlwaysShowAccountPicker] guarantees the
     * user sees all Gmail accounts on the device instead of silently picking a default account.
     */
    fun buildAccountPickerIntent(selectedAccount: Account? = null): Intent =
        AccountPicker.newChooseAccountIntent(
            AccountPicker.AccountChooserOptions.Builder()
                .setAllowableAccountsTypes(listOf(GOOGLE_ACCOUNT_TYPE))
                .setAlwaysShowAccountPicker(true)
                .setSelectedAccount(selectedAccount)
                .build()
        )

    /**
     * Requests the YouTube Data API scope. When [account] is known, targets that exact Gmail
     * account; otherwise [chooseAccount] asks Play Services to prompt for an account.
     */
    fun buildAuthorizationRequest(
        account: Account? = null,
        chooseAccount: Boolean = false
    ): AuthorizationRequest {
        val builder = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(YouTubeLiveApi.YOUTUBE_SCOPE)))
        if (account != null) {
            builder.setAccount(account)
        } else if (chooseAccount) {
            builder.setPrompt(AuthorizationRequest.Prompt.SELECT_ACCOUNT)
        }
        return builder.build()
    }

    /** Records the verified session token for [accountName] (memory only) and returns the new generation. */
    fun setSessionToken(token: String?, accountName: String?): Long {
        synchronized(stateLock) {
            generation++
            cachedToken = token?.takeIf { it.isNotBlank() }
            cachedAccountName = accountName?.takeIf { it.isNotBlank() }
            return generation
        }
    }

    /**
     * Atomically commits [token] and [accountName] only if the session generation is still
     * [expectedGen]. Returns the new generation on success, or null if a newer sign-in or
     * sign-out already superseded [expectedGen].
     */
    fun commitSessionTokenIfGeneration(
        expectedGen: Long,
        token: String?,
        accountName: String?
    ): Long? = synchronized(stateLock) {
        if (generation != expectedGen) return null
        generation++
        cachedToken = token?.takeIf { it.isNotBlank() }
        cachedAccountName = accountName?.takeIf { it.isNotBlank() }
        generation
    }

    internal fun currentGeneration(): Long = synchronized(stateLock) { generation }

    /** Returns the cached in-memory token if it belongs to [accountName]. */
    fun cachedSessionToken(accountName: String?): String? = synchronized(stateLock) {
        val token = cachedToken ?: return null
        val matches = if (accountName.isNullOrBlank()) {
            cachedAccountName == null
        } else {
            cachedAccountName == accountName
        }
        if (matches) token else null
    }

    /**
     * Obtains a token without UI, targeting [account]. [failedTokenToClear] is a token YouTube
     * just rejected; it is cleared locally and in Play Services before asking again.
     */
    fun silentTokenBlocking(
        context: Context,
        failedTokenToClear: String? = null,
        account: Account? = savedAccount(context),
        updateCache: Boolean = true
    ): Silent {
        val appContext = context.applicationContext
        synchronized(refreshLock) {
            val gen: Long
            synchronized(stateLock) {
                if (!failedTokenToClear.isNullOrBlank() && cachedToken == failedTokenToClear) {
                    cachedToken = null
                }
                val expectedEmail = account?.name
                val cached = cachedToken
                val matchesCache = if (expectedEmail == null) {
                    cachedAccountName == null
                } else {
                    cachedAccountName == expectedEmail
                }
                if (cached != null && matchesCache) {
                    return Silent.Token(cached)
                }
                gen = generation
            }

            if (!failedTokenToClear.isNullOrBlank()) {
                clearTokenFromPlayServices(appContext, failedTokenToClear)
            }

            return try {
                val client = Identity.getAuthorizationClient(appContext)
                val result = Tasks.await(
                    client.authorize(buildAuthorizationRequest(account = account)),
                    10,
                    TimeUnit.SECONDS
                )
                if (result.hasResolution()) {
                    Silent.NeedsSignIn
                } else {
                    val token = result.accessToken?.takeIf { it.isNotBlank() } ?: return Silent.NeedsSignIn
                    val resolvedEmail = extractAccount(result)?.name ?: account?.name
                    if (updateCache) {
                        synchronized(stateLock) {
                            if (gen != generation) return Silent.NeedsSignIn
                            cachedToken = token
                            cachedAccountName = resolvedEmail
                        }
                    }
                    Silent.Token(token)
                }
            } catch (e: Exception) {
                val apiEx = (e as? ApiException) ?: (e.cause as? ApiException)
                val statusCode = apiEx?.statusCode
                Log.w(TAG, "Silent authorization failed (code=$statusCode)", e)
                when {
                    statusCode == CommonStatusCodes.NETWORK_ERROR ||
                        statusCode == CommonStatusCodes.TIMEOUT ||
                        e is TimeoutException ||
                        e.cause is TimeoutException ||
                        e is IOException ||
                        e.cause is IOException -> Silent.NetworkError
                    statusCode == CommonStatusCodes.SIGN_IN_REQUIRED ||
                        statusCode == CommonStatusCodes.INVALID_ACCOUNT ||
                        statusCode == CommonStatusCodes.RESOLUTION_REQUIRED ||
                        statusCode == CommonStatusCodes.CANCELED ||
                        statusCode == STATUS_SIGN_IN_CANCELLED -> Silent.NeedsSignIn
                    else -> Silent.Failed(mapAuthFailureMessage(apiEx ?: e))
                }
            }
        }
    }

    /** Like [silentTokenBlocking], returning null for any failure. */
    fun authorizeSilentlyBlocking(
        context: Context,
        failedTokenToClear: String? = null,
        account: Account? = savedAccount(context),
        updateCache: Boolean = true
    ): String? = (silentTokenBlocking(context, failedTokenToClear, account, updateCache) as? Silent.Token)?.accessToken

    /** A token for the streaming service and background broadcast cleanup. */
    fun tokenForSessionBlocking(context: Context): String? {
        val account = savedAccount(context)
        cachedSessionToken(account?.name)?.let { return it }
        return authorizeSilentlyBlocking(context, account = account)
    }

    /** Clears a cached access token locally and in Play Services. Call off the main thread. */
    fun clearTokenBlocking(context: Context, accessToken: String) {
        synchronized(stateLock) {
            if (cachedToken == accessToken) cachedToken = null
        }
        clearTokenFromPlayServices(context.applicationContext, accessToken)
    }

    private fun clearTokenFromPlayServices(appContext: Context, accessToken: String) {
        if (accessToken.isBlank()) return
        try {
            val request = ClearTokenRequest.builder().setToken(accessToken).build()
            Tasks.await(
                Identity.getAuthorizationClient(appContext).clearToken(request),
                5,
                TimeUnit.SECONDS
            )
        } catch (e: Exception) {
            Log.w(TAG, "clearToken failed", e)
        }
    }

    /**
     * Clears all stored YouTube sign-in tokens & preferences immediately, and asks Google Play
     * Services to clear/revoke the grant in the background so the next sign-in prompts cleanly.
     */
    fun clearAllAndRevoke(
        context: Context,
        account: Account?,
        accessToken: String?
    ) {
        val appContext = context.applicationContext
        val tokenToClear: String?
        synchronized(stateLock) {
            generation++
            tokenToClear = accessToken?.takeIf { it.isNotBlank() } ?: cachedToken
            cachedToken = null
            cachedAccountName = null
        }
        appContext.getSharedPreferences(LEGACY_WEB_AUTH_PREFS, Context.MODE_PRIVATE).edit { clear() }

        val client = Identity.getAuthorizationClient(appContext)
        if (!tokenToClear.isNullOrBlank()) {
            try {
                client.clearToken(
                    ClearTokenRequest.builder().setToken(tokenToClear).build()
                ).addOnFailureListener { e ->
                    Log.w(TAG, "clearToken on sign-out failed", e)
                }
            } catch (e: Exception) {
                Log.w(TAG, "clearToken threw on sign-out", e)
            }
        }
        try {
            val builder = RevokeAccessRequest.builder()
                .setScopes(listOf(Scope(YouTubeLiveApi.YOUTUBE_SCOPE)))
            if (account != null) {
                builder.setAccount(account)
            }
            client.revokeAccess(builder.build())
                .addOnFailureListener { e ->
                    Log.w(TAG, "revokeAccess failed (local sign-in already cleared)", e)
                }
        } catch (e: Exception) {
            Log.w(TAG, "revokeAccess threw (local sign-in already cleared)", e)
        }
    }

    @Suppress("DEPRECATION")
    fun extractAccount(result: AuthorizationResult): Account? = result.toGoogleSignInAccount()?.account

    fun mapAuthFailureMessage(throwable: Throwable): String {
        val apiEx = (throwable as? ApiException) ?: (throwable.cause as? ApiException)
        val statusCode = apiEx?.statusCode
        val rawMsg = (apiEx?.message ?: throwable.message).orEmpty()
        val msgLower = rawMsg.lowercase()

        return when {
            statusCode == CommonStatusCodes.DEVELOPER_ERROR ||
                statusCode == STATUS_SIGN_IN_FAILED ||
                statusCode == STATUS_DEVELOPER_CONSOLE_NOT_SET_UP ||
                msgLower.contains("developer_error") ||
                msgLower.contains("developer console") ||
                msgLower.contains("not set up") ||
                msgLower.contains("unregistered") -> MSG_OAUTH_NOT_CONFIGURED
            statusCode == CommonStatusCodes.CANCELED ||
                statusCode == STATUS_SIGN_IN_CANCELLED -> MSG_CANCELLED
            statusCode == STATUS_SIGN_IN_CURRENTLY_IN_PROGRESS ->
                "Google sign-in is already in progress"
            statusCode == CommonStatusCodes.NETWORK_ERROR ||
                statusCode == CommonStatusCodes.TIMEOUT ||
                throwable is TimeoutException ||
                throwable.cause is TimeoutException ||
                throwable is IOException ||
                throwable.cause is IOException -> MSG_NETWORK
            statusCode == CommonStatusCodes.SIGN_IN_REQUIRED ||
                statusCode == CommonStatusCodes.INVALID_ACCOUNT ->
                "No usable Google account selected. Add or choose a Google account and try again."
            statusCode == ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED ||
                statusCode == ConnectionResult.SERVICE_DISABLED ||
                statusCode == CommonStatusCodes.API_NOT_CONNECTED ->
                "Google Play services is unavailable or needs an update."
            statusCode != null -> "Google sign-in failed (code $statusCode)"
            else -> "Google sign-in failed: ${throwable.localizedMessage ?: "Unknown error"}"
        }
    }
}
