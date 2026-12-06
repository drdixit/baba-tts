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

/** YouTube categories a live video can be filed under (IDs are fixed by YouTube). */
enum class BroadcastCategory(val id: String, val label: String) {
    SCIENCE_TECH("28", "Science & Technology"),
    GAMING("20", "Gaming"),
    ENTERTAINMENT("24", "Entertainment"),
    PEOPLE_BLOGS("22", "People & Blogs"),
    EDUCATION("27", "Education"),
    HOWTO_STYLE("26", "Howto & Style"),
    COMEDY("23", "Comedy"),
    MUSIC("10", "Music"),
    SPORTS("17", "Sports"),
    NEWS_POLITICS("25", "News & Politics"),
    FILM_ANIMATION("1", "Film & Animation"),
    AUTOS_VEHICLES("2", "Autos & Vehicles"),
    TRAVEL_EVENTS("19", "Travel & Events"),
    PETS_ANIMALS("15", "Pets & Animals"),
    NONPROFITS_ACTIVISM("29", "Nonprofits & Activism");

    companion object {
        fun fromPref(value: String?): BroadcastCategory = entries.firstOrNull { it.id == value } ?: SCIENCE_TECH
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
    val warningMessage: String? = null,
    val cameraActive: Boolean = false,
    val cameraWarning: String? = null,
    val micActive: Boolean = false,
    val micWarning: String? = null,
    /** Id of the last live mic request the service has answered; 0 when none this session. */
    val micRequestId: Long = 0L,
    /** Streaming to a broadcast managed through the YouTube API (not a pasted stream key). */
    val youtubeBroadcast: Boolean = false,
    /** The app created that broadcast, as opposed to the user picking an existing one. */
    val broadcastCreatedByApp: Boolean = false,
    /** SystemClock.elapsedRealtime() when the recording or stream started; 0 before that. */
    val startedAtElapsedMs: Long = 0L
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

enum class CameraPipSize(
    val prefValue: String,
    val shortName: String,
    val shortEdgeFraction: Float
) {
    SMALL("small", "Small", 0.22f),
    MEDIUM("medium", "Medium", 0.28f),
    LARGE("large", "Large", 0.36f),
    EXTRA_LARGE("extra_large", "XL", 0.50f),
    HUGE("huge", "XXL", 0.66f);

    companion object {
        fun fromPref(value: String?): CameraPipSize {
            return entries.firstOrNull { it.prefValue.equals(value?.trim(), ignoreCase = true) } ?: MEDIUM
        }
    }
}

/** Which camera films the picture-in-picture. */
enum class CameraFacing(val prefValue: String) {
    FRONT("front"),
    BACK("back");

    companion object {
        fun fromPref(value: String?): CameraFacing =
            entries.firstOrNull { it.prefValue.equals(value?.trim(), ignoreCase = true) } ?: FRONT
    }
}

enum class CameraPipCorner(
    val prefValue: String,
    val shortName: String,
    val posX: Float,
    val posY: Float
) {
    TOP_LEFT("top_left", "Top left", 0f, 0f),
    TOP_RIGHT("top_right", "Top right", 1f, 0f),
    BOTTOM_LEFT("bottom_left", "Bottom left", 0f, 1f),
    BOTTOM_RIGHT("bottom_right", "Bottom right", 1f, 1f),
    CUSTOM("custom", "Custom", 1f, 0f);

    companion object {
        fun fromPref(value: String?): CameraPipCorner {
            return entries.firstOrNull { it.prefValue.equals(value?.trim(), ignoreCase = true) } ?: TOP_RIGHT
        }
    }
}

/** Normalized [0..1] rectangle inside the encoded stream frame (origin top-left). */
data class CameraPipRect(
    val leftNorm: Float,
    val topNorm: Float,
    val widthNorm: Float,
    val heightNorm: Float
) {
    val rightNorm: Float get() = leftNorm + widthNorm
    val bottomNorm: Float get() = topNorm + heightNorm
}

data class CameraSizeOption(
    val width: Int,
    val height: Int,
    val fps30Supported: Boolean = true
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
    val DEFAULT_CAMERA_SIZE = CameraPipSize.MEDIUM
    val DEFAULT_CAMERA_CORNER = CameraPipCorner.TOP_RIGHT
    const val DEFAULT_CAMERA_POS_X = 1f
    const val DEFAULT_CAMERA_POS_Y = 0f
    const val DEFAULT_CAMERA_MIRROR = true
    const val DEFAULT_CAMERA_FPS = 30
    const val CAMERA_PIP_ASPECT_W_OVER_H = 0.75f // 3:4 portrait facecam card
    const val CAMERA_PIP_MARGIN_FRACTION = 0.03f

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

    // Matches android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION (0x20),
    // FOREGROUND_SERVICE_TYPE_CAMERA (0x40), and FOREGROUND_SERVICE_TYPE_MICROPHONE (0x80)
    // without requiring Android framework stubs in JVM tests.
    const val FGS_TYPE_MEDIA_PROJECTION = 1 shl 5
    const val FGS_TYPE_CAMERA = 1 shl 6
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
        fit: FrameFit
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
        return "${orientation.shortName} · ${quality.shortName} · $bitrateToken · $fitToken"
    }

    /** The one name for a running session, shared by the Go Live card and the notification. */
    fun sessionTitle(status: CaptureStatus): String = when (status.state) {
        CaptureState.RECORDING -> "Recording"
        CaptureState.LIVE -> if (status.youtubeBroadcast) "Live on YouTube" else "Streaming"
        CaptureState.RECONNECTING -> "Reconnecting…"
        CaptureState.PREPARING ->
            if (status.mode?.includesStream == true) "Going live…" else "Starting recording…"
        else -> "Ready"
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
        micPermissionGranted: Boolean,
        cameraEnabled: Boolean = false,
        cameraPermissionGranted: Boolean = false
    ): Int {
        if (sdkInt < MIN_CAPTURE_API) return 0
        var types = FGS_TYPE_MEDIA_PROJECTION
        if (sdkInt >= 30 && micEnabled && micPermissionGranted) {
            types = types or FGS_TYPE_MICROPHONE
        }
        if (sdkInt >= 30 && cameraEnabled && cameraPermissionGranted) {
            types = types or FGS_TYPE_CAMERA
        }
        return types
    }

    /**
     * Computes normalized [0..1] top-left rectangle for the front-camera PiP inside a stream frame
     * of [frameWidth] x [frameHeight]. [posX] and [posY] in [0..1] represent normalized travel
     * within safe edge margins so corner anchors survive orientation and size changes intact.
     */
    fun computeCameraPipRect(
        frameWidth: Int,
        frameHeight: Int,
        size: CameraPipSize,
        posX: Float,
        posY: Float,
        marginFraction: Float = CAMERA_PIP_MARGIN_FRACTION
    ): CameraPipRect {
        val safeW = frameWidth.coerceAtLeast(16).toFloat()
        val safeH = frameHeight.coerceAtLeast(16).toFloat()
        val shortEdge = minOf(safeW, safeH)
        var pipW = (shortEdge * size.shortEdgeFraction).coerceAtLeast(16f)
        var pipH = pipW / CAMERA_PIP_ASPECT_W_OVER_H
        val maxPipH = safeH * 0.8f
        if (pipH > maxPipH) {
            pipH = maxPipH
            pipW = pipH * CAMERA_PIP_ASPECT_W_OVER_H
        }
        val widthNorm = (pipW / safeW).coerceIn(0.05f, 0.9f)
        val heightNorm = (pipH / safeH).coerceIn(0.05f, 0.9f)
        val marginX = (shortEdge * marginFraction / safeW).coerceIn(0f, (1f - widthNorm) / 2f)
        val marginY = (shortEdge * marginFraction / safeH).coerceIn(0f, (1f - heightNorm) / 2f)
        val spanX = (1f - widthNorm - 2f * marginX).coerceAtLeast(0f)
        val spanY = (1f - heightNorm - 2f * marginY).coerceAtLeast(0f)
        val leftNorm = marginX + posX.coerceIn(0f, 1f) * spanX
        val topNorm = marginY + posY.coerceIn(0f, 1f) * spanY
        return CameraPipRect(leftNorm, topNorm, widthNorm, heightNorm)
    }

    /** Corner radius in pixels matching [CameraPipFilterRender]'s rounded PiP shader. */
    fun cameraPipCornerRadiusPx(
        frameWidth: Int,
        frameHeight: Int,
        pipWidthPx: Float,
        pipHeightPx: Float
    ): Float {
        val shortEdge = minOf(frameWidth.coerceAtLeast(1), frameHeight.coerceAtLeast(1)).toFloat()
        return minOf(shortEdge * 0.025f, minOf(pipWidthPx * 0.5f, pipHeightPx * 0.5f))
            .coerceAtLeast(0f)
    }

    /** Border width in pixels matching [CameraPipFilterRender]'s cyan stroke. */
    fun cameraPipBorderPx(frameWidth: Int, frameHeight: Int): Float {
        val shortEdge = minOf(frameWidth.coerceAtLeast(1), frameHeight.coerceAtLeast(1)).toFloat()
        return (shortEdge * 0.004f).coerceAtLeast(2f)
    }

    fun cornerForPosition(posX: Float, posY: Float, tolerance: Float = 0.04f): CameraPipCorner {
        val x = posX.coerceIn(0f, 1f)
        val y = posY.coerceIn(0f, 1f)
        return when {
            x <= tolerance && y <= tolerance -> CameraPipCorner.TOP_LEFT
            x >= 1f - tolerance && y <= tolerance -> CameraPipCorner.TOP_RIGHT
            x <= tolerance && y >= 1f - tolerance -> CameraPipCorner.BOTTOM_LEFT
            x >= 1f - tolerance && y >= 1f - tolerance -> CameraPipCorner.BOTTOM_RIGHT
            else -> CameraPipCorner.CUSTOM
        }
    }

    /**
     * Whether the shader must flip the camera picture horizontally. The camera service already
     * mirrors the front camera, so it flips only to undo that when [mirror] is off. The back
     * camera is never mirrored, whatever [mirror] says.
     */
    fun cameraNeedsFlip(frontFacing: Boolean, mirror: Boolean): Boolean = frontFacing && !mirror

    /**
     * Clockwise rotation (0, 90, 180, 270) applied on top of [android.graphics.SurfaceTexture.getTransformMatrix].
     * The camera service already bakes SENSOR_ORIENTATION (and, for the front camera, the mirror)
     * into the SurfaceTexture transform, so only display rotation compensation
     * (`(360 - displayRotationDeg) % 360`) is needed. It is the same for both lenses: Android's
     * reference formula turns the front camera by `-(sensor + display)` after its mirror and the
     * back camera by `sensor - display`, i.e. `-display` on top of the sensor part for both.
     */
    fun cameraDisplayCompensationDegrees(displayRotationDegrees: Int): Int {
        val norm = ((displayRotationDegrees % 360) + 360) % 360
        return when ((360 - norm) % 360) {
            90 -> 90
            180 -> 180
            270 -> 270
            else -> 0
        }
    }

    /**
     * Net clockwise rotation (0, 90, 180, 270) from raw sensor coordinates to upright display
     * orientation; used to determine post-transform sensor aspect orientation for center-cropping.
     */
    fun cameraUprightRotationDegrees(sensorOrientation: Int, displayRotationDegrees: Int): Int {
        val sum = ((sensorOrientation + displayRotationDegrees) % 360 + 360) % 360
        return when (sum) {
            90, 180, 270 -> sum
            else -> 0
        }
    }

    /**
     * Returns UV scale factors `(scaleX, scaleY)` <= 1.0f to center-crop the rotated camera image
     * into a PiP box of [pipWidthPx] x [pipHeightPx] without stretching.
     */
    fun computeCameraAspectCrop(
        cameraBufferWidth: Int,
        cameraBufferHeight: Int,
        uprightRotationDegrees: Int,
        pipWidthPx: Float,
        pipHeightPx: Float
    ): Pair<Float, Float> {
        if (cameraBufferWidth <= 0 || cameraBufferHeight <= 0 || pipWidthPx <= 0f || pipHeightPx <= 0f) {
            return 1f to 1f
        }
        val rotatedSwap = (uprightRotationDegrees % 180) != 0
        val camDisplayW = if (rotatedSwap) cameraBufferHeight.toFloat() else cameraBufferWidth.toFloat()
        val camDisplayH = if (rotatedSwap) cameraBufferWidth.toFloat() else cameraBufferHeight.toFloat()
        val camAspect = camDisplayW / camDisplayH
        val pipAspect = pipWidthPx / pipHeightPx
        return if (camAspect > pipAspect) {
            (pipAspect / camAspect).coerceIn(0.1f, 1f) to 1f
        } else {
            1f to (camAspect / pipAspect).coerceIn(0.1f, 1f)
        }
    }

    /**
     * Selects a modest landscape front-camera resolution (short edge 480..720px, prioritizing 4:3
     * and 30 fps support) so PiP avoids square crop loss, HAL portrait swaps, and 4K/12MP overhead.
     */
    fun selectCameraResolution(available: List<CameraSizeOption>): CameraSizeOption {
        val validAll = available.filter { it.width > 0 && it.height > 0 }
        if (validAll.isEmpty()) return CameraSizeOption(640, 480)
        val fpsFiltered = validAll.filter { it.fps30Supported }.ifEmpty { validAll }
        val pool = fpsFiltered.filter { it.width >= it.height }.ifEmpty { fpsFiltered }

        fun score(option: CameraSizeOption): Int {
            val shortEdge = minOf(option.width, option.height)
            val aspect = maxOf(option.width, option.height).toFloat() / shortEdge.toFloat()
            val aspectPenalty = (kotlin.math.abs(aspect - (4f / 3f)) * 1000f).toInt()
            val resolutionPenalty = kotlin.math.abs(shortEdge - 480) * 10
            return aspectPenalty * 100 + resolutionPenalty + (option.width * option.height) / 1000
        }

        val inSweetSpot = pool.filter { minOf(it.width, it.height) in 480..720 }
        if (inSweetSpot.isNotEmpty()) {
            return inSweetSpot.minBy(::score)
        }
        val atLeast480 = pool.filter { minOf(it.width, it.height) >= 480 }
        if (atLeast480.isNotEmpty()) {
            return atLeast480.minBy(::score)
        }
        return pool.maxBy { it.width * it.height }
    }
}
