package com.babatts.overlay.capture.youtube

import android.accounts.Account
import android.content.Context
import android.util.Log
import com.babatts.overlay.capture.ScreenCaptureManager
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit

/**
 * Helpers for Google Identity Services [com.google.android.gms.auth.api.identity.AuthorizationClient]
 * and YouTube channel pre-fill without persisting OAuth access tokens to disk.
 */
object YouTubeAuthHelper {

    private const val TAG = "YouTubeAuthHelper"
    const val MSG_OAUTH_NOT_CONFIGURED =
        "Google sign-in isn't set up for this build. See README: YouTube sign-in setup"

    private const val STATUS_SIGN_IN_FAILED = 12500
    private const val STATUS_SIGN_IN_CANCELLED = 12501
    private const val STATUS_SIGN_IN_CURRENTLY_IN_PROGRESS = 12502
    private const val STATUS_DEVELOPER_CONSOLE_NOT_SET_UP = 28444

    private const val GOOGLE_ACCOUNT_TYPE = "com.google"

    /** Restores the account saved at sign-in so token requests don't drift to another account. */
    fun savedAccount(context: Context): Account? =
        ScreenCaptureManager.loadYouTubeAccountName(context)?.let { Account(it, GOOGLE_ACCOUNT_TYPE) }

    /**
     * [chooseAccount] always shows Google's account picker instead of reusing the last account.
     * Otherwise [account], when known, is used.
     */
    fun buildAuthorizationRequest(
        account: Account? = null,
        chooseAccount: Boolean = false
    ): AuthorizationRequest {
        val builder = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(YouTubeLiveApi.YOUTUBE_SCOPE)))
        if (chooseAccount) {
            builder.setPrompt(AuthorizationRequest.Prompt.SELECT_ACCOUNT)
        } else if (account != null) {
            builder.setAccount(account)
        }
        return builder.build()
    }

    /**
     * Attempts silent authorization from a background thread (e.g. for token refresh on 401
     * or best-effort broadcast completion in [com.babatts.overlay.capture.ScreenCaptureService]).
     * Returns null if interaction is required or authorization fails.
     */
    fun authorizeSilentlyBlocking(
        context: Context,
        failedTokenToClear: String? = null,
        account: Account? = savedAccount(context)
    ): String? {
        val client = Identity.getAuthorizationClient(context.applicationContext)
        if (!failedTokenToClear.isNullOrBlank()) {
            if (sessionToken == failedTokenToClear) sessionToken = null
            clearTokenBlocking(context, failedTokenToClear)
        }
        return try {
            val result = Tasks.await(client.authorize(buildAuthorizationRequest(account)), 10, TimeUnit.SECONDS)
            if (result.hasResolution()) {
                null
            } else {
                result.accessToken?.takeIf { it.isNotBlank() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Silent authorization failed", e)
            null
        }
    }

    /**
     * The token the app last verified for the signed-in channel (memory only). Silent requests
     * can fail, or pick another account, when Google never told us the account's name.
     */
    @Volatile
    var sessionToken: String? = null

    /** A token for the streaming service: the verified one first, otherwise a silent request. */
    fun tokenForSessionBlocking(context: Context): String? =
        sessionToken?.takeIf { it.isNotBlank() } ?: authorizeSilentlyBlocking(context)

    /** Clears a cached access token. Call from a background thread; failures are ignored. */
    fun clearTokenBlocking(context: Context, accessToken: String) {
        try {
            val request = ClearTokenRequest.builder().setToken(accessToken).build()
            Tasks.await(
                Identity.getAuthorizationClient(context.applicationContext).clearToken(request),
                5,
                TimeUnit.SECONDS
            )
        } catch (e: Exception) {
            Log.w(TAG, "clearToken failed", e)
        }
    }

    fun revokeAccessBestEffort(
        context: Context,
        account: Account?,
        accessToken: String?
    ) {
        val client = Identity.getAuthorizationClient(context.applicationContext)
        if (!accessToken.isNullOrBlank()) {
            try {
                client.clearToken(
                    ClearTokenRequest.builder().setToken(accessToken).build()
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
                    Log.w(TAG, "revokeAccess failed (local state already cleared)", e)
                }
        } catch (e: Exception) {
            Log.w(TAG, "revokeAccess threw (local state already cleared)", e)
        }
    }

    fun mapAuthFailureMessage(throwable: Throwable): String {
        val apiEx = throwable as? ApiException
        val statusCode = apiEx?.statusCode
        val rawMsg = throwable.message.orEmpty()
        val msgLower = rawMsg.lowercase()

        return when {
            statusCode == CommonStatusCodes.DEVELOPER_ERROR ||
                statusCode == STATUS_SIGN_IN_FAILED ||
                statusCode == STATUS_DEVELOPER_CONSOLE_NOT_SET_UP ||
                msgLower.contains("developer_error") ||
                msgLower.contains("developer console") ||
                msgLower.contains("not set up") ||
                msgLower.contains("unregistered") -> {
                MSG_OAUTH_NOT_CONFIGURED
            }
            statusCode == CommonStatusCodes.CANCELED ||
                statusCode == STATUS_SIGN_IN_CANCELLED -> {
                "Google sign-in was cancelled"
            }
            statusCode == STATUS_SIGN_IN_CURRENTLY_IN_PROGRESS -> {
                "Google sign-in is already in progress"
            }
            statusCode == CommonStatusCodes.NETWORK_ERROR -> {
                "Network error during Google sign-in. Check your connection and try again."
            }
            statusCode == CommonStatusCodes.SIGN_IN_REQUIRED ||
                statusCode == CommonStatusCodes.INVALID_ACCOUNT -> {
                "No usable Google account on this device. Sign in to Google in Android Settings and try again."
            }
            statusCode == CommonStatusCodes.SERVICE_VERSION_UPDATE_REQUIRED ||
                statusCode == CommonStatusCodes.SERVICE_DISABLED ||
                statusCode == CommonStatusCodes.API_NOT_CONNECTED -> {
                "Google Play services is unavailable or needs an update."
            }
            statusCode != null -> {
                "Google sign-in failed (code $statusCode)"
            }
            else -> {
                "Google sign-in failed: ${throwable.localizedMessage ?: "Unknown error"}"
            }
        }
    }
}
