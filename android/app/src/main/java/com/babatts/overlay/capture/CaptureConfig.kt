package com.babatts.overlay.capture

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class CaptureMode(
    val prefValue: String,
    val includesRecording: Boolean,
    val includesStream: Boolean
) {
    RECORD("record", includesRecording = true, includesStream = false),
    LIVE("live", includesRecording = false, includesStream = true),
    BOTH("both", includesRecording = true, includesStream = true);

    companion object {
        fun fromPref(value: String?): CaptureMode {
            return entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) } ?: RECORD
        }
    }
}

/**
 * How the phone screen is placed inside the fixed 9:16 / 16:9 video frame.
 * FIT keeps the whole screen and adds black bars; FILL scales up and crops the edges.
 */
enum class FrameFit(val prefValue: String) {
    FIT("fit"),
    FILL("fill");

    companion object {
        fun fromPref(value: String?): FrameFit {
            return entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) } ?: FIT
        }
    }
}

enum class BroadcastPrivacy(val apiValue: String) {
    PUBLIC("public"),
    UNLISTED("unlisted"),
    PRIVATE("private");

    companion object {
        fun fromPref(value: String?): BroadcastPrivacy {
            return entries.firstOrNull { it.apiValue.equals(value, ignoreCase = true) } ?: PUBLIC
        }
    }
}

enum class CaptureOrientation(
    val prefValue: String,
    val shortName: String,
    val isVertical: Boolean
) {
    VERTICAL(
        prefValue = "vertical",
        shortName = "Vertical",
        isVertical = true
    ),
    HORIZONTAL(
        prefValue = "horizontal",
        shortName = "Horizontal",
        isVertical = false
    );

    companion object {
        fun fromPref(value: String?): CaptureOrientation {
            return when (value?.trim()?.lowercase(Locale.US)) {
                "horizontal", "landscape" -> HORIZONTAL
                "vertical", "portrait" -> VERTICAL
                else -> CaptureConfig.DEFAULT_ORIENTATION
            }
        }
    }
}

enum class CaptureQuality(
    val prefValue: String,
    val shortName: String,
    val landscapeWidth: Int,
    val landscapeHeight: Int,
    val fps: Int,
    val bitrateBps: Int
) {
    Q720P30(
        prefValue = "720p30",
        shortName = "720p",
        landscapeWidth = 1280,
        landscapeHeight = 720,
        fps = 30,
        bitrateBps = 3_000_000
    ),
    Q1080P30(
        prefValue = "1080p30",
        shortName = "1080p",
        landscapeWidth = 1920,
        landscapeHeight = 1080,
        fps = 30,
        bitrateBps = 5_000_000
    );

    fun lowerPreset(): CaptureQuality? = when (this) {
        Q1080P30 -> Q720P30
        Q720P30 -> null
    }

    companion object {
        fun fromPref(value: String?): CaptureQuality {
            return when (value?.trim()?.lowercase(Locale.US)) {
                "1080p30", "1080p" -> Q1080P30
                "720p30", "720p", "720p60", "480p30", "480p" -> Q720P30
                else -> Q720P30
            }
        }
    }
}

enum class CaptureBitrate(
    val prefValue: String,
    val shortName: String,
    val chipLabel: String,
    val fixedBps: Int?
) {
    AUTO("auto", "Auto", "Auto", null),
    MBPS_2("2m", "2 Mbps", "2M", 2_000_000),
    MBPS_3("3m", "3 Mbps", "3M", 3_000_000),
    MBPS_5("5m", "5 Mbps", "5M", 5_000_000),
    MBPS_8("8m", "8 Mbps", "8M", 8_000_000);

    val isAdaptive: Boolean
        get() = fixedBps == null

    fun effectiveBps(quality: CaptureQuality): Int = fixedBps ?: quality.bitrateBps

    companion object {
        fun fromPref(value: String?): CaptureBitrate {
            return entries.firstOrNull { it.prefValue.equals(value?.trim(), ignoreCase = true) } ?: AUTO
        }
    }
}

/** Crop rectangle in percent of the encoded frame, as RootEncoder's CropFilterRender expects. */
data class CropArea(val xPercent: Float, val yPercent: Float, val widthPercent: Float, val heightPercent: Float)

enum class CaptureState {
    IDLE,
    PREPARING,
    RECORDING,
    LIVE,
    RECONNECTING,
    ERROR;

    val isActive: Boolean
        get() = this == PREPARING || this == RECORDING || this == LIVE || this == RECONNECTING
}

data class CaptureStatus(
    val state: CaptureState = CaptureState.IDLE,
    val mode: CaptureMode? = null,
    val message: String = "Ready to record or stream",
    val reconnectAttempt: Int = 0,
    val maxReconnectAttempts: Int = CaptureConfig.MAX_RECONNECT_ATTEMPTS,
    val savedFileName: String? = null,
    val warningMessage: String? = null
)

data class VideoSessionConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val iFrameIntervalSec: Int,
    val forceRenderFps: Int,
    val adaptiveBitrate: Boolean = true
)

data class PreparedVideoResult(
    val quality: CaptureQuality,
    val config: VideoSessionConfig
)

sealed class StreamTargetResult {
    data class Valid(val rtmpUrl: String) : StreamTargetResult()
    data class Invalid(val reason: String) : StreamTargetResult()
}

object CaptureConfig {
    const val MIN_CAPTURE_API = 29

    val DEFAULT_ORIENTATION = CaptureOrientation.VERTICAL
    val DEFAULT_QUALITY = CaptureQuality.Q720P30
    val DEFAULT_BITRATE = CaptureBitrate.AUTO

    const val VIDEO_BITRATE_BPS = 3_000_000
    const val KEYFRAME_INTERVAL_SEC = 2

    const val AUDIO_SAMPLE_RATE = 48_000
    const val AUDIO_IS_STEREO = true
    const val AUDIO_BITRATE_BPS = 128_000
    const val DEFAULT_STREAM_TTS_VOLUME = 100

    /**
     * Converts a 0..100 UI slider value into a perceptual quadratic linear amplitude gain (0f..1f)
     * so 50% sounds roughly half as loud (-12 dB) and 0% is exact silence.
     */
    fun streamTtsGainFromPercent(percent: Int): Float {
        val normalized = percent.coerceIn(0, 100) / 100f
        return normalized * normalized
    }

    const val YOUTUBE_RTMPS_BASE = "rtmps://a.rtmps.youtube.com/live2/"

    const val MAX_RECONNECT_ATTEMPTS = 10
    const val RECONNECT_BASE_DELAY_MS = 2_000L
    const val RECONNECT_MAX_DELAY_MS = 30_000L

    const val RECORDING_RELATIVE_PATH = "Movies/BabaTTS"
    const val RECORDING_MIME_TYPE = "video/mp4"

    // Matches android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION (0x20)
    // and FOREGROUND_SERVICE_TYPE_MICROPHONE (0x80) without requiring Android framework stubs in JVM tests.
    const val FGS_TYPE_MEDIA_PROJECTION = 1 shl 5
    const val FGS_TYPE_MICROPHONE = 1 shl 7

    /**
     * Android letterboxes the screen into the VirtualDisplay (uniform scale, centered). For FILL we
     * crop the centered region of that picture which has the frame's aspect ratio, so the crop
     * filter scales it up to cover the whole frame without distortion. Returns null when the screen
     * already matches the frame aspect (nothing to crop).
     */
    fun fillCropArea(screenWidth: Int, screenHeight: Int, frameWidth: Int, frameHeight: Int): CropArea? {
        if (screenWidth <= 0 || screenHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) return null
        val scale = minOf(frameWidth.toFloat() / screenWidth, frameHeight.toFloat() / screenHeight)
        val contentW = screenWidth * scale
        val contentH = screenHeight * scale
        val frameAspect = frameWidth.toFloat() / frameHeight
        val (regionW, regionH) = if (contentW / contentH < frameAspect) {
            contentW to contentW / frameAspect
        } else {
            contentH * frameAspect to contentH
        }
        val widthPercent = (regionW / frameWidth * 100f).coerceIn(1f, 100f)
        val heightPercent = (regionH / frameHeight * 100f).coerceIn(1f, 100f)
        if (widthPercent > 99.5f && heightPercent > 99.5f) return null
        return CropArea(
            xPercent = (100f - widthPercent) / 2f,
            yPercent = (100f - heightPercent) / 2f,
            widthPercent = widthPercent,
            heightPercent = heightPercent
        )
    }

    /**
     * Computes [fillCropArea] only when the device display is in the same orientation
     * (portrait vs landscape) as the target stream frame. If the user starts a Horizontal stream
     * while holding the phone vertically (or vice versa), returning null avoids applying a 4x
     * cross-orientation zoom crop until the display actually rotates to match.
     */
    fun fillCropAreaForSession(
        displayWidth: Int,
        displayHeight: Int,
        frameWidth: Int,
        frameHeight: Int
    ): CropArea? {
        if (displayWidth <= 0 || displayHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) return null
        val displayIsVertical = displayWidth < displayHeight
        val frameIsVertical = frameWidth < frameHeight
        if (displayIsVertical != frameIsVertical) return null
        return fillCropArea(displayWidth, displayHeight, frameWidth, frameHeight)
    }

    fun videoConfigForOrientation(
        orientation: CaptureOrientation = DEFAULT_ORIENTATION,
        quality: CaptureQuality = DEFAULT_QUALITY,
        bitrate: CaptureBitrate = DEFAULT_BITRATE
    ): VideoSessionConfig {
        val width = if (orientation.isVertical) quality.landscapeHeight else quality.landscapeWidth
        val height = if (orientation.isVertical) quality.landscapeWidth else quality.landscapeHeight
        return VideoSessionConfig(
            width = width,
            height = height,
            fps = quality.fps,
            bitrateBps = bitrate.effectiveBps(quality),
            iFrameIntervalSec = KEYFRAME_INTERVAL_SEC,
            forceRenderFps = quality.fps,
            adaptiveBitrate = bitrate.isAdaptive
        )
    }

    fun clampBitrateToRange(
        requestedBps: Int,
        minSupportedBps: Int?,
        maxSupportedBps: Int?
    ): Int {
        var clamped = requestedBps
        if (minSupportedBps != null && minSupportedBps > 0) {
            clamped = maxOf(clamped, minSupportedBps)
        }
        if (maxSupportedBps != null && maxSupportedBps > 0) {
            clamped = minOf(clamped, maxSupportedBps)
        }
        return clamped
    }

    fun formatBitrateMbps(bps: Int): String {
        return if (bps % 1_000_000 == 0) {
            "${bps / 1_000_000} Mbps"
        } else {
            String.format(Locale.US, "%.1f Mbps", bps / 1_000_000f)
        }
    }

    fun formatBitrateBadge(bitrate: CaptureBitrate, quality: CaptureQuality): String {
        val mbps = formatBitrateMbps(bitrate.effectiveBps(quality))
        return if (bitrate.isAdaptive) "Auto · $mbps" else "Fixed · $mbps"
    }

    fun formatCaptureAdvancedSummary(
        orientation: CaptureOrientation,
        quality: CaptureQuality,
        bitrate: CaptureBitrate,
        fit: FrameFit,
        micEnabled: Boolean,
        duckingEnabled: Boolean
    ): String {
        val bitrateToken = if (bitrate.isAdaptive) {
            val effectiveBps = bitrate.effectiveBps(quality)
            val compactMbps = if (effectiveBps % 1_000_000 == 0) {
                "${effectiveBps / 1_000_000}M"
            } else {
                String.format(Locale.US, "%.1fM", effectiveBps / 1_000_000f)
            }
            "Auto $compactMbps"
        } else {
            bitrate.chipLabel
        }
        val fitToken = if (fit == FrameFit.FILL) "Fill" else "Fit"
        val micToken = if (micEnabled) "Mic On" else "Mic Off"
        val duckToken = if (duckingEnabled) "Duck On" else "Duck Off"
        return "${orientation.shortName} · ${quality.shortName} · $bitrateToken · $fitToken · $micToken · $duckToken"
    }

    /**
     * Tries [initialQuality] at the requested (device-clamped) bitrate, falling back to the
     * quality's default bitrate at the same resolution before stepping down to lower presets.
     */
    fun prepareVideoWithFallback(
        orientation: CaptureOrientation,
        initialQuality: CaptureQuality,
        requestedBitrate: CaptureBitrate,
        minSupportedBps: Int? = null,
        maxSupportedBps: Int? = null,
        tryPrepare: (VideoSessionConfig) -> Boolean
    ): PreparedVideoResult? {
        var candidate: CaptureQuality? = initialQuality
        while (candidate != null) {
            val baseConfig = videoConfigForOrientation(orientation, candidate, requestedBitrate)
            val clampedConfig = baseConfig.copy(
                bitrateBps = clampBitrateToRange(baseConfig.bitrateBps, minSupportedBps, maxSupportedBps)
            )
            if (tryPrepare(clampedConfig)) {
                return PreparedVideoResult(candidate, clampedConfig)
            }
            val defaultBps = clampBitrateToRange(candidate.bitrateBps, minSupportedBps, maxSupportedBps)
            if (defaultBps < clampedConfig.bitrateBps) {
                val defaultConfig = clampedConfig.copy(bitrateBps = defaultBps)
                if (tryPrepare(defaultConfig)) {
                    return PreparedVideoResult(candidate, defaultConfig)
                }
            }
            candidate = candidate.lowerPreset()
        }
        return null
    }

    /**
     * Walks down from [requested] through lower presets until [isSupported] returns true,
     * returning [CaptureQuality.Q720P30] as the floor if none report supported.
     */
    fun resolveSupportedQuality(
        requested: CaptureQuality,
        isSupported: (CaptureQuality) -> Boolean
    ): CaptureQuality {
        var candidate: CaptureQuality? = requested
        while (candidate != null) {
            if (isSupported(candidate)) return candidate
            candidate = candidate.lowerPreset()
        }
        return CaptureQuality.Q720P30
    }

    fun formatFallbackNotice(
        requested: CaptureQuality,
        actual: CaptureQuality,
        requestedBitrateBps: Int = requested.bitrateBps,
        actualBitrateBps: Int = requestedBitrateBps
    ): String? {
        val parts = mutableListOf<String>()
        if (requested != actual) {
            parts.add("${requested.shortName} not supported, using ${actual.shortName}")
        }
        if (actualBitrateBps != requestedBitrateBps) {
            parts.add("bitrate adjusted to ${formatBitrateMbps(actualBitrateBps)}")
        }
        return if (parts.isEmpty()) null else parts.joinToString(" • ")
    }

    fun resolveStreamTarget(rawInput: String): StreamTargetResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return StreamTargetResult.Invalid("Enter a YouTube stream key or rtmp(s):// URL")
        }
        if (trimmed.any { it.isWhitespace() }) {
            return StreamTargetResult.Invalid("Stream key or URL cannot contain spaces")
        }

        val schemeSep = trimmed.indexOf("://")
        if (schemeSep >= 0) {
            val scheme = trimmed.substring(0, schemeSep).lowercase(Locale.US)
            if (scheme != "rtmp" && scheme != "rtmps") {
                return StreamTargetResult.Invalid("URL must start with rtmps:// or rtmp://")
            }
            val remainder = trimmed.substring(schemeSep + 3)
            if (remainder.isEmpty() || remainder.startsWith("/")) {
                return StreamTargetResult.Invalid("Enter a valid rtmp(s):// host and stream path")
            }
            return StreamTargetResult.Valid("$scheme://$remainder")
        }

        return StreamTargetResult.Valid("$YOUTUBE_RTMPS_BASE$trimmed")
    }

    fun reconnectDelayMs(attempt: Int): Long? {
        if (attempt !in 1..MAX_RECONNECT_ATTEMPTS) return null
        val shift = (attempt - 1).coerceAtMost(10)
        val delay = RECONNECT_BASE_DELAY_MS shl shift
        return minOf(delay, RECONNECT_MAX_DELAY_MS)
    }

    fun formatRecordingFilename(
        epochMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val formatter = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            this.timeZone = timeZone
        }
        return "BabaTTS_${formatter.format(Date(epochMillis))}.mp4"
    }

    fun computeForegroundServiceTypes(
        sdkInt: Int,
        micEnabled: Boolean,
        micPermissionGranted: Boolean
    ): Int {
        if (sdkInt < MIN_CAPTURE_API) return 0
        var types = FGS_TYPE_MEDIA_PROJECTION
        if (sdkInt >= 30 && micEnabled && micPermissionGranted) {
            types = types or FGS_TYPE_MICROPHONE
        }
        return types
    }
}
