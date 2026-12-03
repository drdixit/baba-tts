package com.babatts.overlay.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.babatts.overlay.capture.CaptureConfig
import com.babatts.overlay.capture.TtsSpeakingState
import com.babatts.overlay.capture.TtsStreamAudioBus
import com.babatts.overlay.model.ChatMessage
import com.babatts.overlay.model.WordBoundary
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Dual-Engine Speech Controller supporting Azure Neural TTS with real-time Word Boundary highlighting
 * and local Android TextToSpeech offline fallback.
 * Configured with ALLOW_CAPTURE_BY_ALL for Streamlabs Mobile broadcast capture.
 */
class BabaSpeechEngine(
    private val context: Context,
    private val listener: SpeechEventListener
) : TextToSpeech.OnInitListener {

    interface SpeechEventListener {
        fun onSpeechStarted(message: ChatMessage, wordBoundaries: List<WordBoundary>)
        fun onWordHighlighted(message: ChatMessage, activeWordIndex: Int, wordBoundaries: List<WordBoundary>)
        fun onSpeechCompleted(message: ChatMessage)
        fun onQueueEmpty()
        fun onStateChanged(isMuted: Boolean, bannedCount: Int)
    }

    internal data class SystemTtsVoiceCandidate(
        val name: String,
        val language: String,
        val country: String,
        val isNetworkConnectionRequired: Boolean,
        val isInstalled: Boolean
    )

    companion object {
        const val TAG = "BabaSpeechEngine"
        const val ENGINE_AZURE = "azure"
        const val ENGINE_SYSTEM = "system"
        const val SYSTEM_LANG_HINGLISH = "hinglish"
        const val SYSTEM_LANG_EN_IN = "en_in"
        const val SYSTEM_LANG_HI_IN = "hi_in"
        const val SYSTEM_LANG_EN_US = "en_us"

        internal val LOCALE_HI_IN: Locale = Locale.forLanguageTag("hi-IN")
        internal val LOCALE_EN_IN: Locale = Locale.forLanguageTag("en-IN")

        /** Oldest normal chat messages are dropped past this so TTS never falls minutes behind. */
        internal const val MAX_PENDING_MESSAGES = 25

        /** Extra time past the estimated length before a System TTS utterance counts as stuck. */
        private const val SYSTEM_TTS_WATCHDOG_GRACE_MS = 8_000L
        /** Minimum gap between rebinds of a System TTS engine that stopped responding. */
        private const val SYSTEM_TTS_REBIND_MIN_INTERVAL_MS = 30_000L

        /** Bounds for the word-highlight tracker: next tick at the next word, never faster/slower. */
        private const val TRACKER_MIN_DELAY_MS = 16L
        private const val TRACKER_MAX_DELAY_MS = 250L

        internal fun nextTrackerDelayMs(boundaries: List<WordBoundary>, activeIndex: Int, positionMs: Long): Long {
            val next = boundaries.getOrNull(activeIndex + 1) ?: return TRACKER_MAX_DELAY_MS
            return (next.offsetMs - positionMs).coerceIn(TRACKER_MIN_DELAY_MS, TRACKER_MAX_DELAY_MS)
        }

        /** setAllowedCapturePolicy is API 29+; older devices have no playback capture anyway. */
        internal fun speechAudioAttributes(allowCapture: Boolean = true): AudioAttributes {
            val builder = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setAllowedCapturePolicy(
                    if (allowCapture) AudioAttributes.ALLOW_CAPTURE_BY_ALL
                    else AudioAttributes.ALLOW_CAPTURE_BY_NONE
                )
            }
            return builder.build()
        }

        private const val SYNTH_UTTERANCE_PREFIX = "synth_file_"
        private const val SYSTEM_SYNTH_TIMEOUT_MS = 10_000L

        private const val PREF_BANNED_AUTHORS = "banned_authors"
        private const val PREF_BANNED_AUTHOR_IDS = "banned_author_ids"
        private val ASCII_WORD_REGEX = Regex("[a-z]+")

        private val STRONG_HINGLISH_KEYWORDS = setOf(
            "kya", "hai", "hain", "nahi", "nhi", "bhai", "bhaiya", "yaar",
            "karo", "kardo", "krdo", "karna", "karke", "kaise", "kaisa", "kaisi",
            "kaun", "kyu", "kyun", "kyon", "kyunki", "matlab", "abey", "acha",
            "accha", "achha", "mast", "badhiya", "badiya", "chalo", "ruko",
            "dekho", "bolo", "batao", "suno", "samjho", "namaste", "dhanyawad",
            "shukriya", "tum", "tumhara", "aap", "aapka", "mera", "meri", "mere",
            "tera", "teri", "tere", "yahan", "wahan", "kahan", "abhi", "lekin",
            "toh", "raha", "rahi", "rahe", "gaya", "gayi", "gaye", "hogaya",
            "hogayi", "khelo", "bakwas", "jhakaas", "bilkul", "bohot", "bahut"
        )

        private val HINGLISH_KEYWORDS = STRONG_HINGLISH_KEYWORDS + setOf(
            "kr", "abe", "arre", "dost", "behen", "sahi", "thoda", "zyada",
            "jyada", "ruk", "dekh", "samajh", "pagal", "dimaag", "maza",
            "mazaa", "paisa", "paise", "khana", "paani", "ghar", "duniya",
            "zindagi", "pyaar", "jai", "wala", "wali", "wale", "waala",
            "waali", "waale", "hamara", "apna", "apni", "apne", "kuch",
            "kuchh", "sab", "sabko", "idhar", "udhar", "kidhar", "kab",
            "kal", "parso", "aaj", "raat", "subah", "shaam", "pehle",
            "baad", "magar", "bhi", "tha", "thi", "diya", "liya", "kiya",
            "hoga", "hogi", "honge", "mila", "milega", "jao", "aao",
            "maro", "maaro", "bachao", "jeeto", "haaro", "khel", "khelte",
            "bhejo", "likho", "padho", "kadak", "scene"
        )

        internal fun containsDevanagari(text: String): Boolean {
            return text.any { it in '\u0900'..'\u097F' }
        }

        internal fun isHindiCapableAzureVoice(voice: String): Boolean {
            return voice.startsWith("hi-", ignoreCase = true) ||
                voice.contains("Multilingual", ignoreCase = true)
        }

        internal fun drawFromShuffleBag(
            eligibleItems: List<String>,
            shuffleBag: MutableList<String>,
            lastItem: String?,
            random: Random = Random.Default
        ): String {
            val distinctItems = eligibleItems.distinct()
            if (distinctItems.isEmpty()) return ""
            if (distinctItems.size == 1) return distinctItems[0]
            val eligibleSet = distinctItems.toSet()
            val nextIdx = shuffleBag.indexOfFirst { it in eligibleSet && it != lastItem }
            if (nextIdx >= 0) {
                return shuffleBag.removeAt(nextIdx)
            }
            shuffleBag.removeAll { it in eligibleSet }
            val fresh = distinctItems.shuffled(random).toMutableList()
            if (fresh.size > 1 && fresh[0] == lastItem) {
                fresh.add(fresh.removeAt(0))
            }
            val chosen = fresh.removeAt(0)
            shuffleBag.addAll(fresh)
            return chosen
        }

        internal fun pickNextAzureVoice(
            pool: List<String>,
            defaultVoice: String,
            randomEnabled: Boolean,
            utteranceText: String,
            shuffleBag: MutableList<String>,
            lastVoice: String?,
            random: Random = Random.Default
        ): String {
            val fallback = defaultVoice.trim()
                .takeIf { it.isNotEmpty() && !it.equals("default", ignoreCase = true) }
                ?: AzureTtsClient.DEFAULT_VOICE
            if (!randomEnabled) return fallback

            val cleanPool = AzureTtsClient.sanitizeVoiceList(pool)
            if (cleanPool.isEmpty()) return fallback
            if (cleanPool.size == 1) return cleanPool[0]

            val eligiblePool = if (containsDevanagari(utteranceText)) {
                val hindiOnly = cleanPool.filter { isHindiCapableAzureVoice(it) }
                if (hindiOnly.isNotEmpty()) hindiOnly else cleanPool
            } else {
                cleanPool
            }

            return drawFromShuffleBag(eligiblePool, shuffleBag, lastVoice, random)
        }

        internal fun chooseSystemTtsVoiceCandidate(
            candidates: List<SystemTtsVoiceCandidate>,
            targetLocale: Locale,
            randomEnabled: Boolean,
            shuffleBag: MutableList<String>,
            lastVoiceName: String?,
            random: Random = Random.Default
        ): SystemTtsVoiceCandidate? {
            if (!randomEnabled) return null
            val installedLangMatches = candidates.filter {
                it.isInstalled &&
                    it.name.isNotBlank() &&
                    it.language.equals(targetLocale.language, ignoreCase = true)
            }
            if (installedLangMatches.isEmpty()) return null

            val targetCountry = targetLocale.country
            val exactCountryMatches = if (targetCountry.isNotBlank()) {
                installedLangMatches.filter { it.country.equals(targetCountry, ignoreCase = true) }
            } else {
                emptyList()
            }
            val localePool = if (exactCountryMatches.isNotEmpty()) exactCountryMatches else installedLangMatches
            val localOnly = localePool.filter { !it.isNetworkConnectionRequired }
            val effectivePool = (if (localOnly.isNotEmpty()) localOnly else localePool).distinctBy { it.name }

            if (effectivePool.size == 1) return effectivePool[0]

            val chosenName = drawFromShuffleBag(
                eligibleItems = effectivePool.map { it.name },
                shuffleBag = shuffleBag,
                lastItem = lastVoiceName,
                random = random
            )
            return effectivePool.firstOrNull { it.name == chosenName } ?: effectivePool[0]
        }

        internal fun isHindiOrHinglishText(text: String): Boolean {
            if (text.any { it in '\u0900'..'\u097F' }) return true
            val words = ASCII_WORD_REGEX.findAll(text.lowercase(Locale.ROOT)).map { it.value }.toList()
            if (words.isEmpty()) return false
            var matches = 0
            for (word in words) {
                if (word in HINGLISH_KEYWORDS) {
                    matches++
                    if (word in STRONG_HINGLISH_KEYWORDS || matches >= 2) {
                        return true
                    }
                }
            }
            return false
        }

        internal fun chooseSystemTtsLocale(
            mode: String,
            utteranceText: String,
            hasHiIn: Boolean,
            hasEnIn: Boolean,
            hasEnUs: Boolean,
            defaultLocale: Locale = Locale.getDefault()
        ): Locale {
            return when (mode) {
                SYSTEM_LANG_HI_IN -> when {
                    hasHiIn -> LOCALE_HI_IN
                    hasEnIn -> LOCALE_EN_IN
                    hasEnUs -> Locale.US
                    else -> defaultLocale
                }
                SYSTEM_LANG_EN_IN -> when {
                    hasEnIn -> LOCALE_EN_IN
                    hasEnUs -> Locale.US
                    else -> defaultLocale
                }
                SYSTEM_LANG_EN_US -> if (hasEnUs) Locale.US else defaultLocale
                else -> {
                    val isHindi = isHindiOrHinglishText(utteranceText)
                    if (isHindi) {
                        when {
                            hasHiIn -> LOCALE_HI_IN
                            hasEnIn -> LOCALE_EN_IN
                            hasEnUs -> Locale.US
                            else -> defaultLocale
                        }
                    } else {
                        when {
                            hasEnIn -> LOCALE_EN_IN
                            hasEnUs -> Locale.US
                            else -> defaultLocale
                        }
                    }
                }
            }
        }

        /**
         * Returns the active word boundary index at [currentPosMs] without overlapping
         * onto the next word's onset.
         */
        internal fun findActiveBoundaryIndex(boundaries: List<WordBoundary>, currentPosMs: Long): Int {
            if (boundaries.isEmpty()) return -1
            return boundaries.indexOfLast { currentPosMs >= it.offsetMs }
        }

        /**
         * Maps a character offset from Android TextToSpeech.onRangeStart (which indexes into
         * the full spoken utterance "${author} says: ${text}") to the corresponding boundary index.
         */
        internal fun findBoundaryIndexForCharOffset(boundaries: List<WordBoundary>, charOffset: Int): Int {
            if (boundaries.isEmpty() || charOffset < 0) return -1
            return boundaries.indexOfLast { charOffset >= it.textOffset }
        }

        /**
         * Builds word boundaries with exact character offsets in [speechText] and proportional
         * fallback timestamps in case the device TTS engine does not emit onRangeStart.
         */
        internal fun buildSystemSpeechBoundaries(speechText: String): List<WordBoundary> {
            val wordCount = Regex("\\S+").findAll(speechText).count().coerceAtLeast(1)
            val estimatedDurationMs = (wordCount * 320L).coerceAtLeast(800L)
            return AzureTtsClient.generateProportionalBoundaries(speechText, estimatedDurationMs)
        }
    }

    @Volatile
    var activeEngine: String = ENGINE_AZURE

    @Volatile
    var systemLanguageMode: String = SYSTEM_LANG_HINGLISH

    @Volatile
    var randomVoicePerChat: Boolean = true
        private set

    private var azureVoicePool: List<String> = AzureTtsClient.DEFAULT_VOICE_POOL
    private val azureShuffleBag = mutableListOf<String>()
    private var lastAzureVoice: String? = null

    private val systemVoiceShuffleBag = mutableListOf<String>()
    private var lastSystemVoiceName: String? = null
    private var lastAppliedTtsVoiceName: String? = null

    @Volatile
    private var hasHiIn: Boolean = false
    @Volatile
    private var hasEnIn: Boolean = false
    @Volatile
    private var hasEnUs: Boolean = false
    private var lastAppliedTtsLocale: Locale? = null

    val azureClient = AzureTtsClient(context)
    private val bgExecutor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val queueLock = Any()
    private val speechGeneration = AtomicLong(0L)

    private var tts: TextToSpeech? = null

    @Volatile
    private var isSystemTtsInitialized = false
    /** True once onInit reported failure; until then messages wait instead of being dropped. */
    @Volatile
    private var systemTtsInitFailed = false
    /** Engine voices, read once in onInit; getVoices() is a large Binder call. */
    @Volatile
    private var cachedSystemVoices: List<Voice> = emptyList()
    @Volatile
    private var lastSystemTtsRebindMs = 0L
    /** Prepared Azure player posted to main but not yet taken; shutdown() releases it. */
    private val pendingPreparedPlayers = ConcurrentHashMap.newKeySet<Pair<MediaPlayer, File>>()
    private class PendingFileSynthesis(
        val latch: CountDownLatch,
        val file: File,
        val generation: Long,
        @Volatile var succeeded: Boolean = false
    )
    private val pendingSyntheses = ConcurrentHashMap<String, PendingFileSynthesis>()

    private class DirectPcmHandle(val generation: Long) {
        val cancelled = AtomicBoolean(false)
        val trackLock = Any()
        @Volatile
        var audioTrack: AudioTrack? = null
        @Volatile
        var useAudioTrack: Boolean = false
        @Volatile
        var playbackStartElapsedMs: Long = 0L
        @Volatile
        var feederThread: Thread? = null
    }

    @Volatile
    private var activeDirectHandle: DirectPcmHandle? = null
    @Volatile
    private var mediaPlayer: MediaPlayer? = null
    @Volatile
    private var currentAudioFile: File? = null
    @Volatile
    private var hasEmittedSpeechStarted = false

    private val priorityQueue = ConcurrentLinkedDeque<ChatMessage>()
    private val queue = ConcurrentLinkedDeque<ChatMessage>()
    private val bannedAuthors = ConcurrentHashMap.newKeySet<String>()
    private val bannedAuthorIds = ConcurrentHashMap.newKeySet<String>()
    private val prefs = context.applicationContext.getSharedPreferences("baba_overlay_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var isShutDown = false

    @Volatile
    var isMuted: Boolean = false
        private set

    @Volatile
    var currentSpeakingMessage: ChatMessage? = null
        private set

    @Volatile
    var lastSpokenMessage: ChatMessage? = null
        private set

    @Volatile
    private var currentWordBoundaries: List<WordBoundary> = emptyList()
    @Volatile
    private var lastHighlightedIndex = -1

    @Volatile
    private var systemTtsStartElapsedMs = 0L

    @Volatile
    private var systemRangeStartReceived = false

    // High-frequency word tracking runnable for Azure MediaPlayer & direct PCM AudioTrack playback
    private val wordTrackerRunnable = object : Runnable {
        override fun run() {
            val direct = activeDirectHandle
            val mp = mediaPlayer
            val msg = currentSpeakingMessage
            val boundaries = currentWordBoundaries
            if (msg != null && boundaries.isNotEmpty() && (direct != null || mp != null)) {
                val currentPos = if (direct != null && !direct.cancelled.get()) {
                    directPlaybackPositionMs(direct)
                } else if (mp != null) {
                    try {
                        if (mp.isPlaying) mp.currentPosition.toLong() else -1L
                    } catch (_: IllegalStateException) {
                        -1L
                    }
                } else {
                    -1L
                }
                var delayMs = 25L
                if (currentPos >= 0L) {
                    val activeIndex = findActiveBoundaryIndex(boundaries, currentPos)
                    if (activeIndex != lastHighlightedIndex && activeIndex in boundaries.indices) {
                        lastHighlightedIndex = activeIndex
                        listener.onWordHighlighted(msg, activeIndex, boundaries)
                    }
                    // Wake at the next word instead of polling the player 40 times a second.
                    delayMs = nextTrackerDelayMs(boundaries, activeIndex, currentPos)
                }
                if ((direct != null && activeDirectHandle === direct && !direct.cancelled.get()) ||
                    (direct == null && mediaPlayer === mp)
                ) {
                    mainHandler.postDelayed(this, delayMs)
                }
            }
        }
    }

    private fun directPlaybackPositionMs(handle: DirectPcmHandle): Long {
        synchronized(handle.trackLock) {
            val track = handle.audioTrack
            if (handle.useAudioTrack && track != null) {
                try {
                    if (track.state == AudioTrack.STATE_INITIALIZED &&
                        track.playState == AudioTrack.PLAYSTATE_PLAYING
                    ) {
                        val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        return (head * 1000L) / CaptureConfig.AUDIO_SAMPLE_RATE
                    }
                } catch (_: IllegalStateException) {
                }
            }
        }
        val start = handle.playbackStartElapsedMs
        return if (start > 0L) (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L) else -1L
    }

    // Fallback pacing runnable for System TTS engines that do not emit onRangeStart
    private val systemFallbackTrackerRunnable = object : Runnable {
        override fun run() {
            val msg = currentSpeakingMessage
            val boundaries = currentWordBoundaries
            if (msg != null && !systemRangeStartReceived && boundaries.isNotEmpty()) {
                val elapsedMs = (SystemClock.elapsedRealtime() - systemTtsStartElapsedMs).coerceAtLeast(0L)
                val activeIndex = findActiveBoundaryIndex(boundaries, elapsedMs)
                if (activeIndex != lastHighlightedIndex && activeIndex in boundaries.indices) {
                    lastHighlightedIndex = activeIndex
                    listener.onWordHighlighted(msg, activeIndex, boundaries)
                }
                // Stop once the last word is lit; otherwise wake at the next word.
                if (activeIndex < boundaries.lastIndex) {
                    mainHandler.postDelayed(this, nextTrackerDelayMs(boundaries, activeIndex, elapsedMs))
                }
            }
        }
    }

    init {
        prefs.getStringSet(PREF_BANNED_AUTHORS, null)?.forEach {
            // Older builds stored names with YouTube's leading "@".
            val name = ChatMessage.normalizeAuthor(it).lowercase(Locale.ROOT)
            if (name.isNotEmpty()) bannedAuthors.add(name)
        }
        prefs.getStringSet(PREF_BANNED_AUTHOR_IDS, null)?.forEach {
            if (it.isNotBlank()) bannedAuthorIds.add(it)
        }
        tts = TextToSpeech(context.applicationContext, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.let { engine ->
                TtsSpeakingState.defaultTtsEnginePackage = runCatching { engine.defaultEngine }.getOrNull()
                hasHiIn = isLocaleSupported(engine, LOCALE_HI_IN)
                hasEnIn = isLocaleSupported(engine, LOCALE_EN_IN)
                hasEnUs = isLocaleSupported(engine, Locale.US)

                val initialLocale = chooseSystemTtsLocale(
                    mode = systemLanguageMode,
                    utteranceText = "",
                    hasHiIn = hasHiIn,
                    hasEnIn = hasEnIn,
                    hasEnUs = hasEnUs
                )
                val result = engine.setLanguage(initialLocale)
                val appliedLocale = if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    val fallback = Locale.getDefault()
                    engine.language = fallback
                    fallback
                } else {
                    initialLocale
                }

                engine.setAudioAttributes(speechAudioAttributes())
                cachedSystemVoices = try {
                    engine.voices?.toList().orEmpty()
                } catch (_: Exception) {
                    emptyList()
                }

                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId?.startsWith(SYNTH_UTTERANCE_PREFIX) == true) return
                        mainHandler.post {
                            val msg = currentSpeakingMessage ?: return@post
                            if (utteranceId != null && utteranceId != msg.id) return@post
                            systemTtsStartElapsedMs = SystemClock.elapsedRealtime()
                            systemRangeStartReceived = false
                            hasEmittedSpeechStarted = true
                            listener.onSpeechStarted(msg, currentWordBoundaries)
                            mainHandler.removeCallbacks(systemFallbackTrackerRunnable)
                            mainHandler.postDelayed(systemFallbackTrackerRunnable, 40)
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId?.startsWith(SYNTH_UTTERANCE_PREFIX) == true) {
                            pendingSyntheses.remove(utteranceId)?.let { req ->
                                req.succeeded = true
                                req.latch.countDown()
                            }
                            return
                        }
                        mainHandler.post {
                            val msg = currentSpeakingMessage ?: return@post
                            if (utteranceId != null && utteranceId != msg.id) return@post
                            handleSpeechDone()
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId?.startsWith(SYNTH_UTTERANCE_PREFIX) == true) {
                            pendingSyntheses.remove(utteranceId)?.let { req ->
                                req.succeeded = false
                                req.latch.countDown()
                            }
                            return
                        }
                        Log.e(TAG, "System TTS error on utterance: $utteranceId")
                        mainHandler.post {
                            val msg = currentSpeakingMessage ?: return@post
                            if (utteranceId != null && utteranceId != msg.id) return@post
                            handleSpeechDone()
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId?.startsWith(SYNTH_UTTERANCE_PREFIX) == true) {
                            pendingSyntheses.remove(utteranceId)?.let { req ->
                                req.succeeded = false
                                req.latch.countDown()
                            }
                            return
                        }
                        @Suppress("DEPRECATION")
                        onError(utteranceId)
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId?.startsWith(SYNTH_UTTERANCE_PREFIX) == true) {
                            pendingSyntheses.remove(utteranceId)?.let { req ->
                                req.succeeded = false
                                req.latch.countDown()
                            }
                        }
                    }

                    override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                        if (utteranceId?.startsWith(SYNTH_UTTERANCE_PREFIX) == true) return
                        mainHandler.post {
                            val msg = currentSpeakingMessage ?: return@post
                            if (utteranceId != null && utteranceId != msg.id) return@post
                            if (!systemRangeStartReceived) {
                                systemRangeStartReceived = true
                                mainHandler.removeCallbacks(systemFallbackTrackerRunnable)
                            }
                            val boundaries = currentWordBoundaries
                            val index = findBoundaryIndexForCharOffset(boundaries, start)
                            if (index >= 0 && index != lastHighlightedIndex) {
                                lastHighlightedIndex = index
                                listener.onWordHighlighted(msg, index, boundaries)
                            }
                        }
                    }
                })

                // Mark ready only after attributes and the progress listener are in place, so no
                // message is spoken without its start/done callbacks.
                synchronized(queueLock) {
                    lastAppliedTtsLocale = appliedLocale
                    lastAppliedTtsVoiceName = null
                    isSystemTtsInitialized = true
                }
                Log.i(TAG, "System TTS ready as fallback engine")
            }
        } else {
            Log.e(TAG, "System TTS init failed: $status")
            systemTtsInitFailed = true
        }
        // Speak anything that arrived while the engine was starting.
        mainHandler.post { processNextInQueue() }
    }

    fun updateAzureVoiceConfig(pool: List<String>, randomEnabled: Boolean) {
        synchronized(queueLock) {
            azureVoicePool = AzureTtsClient.sanitizeVoiceList(pool)
            randomVoicePerChat = randomEnabled
            azureShuffleBag.clear()
            if (!randomEnabled) {
                systemVoiceShuffleBag.clear()
                lastAppliedTtsVoiceName = null
            }
        }
    }

    private fun selectAzureVoiceLocked(utteranceText: String): String {
        val chosen = pickNextAzureVoice(
            pool = azureVoicePool,
            defaultVoice = azureClient.defaultVoice,
            randomEnabled = randomVoicePerChat,
            utteranceText = utteranceText,
            shuffleBag = azureShuffleBag,
            lastVoice = lastAzureVoice
        )
        lastAzureVoice = chosen
        return chosen
    }

    private fun selectSystemTtsVoiceLocked(availableVoices: List<Voice>, targetLocale: Locale): Voice? {
        if (!randomVoicePerChat || availableVoices.isEmpty()) return null

        val candidates = availableVoices.map { voice ->
            val locale = voice.locale
            val features = voice.features
            val notInstalled = features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
            SystemTtsVoiceCandidate(
                name = voice.name.orEmpty(),
                language = locale?.language.orEmpty(),
                country = locale?.country.orEmpty(),
                isNetworkConnectionRequired = voice.isNetworkConnectionRequired,
                isInstalled = locale != null && !notInstalled
            )
        }
        val chosen = chooseSystemTtsVoiceCandidate(
            candidates = candidates,
            targetLocale = targetLocale,
            randomEnabled = true,
            shuffleBag = systemVoiceShuffleBag,
            lastVoiceName = lastSystemVoiceName
        ) ?: return null
        lastSystemVoiceName = chosen.name
        return availableVoices.firstOrNull { it.name == chosen.name }
    }

    fun isAuthorBanned(author: String, authorId: String? = null): Boolean {
        val cleanId = authorId?.trim().orEmpty()
        if (cleanId.isNotEmpty() && bannedAuthorIds.contains(cleanId)) {
            return true
        }
        val cleanName = ChatMessage.normalizeAuthor(author).lowercase(Locale.ROOT)
        return cleanName.isNotEmpty() && bannedAuthors.contains(cleanName)
    }

    private fun matchesBan(msg: ChatMessage, author: String, authorId: String?): Boolean {
        val targetId = authorId?.trim().orEmpty()
        if (targetId.isNotEmpty() && msg.authorId == targetId) return true
        val targetName = ChatMessage.normalizeAuthor(author)
        return targetName.isNotEmpty() && ChatMessage.normalizeAuthor(msg.author).equals(targetName, ignoreCase = true)
    }

    private fun persistBans() {
        prefs.edit()
            .putStringSet(PREF_BANNED_AUTHORS, bannedAuthors.toSet())
            .putStringSet(PREF_BANNED_AUTHOR_IDS, bannedAuthorIds.toSet())
            .apply()
    }

    fun enqueue(message: ChatMessage, isPriority: Boolean = false) {
        if (isShutDown || isAuthorBanned(message.author, message.authorId)) {
            if (!isShutDown) {
                Log.d(TAG, "Ignoring banned author: ${message.author}")
            }
            return
        }

        val notifyQueueEmpty: Boolean
        synchronized(queueLock) {
            if (isShutDown) return
            if (isPriority) {
                priorityQueue.offerLast(message)
            } else {
                while (queue.size >= MAX_PENDING_MESSAGES) {
                    queue.pollFirst()?.let { Log.d(TAG, "Queue full; dropping oldest message ${it.id}") }
                }
                queue.offerLast(message)
            }
            notifyQueueEmpty = if (currentSpeakingMessage == null) {
                processNextInQueueLocked()
            } else {
                false
            }
        }
        if (notifyQueueEmpty) {
            listener.onQueueEmpty()
        }
    }

    fun skip() {
        skipInternal(clearPendingQueue = false)
    }

    private fun skipInternal(clearPendingQueue: Boolean) {
        val skipped: ChatMessage?
        val wasStarted: Boolean
        synchronized(queueLock) {
            if (clearPendingQueue) {
                priorityQueue.clear()
                queue.clear()
            }
            speechGeneration.incrementAndGet()
            stopCurrentPlaybackLocked()
            skipped = currentSpeakingMessage
            wasStarted = hasEmittedSpeechStarted
            currentSpeakingMessage = null
            hasEmittedSpeechStarted = false
            lastHighlightedIndex = -1
            currentWordBoundaries = emptyList()
            if (skipped != null && wasStarted) {
                lastSpokenMessage = skipped
            }
        }
        if (skipped != null && wasStarted) {
            mainHandler.post { listener.onSpeechCompleted(skipped) }
        }
        mainHandler.post { processNextInQueue() }
    }

    fun banAuthor(author: String, authorId: String? = null) {
        val cleanName = ChatMessage.normalizeAuthor(author)
        if (cleanName.isNotEmpty()) {
            bannedAuthors.add(cleanName.lowercase(Locale.ROOT))
        }
        val cleanId = authorId?.trim().orEmpty()
        if (cleanId.isNotEmpty()) {
            bannedAuthorIds.add(cleanId)
        }
        persistBans()

        var skippedCurrent: ChatMessage? = null
        var skippedWasStarted = false
        synchronized(queueLock) {
            val pendingPriority = priorityQueue.toList()
            priorityQueue.clear()
            for (msg in pendingPriority) {
                if (!matchesBan(msg, cleanName, cleanId.ifEmpty { null })) {
                    priorityQueue.offerLast(msg)
                }
            }

            val pending = queue.toList()
            queue.clear()
            for (msg in pending) {
                if (!matchesBan(msg, cleanName, cleanId.ifEmpty { null })) {
                    queue.offerLast(msg)
                }
            }

            val current = currentSpeakingMessage
            if (current != null && matchesBan(current, cleanName, cleanId.ifEmpty { null })) {
                speechGeneration.incrementAndGet()
                stopCurrentPlaybackLocked()
                skippedCurrent = current
                skippedWasStarted = hasEmittedSpeechStarted
                currentSpeakingMessage = null
                hasEmittedSpeechStarted = false
                lastHighlightedIndex = -1
                currentWordBoundaries = emptyList()
                if (skippedWasStarted) {
                    lastSpokenMessage = current
                }
            }
        }

        if (skippedCurrent != null) {
            if (skippedWasStarted) {
                val doneMsg = skippedCurrent
                mainHandler.post { listener.onSpeechCompleted(doneMsg!!) }
            }
            mainHandler.post { processNextInQueue() }
        }

        val totalBanned = (bannedAuthors + bannedAuthorIds).size
        listener.onStateChanged(isMuted, totalBanned)
    }

    fun toggleMute(): Boolean {
        var stopped: ChatMessage? = null
        var wasStarted = false
        val newMuted: Boolean
        synchronized(queueLock) {
            isMuted = !isMuted
            newMuted = isMuted
            if (newMuted) {
                speechGeneration.incrementAndGet()
                stopCurrentPlaybackLocked()
                stopped = currentSpeakingMessage
                wasStarted = hasEmittedSpeechStarted
                currentSpeakingMessage = null
                hasEmittedSpeechStarted = false
                lastHighlightedIndex = -1
                currentWordBoundaries = emptyList()
                if (stopped != null && wasStarted) {
                    lastSpokenMessage = stopped
                }
            }
        }
        if (stopped != null && wasStarted) {
            mainHandler.post { listener.onSpeechCompleted(stopped!!) }
        }
        if (newMuted) {
            mainHandler.post { listener.onQueueEmpty() }
        } else {
            mainHandler.post { processNextInQueue() }
        }
        listener.onStateChanged(newMuted, (bannedAuthors + bannedAuthorIds).size)
        return newMuted
    }

    fun clearQueue() {
        skipInternal(clearPendingQueue = true)
    }

    private fun stopCurrentPlaybackLocked() {
        mainHandler.removeCallbacks(wordTrackerRunnable)
        mainHandler.removeCallbacks(systemFallbackTrackerRunnable)
        activeDirectHandle?.let { handle ->
            handle.cancelled.set(true)
            handle.feederThread?.interrupt()
            synchronized(handle.trackLock) {
                handle.audioTrack?.let { track ->
                    try {
                        if (track.state == AudioTrack.STATE_INITIALIZED) {
                            track.pause()
                            track.flush()
                        }
                    } catch (_: IllegalStateException) {
                    }
                }
            }
        }
        activeDirectHandle = null
        TtsStreamAudioBus.clear()

        for ((id, req) in pendingSyntheses.entries.toList()) {
            if (pendingSyntheses.remove(id, req)) {
                req.succeeded = false
                req.latch.countDown()
                req.file.delete()
            }
        }

        try {
            mediaPlayer?.setOnCompletionListener(null)
            mediaPlayer?.setOnErrorListener(null)
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping media player: ${e.message}")
        }
        mediaPlayer = null
        currentAudioFile?.delete()
        currentAudioFile = null
        tts?.stop()
    }

    private fun handleSpeechDone() {
        val finished: ChatMessage?
        val wasStarted: Boolean
        synchronized(queueLock) {
            mainHandler.removeCallbacks(wordTrackerRunnable)
            mainHandler.removeCallbacks(systemFallbackTrackerRunnable)
            activeDirectHandle = null
            TtsStreamAudioBus.clear()
            // Free the finished player now rather than when the next Azure message arrives.
            mediaPlayer?.let { mp ->
                try {
                    mp.setOnCompletionListener(null)
                    mp.setOnErrorListener(null)
                    mp.release()
                } catch (_: Exception) {
                }
            }
            mediaPlayer = null
            currentAudioFile?.delete()
            currentAudioFile = null
            finished = currentSpeakingMessage
            wasStarted = hasEmittedSpeechStarted
            if (finished != null && wasStarted) {
                lastSpokenMessage = finished
            }
            currentSpeakingMessage = null
            hasEmittedSpeechStarted = false
            lastHighlightedIndex = -1
            currentWordBoundaries = emptyList()
        }

        if (finished != null && wasStarted) {
            mainHandler.post { listener.onSpeechCompleted(finished) }
        }
        mainHandler.post { processNextInQueue() }
    }

    private fun processNextInQueue() {
        val notifyQueueEmpty = synchronized(queueLock) {
            processNextInQueueLocked()
        }
        if (notifyQueueEmpty) {
            listener.onQueueEmpty()
        }
    }

    private fun processNextInQueueLocked(): Boolean {
        if (isShutDown || currentSpeakingMessage != null) {
            return false
        }
        if (isMuted) {
            return priorityQueue.isEmpty() && queue.isEmpty()
        }

        var next = priorityQueue.poll() ?: queue.poll()
        while (next != null && isAuthorBanned(next.author, next.authorId)) {
            next = priorityQueue.poll() ?: queue.poll()
        }
        if (next == null) {
            return true
        }

        val generation = speechGeneration.incrementAndGet()
        currentSpeakingMessage = next
        hasEmittedSpeechStarted = false
        lastHighlightedIndex = -1

        if (activeEngine == ENGINE_AZURE && azureClient.key.isNotBlank()) {
            val chosenVoice = selectAzureVoiceLocked(next.text)
            synthesizeAndPlayAzure(next, generation, chosenVoice)
        } else {
            speakViaSystemTts(next, generation)
        }
        return false
    }

    private fun synthesizeAndPlayAzure(message: ChatMessage, generation: Long, voice: String) {
        if (isShutDown) return
        try {
            bgExecutor.execute {
                if (isShutDown || speechGeneration.get() != generation || isMuted) return@execute

                val speechText = "${message.author} says: ${message.text}"
                val result = azureClient.synthesize(speechText, voice)

                if (result != null && result.audioFile.exists()) {
                    if (isShutDown || speechGeneration.get() != generation || isMuted) {
                        result.audioFile.delete()
                        return@execute
                    }
                    if (TtsStreamAudioBus.hasActiveConsumer()) {
                        val decoded = PcmAudioDecoder.decodeAudioFileToStereo48kPcm(result.audioFile) {
                            isShutDown || speechGeneration.get() != generation || isMuted
                        }
                        if (decoded != null) {
                            result.audioFile.delete()
                            if (isShutDown || speechGeneration.get() != generation || isMuted) {
                                return@execute
                            }
                            mainHandler.post {
                                playDirectPcmWithBoundaries(
                                    message = message,
                                    pcmBytes = decoded.pcmBytes,
                                    boundaries = result.wordBoundaries,
                                    generation = generation
                                )
                            }
                            return@execute
                        }
                        if (isShutDown || speechGeneration.get() != generation || isMuted) {
                            result.audioFile.delete()
                            return@execute
                        }
                    }
                    // Creating and preparing a MediaPlayer is mediaserver IPC; keep it off the
                    // main thread so the overlay doesn't stall while a game is running.
                    val prepared = try {
                        MediaPlayer().apply {
                            setAudioAttributes(speechAudioAttributes(allowCapture = true))
                            setDataSource(result.audioFile.absolutePath)
                            prepare()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to prepare Azure audio: ${e.message}")
                        null
                    }
                    if (prepared == null) {
                        result.audioFile.delete()
                        mainHandler.post { speakViaSystemTts(message, generation) }
                        return@execute
                    }
                    val pending = prepared to result.audioFile
                    pendingPreparedPlayers.add(pending)
                    if (isShutDown) {
                        if (pendingPreparedPlayers.remove(pending)) {
                            prepared.release()
                            result.audioFile.delete()
                        }
                        return@execute
                    }
                    val posted = mainHandler.post {
                        playAudioFileWithBoundaries(message, result.audioFile, result.wordBoundaries, generation, prepared)
                    }
                    if (!posted) {
                        prepared.release()
                        result.audioFile.delete()
                    }
                } else {
                    Log.w(TAG, "Azure synthesis failed, falling back to System TTS")
                    mainHandler.post {
                        speakViaSystemTts(message, generation)
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            Log.d(TAG, "Ignoring Azure synth after engine shutdown: ${e.message}")
        }
    }

    private fun playAudioFileWithBoundaries(
        message: ChatMessage,
        file: File,
        boundaries: List<WordBoundary>,
        generation: Long,
        mp: MediaPlayer
    ) {
        pendingPreparedPlayers.removeAll { it.first === mp }
        synchronized(queueLock) {
            if (speechGeneration.get() != generation || currentSpeakingMessage?.id != message.id || isMuted) {
                runCatching { mp.release() }
                file.delete()
                return
            }
        }

        var localPlayer: MediaPlayer? = mp
        try {
            synchronized(queueLock) {
                stopCurrentPlaybackLocked()
                currentAudioFile = file
                currentWordBoundaries = boundaries
                lastHighlightedIndex = -1
            }

            mp.setOnCompletionListener {
                if (speechGeneration.get() == generation && currentSpeakingMessage?.id == message.id) {
                    handleSpeechDone()
                } else {
                    file.delete()
                }
            }

            mp.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "MediaPlayer error: $what, extra: $extra")
                if (speechGeneration.get() == generation && currentSpeakingMessage?.id == message.id) {
                    handleSpeechDone()
                } else {
                    file.delete()
                }
                true
            }

            synchronized(queueLock) {
                if (speechGeneration.get() != generation || currentSpeakingMessage?.id != message.id || isMuted) {
                    mp.setOnCompletionListener(null)
                    mp.setOnErrorListener(null)
                    mp.release()
                    file.delete()
                    currentAudioFile = null
                    return
                }
                mediaPlayer = mp
                hasEmittedSpeechStarted = true
            }

            mp.start()
            listener.onSpeechStarted(message, boundaries)
            mainHandler.post(wordTrackerRunnable)

        } catch (e: Exception) {
            Log.e(TAG, "Failed to play Azure audio: ${e.message}")
            try {
                localPlayer?.setOnCompletionListener(null)
                localPlayer?.setOnErrorListener(null)
                localPlayer?.release()
            } catch (_: Exception) {
            }
            synchronized(queueLock) {
                mediaPlayer = null
                currentAudioFile = null
            }
            file.delete()
            speakViaSystemTts(message, generation)
        }
    }

    private fun playDirectPcmWithBoundaries(
        message: ChatMessage,
        pcmBytes: ByteArray,
        boundaries: List<WordBoundary>,
        generation: Long
    ) {
        synchronized(queueLock) {
            if (isShutDown || speechGeneration.get() != generation || currentSpeakingMessage?.id != message.id || isMuted) {
                return
            }
            if (pcmBytes.size < 4) {
                // Fall through outside lock to complete this utterance cleanly.
            } else {
                stopCurrentPlaybackLocked()
            }
        }
        if (pcmBytes.size < 4) {
            handleSpeechDone()
            return
        }

        val directBusActive = TtsStreamAudioBus.hasActiveConsumer()
        val sampleRate = CaptureConfig.AUDIO_SAMPLE_RATE
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferBytes = if (minBuf > 0) {
            maxOf(minBuf, TtsStreamAudioBus.CHUNK_BYTES * 4)
        } else {
            TtsStreamAudioBus.CHUNK_BYTES * 4
        }

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(speechAudioAttributes(allowCapture = !directBusActive))
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to build AudioTrack for direct PCM playback: ${e.message}")
            null
        }

        val handle = DirectPcmHandle(generation).apply {
            audioTrack = track
            useAudioTrack = track != null
        }

        synchronized(queueLock) {
            if (isShutDown || speechGeneration.get() != generation || currentSpeakingMessage?.id != message.id || isMuted) {
                runCatching { track?.release() }
                return
            }
            currentWordBoundaries = boundaries
            lastHighlightedIndex = -1
            activeDirectHandle = handle
            hasEmittedSpeechStarted = true
        }

        TtsStreamAudioBus.beginUtterance(generation)
        if (track != null) {
            try {
                track.play()
            } catch (e: Exception) {
                Log.w(TAG, "AudioTrack.play failed; continuing stream-only pacing: ${e.message}")
                handle.useAudioTrack = false
            }
        }
        handle.playbackStartElapsedMs = SystemClock.elapsedRealtime()

        listener.onSpeechStarted(message, boundaries)
        mainHandler.post(wordTrackerRunnable)

        val feeder = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val totalFrames = (pcmBytes.size / 4).toLong()
            var offset = 0
            var nextWallDeadlineMs = SystemClock.elapsedRealtime()

            try {
                while (offset < pcmBytes.size &&
                    !handle.cancelled.get() &&
                    !isShutDown &&
                    speechGeneration.get() == generation &&
                    !isMuted
                ) {
                    val remaining = pcmBytes.size - offset
                    val chunkLen = minOf(TtsStreamAudioBus.CHUNK_BYTES, remaining)
                    val alignedLen = chunkLen - (chunkLen % 4)
                    if (alignedLen <= 0) break

                    TtsStreamAudioBus.writePcm(generation, pcmBytes, offset, alignedLen)

                    if (handle.useAudioTrack) {
                        val activeTrack = handle.audioTrack
                        if (activeTrack != null) {
                            var trackOff = 0
                            var stalledWrites = 0
                            while (trackOff < alignedLen &&
                                !handle.cancelled.get() &&
                                !isShutDown &&
                                speechGeneration.get() == generation &&
                                !isMuted
                            ) {
                                val written = try {
                                    activeTrack.write(
                                        pcmBytes,
                                        offset + trackOff,
                                        alignedLen - trackOff,
                                        AudioTrack.WRITE_BLOCKING
                                    )
                                } catch (e: Exception) {
                                    Log.w(TAG, "AudioTrack.write threw; falling back to wall pacing: ${e.message}")
                                    -1
                                }
                                if (written < 0) {
                                    handle.useAudioTrack = false
                                    nextWallDeadlineMs = SystemClock.elapsedRealtime() + chunkDurationMs(alignedLen - trackOff)
                                    break
                                } else if (written == 0) {
                                    stalledWrites++
                                    if (stalledWrites >= 10) {
                                        handle.useAudioTrack = false
                                        nextWallDeadlineMs = SystemClock.elapsedRealtime() + chunkDurationMs(alignedLen - trackOff)
                                        break
                                    }
                                    try {
                                        Thread.sleep(5L)
                                    } catch (_: InterruptedException) {
                                        break
                                    }
                                } else {
                                    trackOff += written
                                    stalledWrites = 0
                                }
                            }
                        } else {
                            handle.useAudioTrack = false
                            nextWallDeadlineMs = SystemClock.elapsedRealtime() + chunkDurationMs(alignedLen)
                        }
                    } else {
                        nextWallDeadlineMs += chunkDurationMs(alignedLen)
                        val sleepMs = nextWallDeadlineMs - SystemClock.elapsedRealtime()
                        if (sleepMs > 0L) {
                            try {
                                Thread.sleep(sleepMs)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    }
                    offset += alignedLen
                }

                // Drain AudioTrack tail so the last word is not clipped locally.
                if (handle.useAudioTrack &&
                    !handle.cancelled.get() &&
                    !isShutDown &&
                    speechGeneration.get() == generation &&
                    !isMuted
                ) {
                    val activeTrack = handle.audioTrack
                    if (activeTrack != null) {
                        runCatching {
                            if (activeTrack.state == AudioTrack.STATE_INITIALIZED) {
                                activeTrack.stop()
                            }
                        }
                        val drainDeadlineMs = SystemClock.elapsedRealtime() + 800L
                        while (!handle.cancelled.get() &&
                            !isShutDown &&
                            speechGeneration.get() == generation &&
                            !isMuted &&
                            SystemClock.elapsedRealtime() < drainDeadlineMs
                        ) {
                            val head = try {
                                activeTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                            } catch (_: Exception) {
                                break
                            }
                            if (head >= totalFrames) break
                            try {
                                Thread.sleep(15L)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    }
                }

                // Wait briefly for TtsStreamAudioBus ring buffer to drain so ducking stays active until tail finishes.
                val busDrainDeadlineMs = SystemClock.elapsedRealtime() + 650L
                while (TtsStreamAudioBus.hasActiveConsumer() &&
                    TtsStreamAudioBus.hasBufferedAudio() &&
                    !handle.cancelled.get() &&
                    !isShutDown &&
                    speechGeneration.get() == generation &&
                    !isMuted &&
                    SystemClock.elapsedRealtime() < busDrainDeadlineMs
                ) {
                    try {
                        Thread.sleep(15L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } finally {
                synchronized(handle.trackLock) {
                    val activeTrack = handle.audioTrack
                    handle.audioTrack = null
                    handle.useAudioTrack = false
                    if (activeTrack != null) {
                        runCatching {
                            if (activeTrack.state == AudioTrack.STATE_INITIALIZED) {
                                activeTrack.pause()
                                activeTrack.flush()
                            }
                        }
                        runCatching { activeTrack.release() }
                    }
                }
                if (!handle.cancelled.get() &&
                    !isShutDown &&
                    speechGeneration.get() == generation &&
                    !isMuted
                ) {
                    mainHandler.post {
                        if (speechGeneration.get() == generation &&
                            currentSpeakingMessage?.id == message.id
                        ) {
                            handleSpeechDone()
                        }
                    }
                }
            }
        }, "BabaDirectTtsFeeder")
        handle.feederThread = feeder
        feeder.start()
    }

    private fun chunkDurationMs(byteCount: Int): Long {
        val frames = byteCount / 4L
        return ((frames * 1000L) / CaptureConfig.AUDIO_SAMPLE_RATE).coerceAtLeast(1L)
    }

    private fun speakViaSystemTts(message: ChatMessage, generation: Long) {
        if (TtsStreamAudioBus.hasActiveConsumer()) {
            speakViaSystemTtsDirectBus(message, generation)
        } else {
            speakViaSystemTtsDirect(message, generation)
        }
    }

    private fun speakViaSystemTtsDirectBus(message: ChatMessage, generation: Long) {
        val availableVoicesSnapshot = if (randomVoicePerChat) cachedSystemVoices else emptyList()
        val speechText = "${message.author} says: ${message.text}"
        val wavFile = File(
            context.cacheDir,
            "sys_tts_${generation}_${System.currentTimeMillis()}.wav"
        )
        val synthId = "$SYNTH_UTTERANCE_PREFIX${generation}_${message.id}"
        val pending = PendingFileSynthesis(
            latch = CountDownLatch(1),
            file = wavFile,
            generation = generation
        )

        val enqueueStatus: Int
        synchronized(queueLock) {
            if (isShutDown || speechGeneration.get() != generation || currentSpeakingMessage?.id != message.id) {
                return
            }
            if (!isSystemTtsInitialized && !systemTtsInitFailed && !isMuted) {
                priorityQueue.offerFirst(message)
                currentSpeakingMessage = null
                hasEmittedSpeechStarted = false
                return
            }
            if (!isSystemTtsInitialized || isMuted) {
                enqueueStatus = -999
            } else {
                applySystemTtsVoiceAndLocaleLocked(availableVoicesSnapshot, message.text)
                pendingSyntheses[synthId] = pending
                val params = Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                }
                val synthRes = tts?.synthesizeToFile(speechText, params, wavFile, synthId) ?: TextToSpeech.ERROR
                if (synthRes != TextToSpeech.SUCCESS) {
                    pendingSyntheses.remove(synthId)
                }
                enqueueStatus = synthRes
            }
        }

        if (enqueueStatus == -999) {
            wavFile.delete()
            if (systemTtsInitFailed && !isMuted && requeueAndRebindSystemTts(message, generation)) return
            handleSpeechDone()
            return
        }

        if (enqueueStatus != TextToSpeech.SUCCESS) {
            wavFile.delete()
            Log.w(TAG, "synthesizeToFile failed immediately; falling back to System TTS speak()")
            speakViaSystemTtsDirect(message, generation)
            return
        }

        try {
            bgExecutor.execute {
                val completed = try {
                    pending.latch.await(SYSTEM_SYNTH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                pendingSyntheses.remove(synthId)

                if (isShutDown || speechGeneration.get() != generation || isMuted) {
                    wavFile.delete()
                    return@execute
                }

                val decoded = if (completed && pending.succeeded && wavFile.exists() && wavFile.length() > 44L) {
                    PcmAudioDecoder.decodeWavFileToStereo48kPcm(wavFile)
                } else {
                    null
                }
                wavFile.delete()

                if (isShutDown || speechGeneration.get() != generation || isMuted) {
                    return@execute
                }

                if (decoded != null) {
                    val boundaries = AzureTtsClient.generateProportionalBoundaries(speechText, decoded.durationMs)
                    mainHandler.post {
                        playDirectPcmWithBoundaries(
                            message = message,
                            pcmBytes = decoded.pcmBytes,
                            boundaries = boundaries,
                            generation = generation
                        )
                    }
                } else {
                    Log.w(TAG, "System TTS file synthesis fallback (completed=$completed, ok=${pending.succeeded})")
                    mainHandler.post {
                        speakViaSystemTtsDirect(message, generation)
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            pendingSyntheses.remove(synthId)
            wavFile.delete()
            Log.d(TAG, "Ignoring System TTS file synth after shutdown: ${e.message}")
        }
    }

    private fun applySystemTtsVoiceAndLocaleLocked(availableVoicesSnapshot: List<Voice>, messageText: String) {
        tts?.let { engine ->
            val targetLocale = chooseSystemTtsLocale(
                mode = systemLanguageMode,
                utteranceText = messageText,
                hasHiIn = hasHiIn,
                hasEnIn = hasEnIn,
                hasEnUs = hasEnUs
            )
            val chosenVoice = selectSystemTtsVoiceLocked(availableVoicesSnapshot, targetLocale)
            var appliedVoice = false
            if (chosenVoice != null) {
                if (chosenVoice.name == lastAppliedTtsVoiceName) {
                    appliedVoice = true
                } else {
                    val voiceRes = try {
                        engine.setVoice(chosenVoice)
                    } catch (_: Exception) {
                        TextToSpeech.ERROR
                    }
                    if (voiceRes == TextToSpeech.SUCCESS) {
                        lastAppliedTtsVoiceName = chosenVoice.name
                        lastAppliedTtsLocale = null
                        appliedVoice = true
                    }
                }
            }

            if (!appliedVoice && targetLocale != lastAppliedTtsLocale) {
                val langRes = engine.setLanguage(targetLocale)
                if (langRes != TextToSpeech.LANG_MISSING_DATA &&
                    langRes != TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    lastAppliedTtsLocale = targetLocale
                    lastAppliedTtsVoiceName = null
                }
            }
        }
    }

    private fun speakViaSystemTtsDirect(message: ChatMessage, generation: Long) {
        // Voices are cached in onInit; reading them per message is a large Binder call.
        val availableVoicesSnapshot = if (randomVoicePerChat) cachedSystemVoices else emptyList()

        val result: Int
        synchronized(queueLock) {
            if (isShutDown || speechGeneration.get() != generation || currentSpeakingMessage?.id != message.id) {
                return
            }
            if (!isSystemTtsInitialized && !systemTtsInitFailed && !isMuted) {
                // Engine still starting: put the message back; onInit drains the queue.
                priorityQueue.offerFirst(message)
                currentSpeakingMessage = null
                hasEmittedSpeechStarted = false
                return
            }
            if (!isSystemTtsInitialized || isMuted) {
                // Unlock before calling handleSpeechDone()
                result = -999
            } else {
                val speechText = "${message.author} says: ${message.text}"
                currentWordBoundaries = buildSystemSpeechBoundaries(speechText)
                lastHighlightedIndex = -1

                applySystemTtsVoiceAndLocaleLocked(availableVoicesSnapshot, message.text)

                val params = Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                }

                result = tts?.speak(
                    speechText,
                    TextToSpeech.QUEUE_FLUSH,
                    params,
                    message.id
                ) ?: TextToSpeech.ERROR
            }
        }

        if (result == -999) {
            // Engine failed to start (or a rebind failed): keep retrying, at most every 30 s,
            // instead of leaving System TTS silent for the rest of the session.
            if (systemTtsInitFailed && !isMuted && requeueAndRebindSystemTts(message, generation)) return
            handleSpeechDone()
            return
        }

        if (result != TextToSpeech.SUCCESS) {
            Log.e(TAG, "Failed to speak via System TTS")
            // The engine process may have died (Android kills it under memory pressure, and
            // TextToSpeech never reconnects). Rebind and retry this message instead of
            // silencing every message after it.
            if (requeueAndRebindSystemTts(message, generation)) return
            handleSpeechDone()
            return
        }

        // If the engine dies mid-utterance, onDone never arrives and the queue would stall
        // forever. Move on once the utterance is well past its expected length.
        val estimateMs = currentWordBoundaries.lastOrNull()?.let { it.offsetMs + it.durationMs } ?: 1_000L
        mainHandler.postDelayed({
            val stuck = synchronized(queueLock) {
                speechGeneration.get() == generation && currentSpeakingMessage?.id == message.id
            }
            if (stuck) {
                Log.w(TAG, "System TTS gave no completion for ${message.id}; moving on")
                // A slow (not dead) engine must not keep talking over the next message.
                try {
                    tts?.stop()
                } catch (_: Exception) {
                }
                handleSpeechDone()
            }
        }, estimateMs * 3 + SYSTEM_TTS_WATCHDOG_GRACE_MS)
    }

    private fun requeueAndRebindSystemTts(message: ChatMessage, generation: Long): Boolean {
        val now = SystemClock.elapsedRealtime()
        synchronized(queueLock) {
            if (isShutDown || now - lastSystemTtsRebindMs < SYSTEM_TTS_REBIND_MIN_INTERVAL_MS) return false
            if (speechGeneration.get() != generation || currentSpeakingMessage?.id != message.id) return false
            lastSystemTtsRebindMs = now
            priorityQueue.offerFirst(message)
            currentSpeakingMessage = null
            hasEmittedSpeechStarted = false
            // Until onInit runs again, new messages wait instead of being dropped.
            isSystemTtsInitialized = false
            systemTtsInitFailed = false
            lastAppliedTtsVoiceName = null
        }
        Log.w(TAG, "Rebinding System TTS engine")
        mainHandler.post {
            if (isShutDown) return@post
            val old = tts
            tts = TextToSpeech(context.applicationContext, this)
            try {
                old?.shutdown()
            } catch (_: Exception) {
            }
        }
        return true
    }

    private fun isLocaleSupported(engine: TextToSpeech, locale: Locale): Boolean {
        return try {
            val availability = engine.isLanguageAvailable(locale)
            availability != TextToSpeech.LANG_MISSING_DATA &&
                availability != TextToSpeech.LANG_NOT_SUPPORTED
        } catch (_: Exception) {
            false
        }
    }

    fun shutdown() {
        isShutDown = true
        mainHandler.removeCallbacksAndMessages(null)
        synchronized(queueLock) {
            speechGeneration.incrementAndGet()
            stopCurrentPlaybackLocked()
            currentSpeakingMessage = null
            hasEmittedSpeechStarted = false
            priorityQueue.clear()
            queue.clear()
        }
        try {
            tts?.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "Error shutting down TTS: ${e.message}")
        }
        tts = null
        bgExecutor.shutdownNow()
        for (pending in pendingPreparedPlayers.toList()) {
            if (pendingPreparedPlayers.remove(pending)) {
                runCatching { pending.first.release() }
                pending.second.delete()
            }
        }
    }
}
