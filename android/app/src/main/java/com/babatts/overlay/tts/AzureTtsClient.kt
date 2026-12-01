package com.babatts.overlay.tts

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.util.Log
import com.babatts.overlay.model.WordBoundary
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class AzureSynthesisResult(
    val audioFile: File,
    val wordBoundaries: List<WordBoundary>
)

/**
 * Azure Speech TTS Client supporting real-time Word Boundary event extraction
 * via the Azure Cognitive Services WebSocket & REST API.
 */
class AzureTtsClient(
    private val context: Context,
    key: String = DEFAULT_KEY,
    region: String = DEFAULT_REGION,
    @Volatile var defaultVoice: String = DEFAULT_VOICE
) {

    /** Changing the key or region clears the failure backoff so a corrected key works at once. */
    @Volatile
    var key: String = key
        set(value) {
            val changed = value != field
            field = value
            if (changed) clearBackoff()
        }

    @Volatile
    var region: String = region
        set(value) {
            val changed = value != field
            field = value
            if (changed) clearBackoff()
        }

    companion object {
        private const val WS_BACKOFF_MS = 60_000L
        private const val REST_BACKOFF_MS = 20_000L

        /**
         * REST failures that hit every message (bad key, quota, outage). A 400/404 from one
         * message's voice or text must not switch Azure off for the others.
         */
        internal fun isGlobalRestFailure(code: Int): Boolean =
            code == 401 || code == 403 || code == 429 || code >= 500

        const val TAG = "AzureTtsClient"
        const val DEFAULT_KEY = ""
        const val DEFAULT_REGION = "centralindia"
        const val DEFAULT_VOICE = "hi-IN-MadhurNeural"

        val DEFAULT_VOICE_POOL: List<String> = listOf(
            "hi-IN-MadhurNeural",
            "hi-IN-AnanyaNeural",
            "hi-IN-SwaraNeural",
            "en-IN-PrabhatNeural",
            "en-IN-NeerjaNeural"
        )

        private val PATH_AUDIO_METADATA_REGEX = Regex("(?im)^Path:\\s*audio\\.metadata\\s*$")
        private val PATH_TURN_END_REGEX = Regex("(?im)^Path:\\s*turn\\.end\\s*$")
        private val VOICE_LOCALE_REGEX = Regex("^([a-z]{2,3}-[A-Z]{2})")
        private val tempFileCounter = AtomicLong(0L)

        internal fun sanitizeXmlChars(value: String): String {
            if (value.isEmpty()) return value
            val sb = StringBuilder(value.length)
            var i = 0
            while (i < value.length) {
                val ch = value[i]
                if (Character.isHighSurrogate(ch)) {
                    if (i + 1 < value.length && Character.isLowSurrogate(value[i + 1])) {
                        sb.append(ch).append(value[i + 1])
                        i += 2
                        continue
                    }
                    // Skip unpaired high surrogate
                    i++
                    continue
                }
                if (Character.isLowSurrogate(ch)) {
                    // Skip unpaired low surrogate
                    i++
                    continue
                }
                val code = ch.code
                val validXmlChar = code == 0x9 || code == 0xA || code == 0xD || (code >= 0x20 && code != 0xFFFE && code != 0xFFFF)
                if (validXmlChar) {
                    sb.append(ch)
                }
                i++
            }
            return sb.toString()
        }

        internal fun escapeXml(value: String): String {
            return sanitizeXmlChars(value)
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")
        }

        internal fun sanitizeVoiceList(voices: Iterable<String>): List<String> {
            return voices
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals("default", ignoreCase = true) }
                .distinct()
        }

        internal fun parseVoicePool(raw: String?): List<String> {
            if (raw == null) return DEFAULT_VOICE_POOL
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed == "[]") return emptyList()
            if (trimmed.startsWith("[")) {
                return try {
                    val arr = org.json.JSONArray(trimmed)
                    val list = ArrayList<String>(arr.length())
                    for (i in 0 until arr.length()) {
                        list.add(arr.optString(i, ""))
                    }
                    sanitizeVoiceList(list)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            return sanitizeVoiceList(trimmed.split(","))
        }

        internal fun serializeVoicePool(voices: Iterable<String>): String {
            return sanitizeVoiceList(voices).joinToString(",")
        }

        internal fun extractHeaderBlock(frameText: String): String {
            val sepIndex = frameText.indexOf("\r\n\r\n")
            return if (sepIndex >= 0) frameText.substring(0, sepIndex) else frameText
        }

        internal fun isAudioMetadataFrame(frameText: String): Boolean {
            return PATH_AUDIO_METADATA_REGEX.containsMatchIn(extractHeaderBlock(frameText))
        }

        internal fun isTurnEndFrame(frameText: String): Boolean {
            return PATH_TURN_END_REGEX.containsMatchIn(extractHeaderBlock(frameText))
        }

        internal fun extractSsmlLocale(voice: String): String {
            return VOICE_LOCALE_REGEX.find(voice.trim())?.groupValues?.get(1) ?: "en-US"
        }

        internal fun generateProportionalBoundaries(text: String, totalDurationMs: Long): List<WordBoundary> {
            val matches = Regex("\\S+").findAll(text).toList()
            if (matches.isEmpty()) return emptyList()

            val leadInMs = (totalDurationMs / 20L).coerceIn(0L, 60L).coerceAtMost(totalDurationMs / 3L)
            val tailOutMs = (totalDurationMs / 20L).coerceIn(0L, 60L).coerceAtMost(totalDurationMs / 3L)
            val speechDuration = (totalDurationMs - leadInMs - tailOutMs).coerceAtLeast(1L)

            // Allocate weights with a small per-word floor (+1) so short words aren't starved,
            // and derive offsets from cumulative weights to eliminate per-word drift.
            val weights = matches.map { it.value.length.coerceAtLeast(1) + 1 }
            val totalWeight = weights.sum().coerceAtLeast(1)

            val boundaries = ArrayList<WordBoundary>(matches.size)
            var cumulativeWeight = 0
            for (i in matches.indices) {
                val match = matches[i]
                val startMs = leadInMs + (speechDuration * cumulativeWeight) / totalWeight
                cumulativeWeight += weights[i]
                val endMs = leadInMs + (speechDuration * cumulativeWeight) / totalWeight
                boundaries.add(
                    WordBoundary(
                        text = match.value,
                        offsetMs = startMs,
                        durationMs = (endMs - startMs).coerceAtLeast(1L),
                        textOffset = match.range.first
                    )
                )
            }
            return boundaries
        }
    }

    @Volatile
    private var wsBackoffUntilMs = 0L
    @Volatile
    private var restBackoffUntilMs = 0L

    private fun clearBackoff() {
        wsBackoffUntilMs = 0L
        restBackoffUntilMs = 0L
    }

    /** Ignores failures from a request made with a key/region the user has since changed. */
    private fun startBackoff(k: String, r: String, websocket: Boolean) {
        if (k != key.trim() || r != region.trim()) return
        val now = SystemClock.elapsedRealtime()
        if (websocket) wsBackoffUntilMs = now + WS_BACKOFF_MS else restBackoffUntilMs = now + REST_BACKOFF_MS
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    /**
     * Synthesizes speech and returns the audio file with word boundary timestamps.
     * Tries WebSocket first; if unavailable, falls back to REST with proportional word pacing.
     */
    fun synthesize(text: String, voice: String = defaultVoice): AzureSynthesisResult? {
        val trimmedKey = key.trim()
        val trimmedRegion = region.trim()

        if (trimmedKey.isBlank() || trimmedRegion.isBlank()) {
            Log.e(TAG, "Azure key or region is blank")
            return null
        }

        // Circuit breaker: after a failure, skip the slow path for a while instead of making every
        // message wait out the same timeouts again.
        val now = SystemClock.elapsedRealtime()
        if (now < restBackoffUntilMs) {
            Log.d(TAG, "Azure backing off after recent failure; using System TTS")
            return null
        }

        // 1. Try WebSocket synthesis
        if (now >= wsBackoffUntilMs) try {
            val wsResult = synthesizeViaWebSocket(text, voice, trimmedKey, trimmedRegion)
            if (wsResult != null && wsResult.audioFile.length() > 0) {
                if (wsResult.wordBoundaries.isNotEmpty()) {
                    Log.i(TAG, "Azure WebSocket synthesis succeeded with ${wsResult.wordBoundaries.size} word boundaries")
                    return wsResult
                }
                // Reuse the already-synthesized WS audio with proportional boundaries instead of leaking it
                val durationMs = getAudioDurationMs(wsResult.audioFile)
                val fallbackBoundaries = generateProportionalBoundaries(text, durationMs)
                Log.i(TAG, "Azure WebSocket returned audio without WordBoundary events; using proportional fallback")
                return wsResult.copy(wordBoundaries = fallbackBoundaries)
            }
            wsResult?.audioFile?.delete()
        } catch (e: Exception) {
            Log.w(TAG, "Azure WebSocket exception: ${e.message}")
            startBackoff(trimmedKey, trimmedRegion, websocket = true)
        }

        // 2. Fallback to Azure REST synthesis
        try {
            Log.i(TAG, "Attempting Azure REST synthesis fallback...")
            val restResult = synthesizeViaRest(text, voice, trimmedKey, trimmedRegion)
            if (restResult != null && restResult.audioFile.length() > 0) {
                Log.i(TAG, "Azure REST synthesis succeeded (${restResult.audioFile.length()} bytes)")
                return restResult
            }
            restResult?.audioFile?.delete()
        } catch (e: Exception) {
            // Network error or timeout: affects every message.
            Log.e(TAG, "Azure REST synthesis error: ${e.message}")
            startBackoff(trimmedKey, trimmedRegion, websocket = false)
        }

        return null
    }

    private fun synthesizeViaWebSocket(text: String, voice: String, k: String, r: String): AzureSynthesisResult? {
        val url = "wss://$r.tts.speech.microsoft.com/cognitiveservices/websocket/v1?Ocp-Apim-Subscription-Key=$k"
        val request = Request.Builder()
            .url(url)
            .build()

        val stateLock = Any()
        val audioStream = ByteArrayOutputStream()
        val wordBoundaries = mutableListOf<WordBoundary>()
        val latch = CountDownLatch(1)
        val hasError = AtomicBoolean(false)
        val serverAborted = AtomicBoolean(false)
        val requestId = UUID.randomUUID().toString().replace("-", "").uppercase()
        val timestamp = getIsoTimestamp()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val configJson = JSONObject().apply {
                    put("context", JSONObject().apply {
                        put("system", JSONObject().apply {
                            put("name", "SpeechSDK")
                            put("version", "1.30.0")
                            put("build", "JavaScript")
                            put("lang", "JavaScript")
                        })
                    })
                }
                val configMsg = "Path: speech.config\r\nX-RequestId: $requestId\r\nX-Timestamp: $timestamp\r\nContent-Type: application/json\r\n\r\n$configJson"
                webSocket.send(configMsg)

                val synthJson = JSONObject().apply {
                    put("synthesis", JSONObject().apply {
                        put("audio", JSONObject().apply {
                            put("metadataOptions", JSONObject().apply {
                                put("sentenceBoundaryEnabled", "false")
                                put("wordBoundaryEnabled", "true")
                            })
                            put("outputFormat", "audio-16khz-32kbitrate-mono-mp3")
                        })
                    })
                }
                val synthMsg = "Path: synthesis.context\r\nX-RequestId: $requestId\r\nX-Timestamp: $timestamp\r\nContent-Type: application/json\r\n\r\n$synthJson"
                webSocket.send(synthMsg)

                val ssml = buildSsml(text, voice)
                val ssmlMsg = "Path: ssml\r\nX-RequestId: $requestId\r\nX-Timestamp: $timestamp\r\nContent-Type: application/ssml+xml\r\n\r\n$ssml"
                webSocket.send(ssmlMsg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (isAudioMetadataFrame(text)) {
                    val split = text.split("\r\n\r\n", limit = 2)
                    if (split.size >= 2) {
                        try {
                            val json = JSONObject(split[1])
                            val metadataArray = json.optJSONArray("Metadata")
                            if (metadataArray != null) {
                                synchronized(stateLock) {
                                    for (i in 0 until metadataArray.length()) {
                                        val item = metadataArray.getJSONObject(i)
                                        if (item.optString("Type") == "WordBoundary") {
                                            val data = item.getJSONObject("Data")
                                            val offsetTicks = data.optLong("Offset", 0L)
                                            val durationTicks = data.optLong("Duration", 0L)
                                            val wordText = data.optJSONObject("text")?.optString("Text") ?: ""
                                            val textOffset = when {
                                                data.has("textOffset") -> data.optInt("textOffset", 0)
                                                data.has("TextOffset") -> data.optInt("TextOffset", 0)
                                                else -> 0
                                            }

                                            val offsetMs = offsetTicks / 10000L
                                            val durationMs = durationTicks / 10000L

                                            if (wordText.isNotBlank()) {
                                                wordBoundaries.add(
                                                    WordBoundary(
                                                        text = wordText,
                                                        offsetMs = offsetMs,
                                                        durationMs = durationMs,
                                                        textOffset = textOffset
                                                    )
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Error parsing WordBoundary metadata: ${e.message}")
                        }
                    }
                } else if (isTurnEndFrame(text)) {
                    webSocket.close(1000, "Done")
                    latch.countDown()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val data = bytes.toByteArray()
                if (data.size >= 2) {
                    val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                    val audioStart = 2 + headerLen
                    if (data.size > audioStart) {
                        synchronized(stateLock) {
                            audioStream.write(data, audioStart, data.size - audioStart)
                        }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WebSocket failure: ${t.message}")
                hasError.set(true)
                latch.countDown()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // Azure closes the socket on a per-message problem (e.g. unsupported voice).
                // Finish now instead of waiting out the latch; not a connection failure.
                if (code != 1000) {
                    // Any audio received so far is cut off; don't play a truncated clip.
                    Log.w(TAG, "WebSocket closed by server: $code $reason")
                    serverAborted.set(true)
                }
                webSocket.close(1000, null)
                latch.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                latch.countDown()
            }
        }

        val ws = httpClient.newWebSocket(request, listener)
        val success = try {
            latch.await(12, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        val audioBytes: ByteArray
        val boundariesCopy: List<WordBoundary>
        synchronized(stateLock) {
            audioBytes = audioStream.toByteArray()
            boundariesCopy = wordBoundaries.toList()
        }

        if (!success || hasError.get() || serverAborted.get() || audioBytes.isEmpty()) {
            // Connection failure or timeout: skip WebSocket for a while. A turn that just
            // returned no audio (e.g. a bad voice name) only affects this message.
            if (!success || hasError.get()) {
                startBackoff(k, r, websocket = true)
            }
            ws.cancel()
            return null
        }

        val cacheFile = File(
            context.cacheDir,
            "azure_tts_${System.currentTimeMillis()}_${tempFileCounter.incrementAndGet()}.mp3"
        )
        FileOutputStream(cacheFile).use { it.write(audioBytes) }

        return AzureSynthesisResult(cacheFile, boundariesCopy)
    }

    private fun synthesizeViaRest(text: String, voice: String, k: String, r: String): AzureSynthesisResult? {
        val url = "https://$r.tts.speech.microsoft.com/cognitiveservices/v1"
        val ssml = buildSsml(text, voice)
        val requestBody = ssml.toRequestBody("application/ssml+xml".toMediaType())

        val request = Request.Builder()
            .url(url)
            .addHeader("Ocp-Apim-Subscription-Key", k)
            .addHeader("Content-Type", "application/ssml+xml")
            .addHeader("X-Microsoft-OutputFormat", "audio-16khz-32kbitrate-mono-mp3")
            .addHeader("User-Agent", "BabaTTSAndroid")
            .post(requestBody)
            .build()

        val bodyBytes = httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Log.e(TAG, "Azure REST error code: ${response.code}")
                if (isGlobalRestFailure(response.code)) {
                    startBackoff(k, r, websocket = false)
                }
                return null
            }
            response.body?.bytes() ?: return null
        }

        val cacheFile = File(
            context.cacheDir,
            "azure_rest_${System.currentTimeMillis()}_${tempFileCounter.incrementAndGet()}.mp3"
        )
        FileOutputStream(cacheFile).use { it.write(bodyBytes) }

        val durationMs = getAudioDurationMs(cacheFile)
        val wordBoundaries = generateProportionalBoundaries(text, durationMs)

        return AzureSynthesisResult(cacheFile, wordBoundaries)
    }

    internal fun buildSsml(text: String, voice: String): String {
        val safeVoice = voice.trim().ifEmpty { DEFAULT_VOICE }
        val lang = escapeXml(extractSsmlLocale(safeVoice))
        val escapedVoice = escapeXml(safeVoice)
        val cleanText = escapeXml(text)
        return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='$lang'><voice name='$escapedVoice'>$cleanText</voice></speak>"
    }

    private fun getAudioDurationMs(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val durationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            durationStr?.toLongOrNull() ?: 2500L
        } catch (e: Exception) {
            2500L
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun getIsoTimestamp(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }
}
