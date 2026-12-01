package com.babatts.overlay.capture.youtube

import com.babatts.overlay.capture.BroadcastPrivacy
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit

data class YouTubeChannelInfo(
    val id: String,
    val title: String
)

data class YouTubeLiveStream(
    val id: String,
    val rtmpsUrl: String
)

data class YouTubeBroadcast(
    val id: String,
    val title: String
)

data class PreparedLiveBroadcast(
    val streamId: String,
    val broadcastId: String,
    val rtmpsUrl: String,
    val createdNewStream: Boolean
)

enum class YouTubeErrorReason {
    UNAUTHORIZED,
    NOT_FOUND,
    QUOTA_EXCEEDED,
    LIVE_STREAMING_NOT_ENABLED,
    INSUFFICIENT_PERMISSIONS,
    NETWORK,
    API_ERROR
}

class YouTubeApiException(
    val reason: YouTubeErrorReason,
    val httpCode: Int = 0,
    val apiReason: String? = null,
    override val message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Pure JVM OkHttp + org.json client for YouTube Data API v3 live broadcast setup.
 * No Android UI dependencies so it can be unit-tested directly with MockWebServer.
 */
class YouTubeLiveApi(
    private val client: OkHttpClient = defaultClient(),
    baseUrl: String = DEFAULT_BASE_URL,
    private val nowIsoProvider: () -> String = {
        Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
    }
) {
    private val normalizedBaseUrl = baseUrl.trimEnd('/')

    companion object {
        const val YOUTUBE_SCOPE = "https://www.googleapis.com/auth/youtube"
        const val DEFAULT_BASE_URL = "https://www.googleapis.com/youtube/v3"
        const val DEFAULT_STREAM_TITLE = "Baba TTS"
        const val DEFAULT_BROADCAST_TITLE = "Baba TTS Live"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val EMPTY_BODY = ByteArray(0).toRequestBody(null)

        fun defaultClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }

    @Throws(YouTubeApiException::class)
    fun fetchOwnChannel(accessToken: String): YouTubeChannelInfo {
        val url = "$normalizedBaseUrl/channels".toHttpUrl().newBuilder()
            .addQueryParameter("part", "snippet")
            .addQueryParameter("mine", "true")
            .build()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        val json = executeJson(request)
        val items = json.optJSONArray("items")
        if (items == null || items.length() == 0) {
            throw YouTubeApiException(
                reason = YouTubeErrorReason.NOT_FOUND,
                httpCode = 200,
                apiReason = "channelNotFound",
                message = "No YouTube channel found for this Google account. Create a channel on YouTube first."
            )
        }
        val first = items.getJSONObject(0)
        val id = first.optString("id", "").trim()
        val title = first.optJSONObject("snippet")?.optString("title", "")?.trim().orEmpty()
        if (id.isEmpty()) {
            throw YouTubeApiException(
                reason = YouTubeErrorReason.API_ERROR,
                httpCode = 200,
                message = "YouTube returned an invalid channel response."
            )
        }
        return YouTubeChannelInfo(
            id = id,
            title = title.ifEmpty { id }
        )
    }

    @Throws(YouTubeApiException::class)
    fun getLiveStream(accessToken: String, streamId: String): YouTubeLiveStream? {
        val cleanId = streamId.trim()
        if (cleanId.isEmpty()) return null

        val url = "$normalizedBaseUrl/liveStreams".toHttpUrl().newBuilder()
            .addQueryParameter("part", "snippet,cdn")
            .addQueryParameter("id", cleanId)
            .build()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        val json = try {
            executeJson(request)
        } catch (e: YouTubeApiException) {
            if (e.reason == YouTubeErrorReason.NOT_FOUND) return null
            throw e
        }

        val items = json.optJSONArray("items") ?: return null
        if (items.length() == 0) return null
        return parseLiveStreamOrNull(items.getJSONObject(0))
    }

    @Throws(YouTubeApiException::class)
    fun insertLiveStream(
        accessToken: String,
        title: String = DEFAULT_STREAM_TITLE
    ): YouTubeLiveStream {
        val url = "$normalizedBaseUrl/liveStreams".toHttpUrl().newBuilder()
            .addQueryParameter("part", "snippet,cdn")
            .build()

        val payload = JSONObject().apply {
            put("snippet", JSONObject().apply {
                put("title", title.trim().ifEmpty { DEFAULT_STREAM_TITLE })
            })
            put("cdn", JSONObject().apply {
                put("ingestionType", "rtmp")
                put("resolution", "variable")
                put("frameRate", "variable")
            })
        }

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val json = executeJson(request)
        return parseLiveStreamOrNull(json)
            ?: throw YouTubeApiException(
                reason = YouTubeErrorReason.API_ERROR,
                httpCode = 200,
                message = "YouTube returned a live stream without an RTMPS ingestion URL."
            )
    }

    @Throws(YouTubeApiException::class)
    fun getOrCreateLiveStream(
        accessToken: String,
        existingStreamId: String?
    ): Pair<YouTubeLiveStream, Boolean> {
        if (!existingStreamId.isNullOrBlank()) {
            val existing = getLiveStream(accessToken, existingStreamId)
            if (existing != null) {
                return existing to false
            }
        }
        return insertLiveStream(accessToken) to true
    }

    @Throws(YouTubeApiException::class)
    fun insertBroadcast(
        accessToken: String,
        title: String,
        privacyStatus: BroadcastPrivacy,
        scheduledStartTime: String = nowIsoProvider()
    ): YouTubeBroadcast {
        val cleanTitle = title.trim().ifEmpty { DEFAULT_BROADCAST_TITLE }
        val url = "$normalizedBaseUrl/liveBroadcasts".toHttpUrl().newBuilder()
            .addQueryParameter("part", "snippet,status,contentDetails")
            .build()

        val payload = JSONObject().apply {
            put("snippet", JSONObject().apply {
                put("title", cleanTitle)
                put("scheduledStartTime", scheduledStartTime)
            })
            put("status", JSONObject().apply {
                put("privacyStatus", privacyStatus.apiValue)
                put("selfDeclaredMadeForKids", false)
            })
            put("contentDetails", JSONObject().apply {
                put("latencyPreference", "ultraLow")
                put("enableAutoStart", true)
                put("enableAutoStop", true)
            })
        }

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val json = executeJson(request)
        val id = json.optString("id", "").trim()
        if (id.isEmpty()) {
            throw YouTubeApiException(
                reason = YouTubeErrorReason.API_ERROR,
                httpCode = 200,
                message = "YouTube did not return a broadcast ID."
            )
        }
        return YouTubeBroadcast(id = id, title = cleanTitle)
    }

    @Throws(YouTubeApiException::class)
    fun bindBroadcast(accessToken: String, broadcastId: String, streamId: String) {
        val url = "$normalizedBaseUrl/liveBroadcasts/bind".toHttpUrl().newBuilder()
            .addQueryParameter("id", broadcastId)
            .addQueryParameter("part", "id,contentDetails")
            .addQueryParameter("streamId", streamId)
            .build()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .post(EMPTY_BODY)
            .build()

        executeJson(request)
    }

    @Throws(YouTubeApiException::class)
    fun transitionBroadcast(
        accessToken: String,
        broadcastId: String,
        broadcastStatus: String = "complete"
    ) {
        val url = "$normalizedBaseUrl/liveBroadcasts/transition".toHttpUrl().newBuilder()
            .addQueryParameter("broadcastStatus", broadcastStatus)
            .addQueryParameter("id", broadcastId)
            .addQueryParameter("part", "id,status")
            .build()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .post(EMPTY_BODY)
            .build()

        executeJson(request)
    }

    /** Deletes a broadcast that was created but never streamed to (e.g. screen share cancelled). */
    @Throws(YouTubeApiException::class)
    fun deleteBroadcast(accessToken: String, broadcastId: String) {
        val url = "$normalizedBaseUrl/liveBroadcasts".toHttpUrl().newBuilder()
            .addQueryParameter("id", broadcastId)
            .build()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .delete()
            .build()

        executeJson(request)
    }

    /**
     * Executes [block] with the current token, silently re-authorizing once on HTTP 401
     * and retrying.
     */
    @Throws(YouTubeApiException::class)
    fun <T> executeWithAuthRetry(
        initialToken: String,
        refreshTokenSilently: (failedToken: String) -> String?,
        block: (token: String) -> T
    ): Pair<T, String> {
        return try {
            block(initialToken) to initialToken
        } catch (e: YouTubeApiException) {
            if (e.reason != YouTubeErrorReason.UNAUTHORIZED) throw e
            val refreshed = refreshTokenSilently(initialToken)
            if (refreshed.isNullOrBlank()) {
                throw YouTubeApiException(
                    reason = YouTubeErrorReason.UNAUTHORIZED,
                    httpCode = 401,
                    apiReason = e.apiReason,
                    message = "YouTube authorization expired. Please sign in again.",
                    cause = e
                )
            }
            block(refreshed) to refreshed
        }
    }

    /**
     * Reuses or creates the persistent liveStream, creates a new broadcast, and binds them.
     * Any step receiving HTTP 401 triggers a single silent re-authorization and retry.
     */
    @Throws(YouTubeApiException::class)
    fun prepareLiveBroadcast(
        initialToken: String,
        refreshTokenSilently: (failedToken: String) -> String?,
        existingStreamId: String?,
        title: String,
        privacyStatus: BroadcastPrivacy,
        onStreamCreated: ((String) -> Unit)? = null
    ): PreparedLiveBroadcast {
        var currentToken = initialToken
        var refetchedOnce = false

        fun <T> callWithRetry(step: (String) -> T): T {
            return try {
                step(currentToken)
            } catch (e: YouTubeApiException) {
                if (e.reason != YouTubeErrorReason.UNAUTHORIZED || refetchedOnce) throw e
                refetchedOnce = true
                val refreshed = refreshTokenSilently(currentToken)
                if (refreshed.isNullOrBlank()) {
                    throw YouTubeApiException(
                        reason = YouTubeErrorReason.UNAUTHORIZED,
                        httpCode = 401,
                        apiReason = e.apiReason,
                        message = "YouTube authorization expired. Please sign in again.",
                        cause = e
                    )
                }
                currentToken = refreshed
                step(currentToken)
            }
        }

        val (stream, createdNewStream) = callWithRetry { token ->
            getOrCreateLiveStream(token, existingStreamId)
        }
        if (createdNewStream) {
            onStreamCreated?.invoke(stream.id)
        }

        val broadcast = callWithRetry { token ->
            insertBroadcast(token, title, privacyStatus)
        }

        try {
            callWithRetry { token ->
                bindBroadcast(token, broadcast.id, stream.id)
            }
        } catch (e: YouTubeApiException) {
            // Don't leave an unbound "upcoming" broadcast on the channel.
            try {
                deleteBroadcast(currentToken, broadcast.id)
            } catch (_: YouTubeApiException) {
            }
            throw e
        }

        return PreparedLiveBroadcast(
            streamId = stream.id,
            broadcastId = broadcast.id,
            rtmpsUrl = stream.rtmpsUrl,
            createdNewStream = createdNewStream
        )
    }

    private fun parseLiveStreamOrNull(item: JSONObject): YouTubeLiveStream? {
        val id = item.optString("id", "").trim()
        val ingestionInfo = item.optJSONObject("cdn")?.optJSONObject("ingestionInfo")
        val rtmpsAddress = ingestionInfo?.optString("rtmpsIngestionAddress", "")?.trim().orEmpty()
        val streamName = ingestionInfo?.optString("streamName", "")?.trim().orEmpty()
        if (id.isEmpty() || rtmpsAddress.isEmpty() || streamName.isEmpty()) {
            return null
        }
        return YouTubeLiveStream(
            id = id,
            rtmpsUrl = "${rtmpsAddress.trimEnd('/')}/$streamName"
        )
    }

    private fun executeJson(request: Request): JSONObject {
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw mapHttpError(response.code, body)
                }
                if (body.isBlank()) return JSONObject()
                return try {
                    JSONObject(body)
                } catch (e: JSONException) {
                    throw YouTubeApiException(
                        reason = YouTubeErrorReason.API_ERROR,
                        httpCode = response.code,
                        message = "Invalid JSON response from YouTube.",
                        cause = e
                    )
                }
            }
        } catch (e: YouTubeApiException) {
            throw e
        } catch (e: IOException) {
            throw YouTubeApiException(
                reason = YouTubeErrorReason.NETWORK,
                message = "Network error communicating with YouTube. Check your connection and try again.",
                cause = e
            )
        }
    }

    private fun mapHttpError(httpCode: Int, body: String): YouTubeApiException {
        var apiMessage: String? = null
        val reasons = mutableListOf<String>()

        if (body.isNotBlank()) {
            try {
                val root = JSONObject(body)
                val errorObj = root.optJSONObject("error")
                if (errorObj != null) {
                    apiMessage = errorObj.optString("message", "").trim().ifEmpty { null }
                    val errorsArray: JSONArray? = errorObj.optJSONArray("errors")
                    if (errorsArray != null) {
                        for (i in 0 until errorsArray.length()) {
                            val r = errorsArray.optJSONObject(i)?.optString("reason", "")?.trim()
                            if (!r.isNullOrEmpty()) reasons.add(r)
                        }
                    }
                }
            } catch (_: JSONException) {
                // Non-JSON error body
            }
        }

        val primaryReason = reasons.firstOrNull()
        val msgLower = apiMessage.orEmpty().lowercase()

        return when {
            httpCode == 401 || primaryReason in setOf("authError", "invalidCredentials") -> {
                YouTubeApiException(
                    reason = YouTubeErrorReason.UNAUTHORIZED,
                    httpCode = httpCode,
                    apiReason = primaryReason,
                    message = "YouTube authorization expired. Please sign in again."
                )
            }
            reasons.any {
                it in setOf("quotaExceeded", "dailyLimitExceeded", "rateLimitExceeded", "userRateLimitExceeded")
            } -> {
                YouTubeApiException(
                    reason = YouTubeErrorReason.QUOTA_EXCEEDED,
                    httpCode = httpCode,
                    apiReason = primaryReason,
                    message = "YouTube API daily quota exceeded. Try again tomorrow or paste a stream key instead."
                )
            }
            reasons.any { it == "liveStreamingNotEnabled" } ||
                msgLower.contains("not enabled for live streaming") -> {
                YouTubeApiException(
                    reason = YouTubeErrorReason.LIVE_STREAMING_NOT_ENABLED,
                    httpCode = httpCode,
                    apiReason = primaryReason ?: "liveStreamingNotEnabled",
                    message = "Live streaming isn't enabled on this YouTube channel. Enable it in YouTube Studio (first-time activation takes up to 24 hours)."
                )
            }
            // Only real permission problems; other 403s (e.g. accessNotConfigured when the API isn't
            // enabled in Cloud Console) fall through so YouTube's own message is shown.
            reasons.any { it == "insufficientPermissions" } ||
                (httpCode == 403 && (reasons.isEmpty() || reasons.all { it == "forbidden" })) -> {
                YouTubeApiException(
                    reason = YouTubeErrorReason.INSUFFICIENT_PERMISSIONS,
                    httpCode = httpCode,
                    apiReason = primaryReason,
                    message = "Missing YouTube permissions. Sign out and sign in again to allow YouTube access."
                )
            }
            httpCode == 404 ||
                reasons.any { it in setOf("liveStreamNotFound", "liveBroadcastNotFound", "channelNotFound", "notFound") } -> {
                YouTubeApiException(
                    reason = YouTubeErrorReason.NOT_FOUND,
                    httpCode = httpCode,
                    apiReason = primaryReason,
                    message = apiMessage ?: "Requested YouTube resource was not found."
                )
            }
            else -> {
                val detail = apiMessage ?: primaryReason ?: "HTTP $httpCode"
                YouTubeApiException(
                    reason = YouTubeErrorReason.API_ERROR,
                    httpCode = httpCode,
                    apiReason = primaryReason,
                    message = "YouTube API error ($httpCode): $detail"
                )
            }
        }
    }
}
