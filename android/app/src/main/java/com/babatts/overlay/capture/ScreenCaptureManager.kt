package com.babatts.overlay.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.babatts.overlay.capture.youtube.YouTubeLiveApi

/**
 * Coordinates preferences, permissions, MediaProjection intents, and [ScreenCaptureService]
 * commands so [com.babatts.overlay.ui.MainActivity] stays minimal.
 */
object ScreenCaptureManager {

    const val PREFS_NAME = "baba_capture_prefs"
    private const val PREF_MODE = "capture_mode"
    private const val PREF_MIC_ENABLED = "capture_mic_enabled"
    private const val PREF_FRAME_FIT = "capture_frame_fit"
    private const val PREF_ORIENTATION = "capture_orientation"
    private const val PREF_QUALITY = "capture_quality"
    private const val PREF_BITRATE = "capture_bitrate"
    private const val PREF_DUCKING_ENABLED = "capture_ducking_enabled"
    private const val PREF_STREAM_TTS_VOLUME = "capture_stream_tts_volume"
    private const val PREF_YT_SIGNED_IN = "capture_yt_signed_in"
    private const val PREF_YT_CHANNEL_ID = "capture_yt_channel_id"
    private const val PREF_YT_CHANNEL_TITLE = "capture_yt_channel_title"
    private const val PREF_YT_LIVE_STREAM_ID = "capture_yt_live_stream_id"
    private const val PREF_YT_BROADCAST_TITLE = "capture_yt_broadcast_title"
    private const val PREF_YT_BROADCAST_PRIVACY = "capture_yt_broadcast_privacy"

    fun isSupportedApi(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun hasMicPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun loadMode(context: Context): CaptureMode {
        return CaptureMode.fromPref(getPrefs(context).getString(PREF_MODE, CaptureMode.RECORD.prefValue))
    }

    fun saveMode(context: Context, mode: CaptureMode) {
        getPrefs(context).edit().putString(PREF_MODE, mode.prefValue).apply()
    }

    private fun streamKeyStore(context: Context): StreamKeyStore {
        return StreamKeyStore(
            storage = SharedPrefsKeyValueStorage(getPrefs(context)),
            cipher = AndroidKeyStoreStreamKeyCipher
        )
    }

    fun loadStreamKey(context: Context): String {
        return streamKeyStore(context).load()
    }

    fun saveStreamKey(context: Context, keyOrUrl: String) {
        streamKeyStore(context).save(keyOrUrl)
    }

    fun loadMicEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(PREF_MIC_ENABLED, false)
    }

    fun saveMicEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(PREF_MIC_ENABLED, enabled).apply()
    }

    fun loadFrameFit(context: Context): FrameFit {
        return FrameFit.fromPref(getPrefs(context).getString(PREF_FRAME_FIT, FrameFit.FIT.prefValue))
    }

    fun saveFrameFit(context: Context, fit: FrameFit) {
        getPrefs(context).edit().putString(PREF_FRAME_FIT, fit.prefValue).apply()
    }

    fun loadOrientation(context: Context): CaptureOrientation {
        return CaptureOrientation.fromPref(
            getPrefs(context).getString(PREF_ORIENTATION, CaptureConfig.DEFAULT_ORIENTATION.prefValue)
        )
    }

    fun saveOrientation(context: Context, orientation: CaptureOrientation) {
        getPrefs(context).edit().putString(PREF_ORIENTATION, orientation.prefValue).apply()
    }

    fun loadQuality(context: Context): CaptureQuality {
        return CaptureQuality.fromPref(
            getPrefs(context).getString(PREF_QUALITY, CaptureConfig.DEFAULT_QUALITY.prefValue)
        )
    }

    fun saveQuality(context: Context, quality: CaptureQuality) {
        getPrefs(context).edit().putString(PREF_QUALITY, quality.prefValue).apply()
    }

    fun loadBitrate(context: Context): CaptureBitrate {
        return CaptureBitrate.fromPref(
            getPrefs(context).getString(PREF_BITRATE, CaptureConfig.DEFAULT_BITRATE.prefValue)
        )
    }

    fun saveBitrate(context: Context, bitrate: CaptureBitrate) {
        getPrefs(context).edit().putString(PREF_BITRATE, bitrate.prefValue).apply()
    }

    fun loadDuckingEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(PREF_DUCKING_ENABLED, true)
    }

    fun saveDuckingEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(PREF_DUCKING_ENABLED, enabled).apply()
    }

    fun loadStreamTtsVolume(context: Context): Int {
        return getPrefs(context)
            .getInt(PREF_STREAM_TTS_VOLUME, CaptureConfig.DEFAULT_STREAM_TTS_VOLUME)
            .coerceIn(0, 100)
    }

    fun saveStreamTtsVolume(context: Context, volumePercent: Int) {
        val clamped = volumePercent.coerceIn(0, 100)
        getPrefs(context).edit().putInt(PREF_STREAM_TTS_VOLUME, clamped).apply()
        TtsStreamAudioBus.setStreamVolumePercent(clamped)
    }

    fun isYouTubeSignedIn(context: Context): Boolean {
        val prefs = getPrefs(context)
        return prefs.getBoolean(PREF_YT_SIGNED_IN, false) &&
            !prefs.getString(PREF_YT_CHANNEL_ID, "").isNullOrBlank()
    }

    fun saveYouTubeSignIn(context: Context, channelId: String, channelTitle: String) {
        getPrefs(context).edit()
            .putBoolean(PREF_YT_SIGNED_IN, true)
            .putString(PREF_YT_CHANNEL_ID, channelId.trim())
            .putString(PREF_YT_CHANNEL_TITLE, channelTitle.trim())
            .apply()
    }

    fun clearYouTubeSignIn(context: Context) {
        getPrefs(context).edit()
            .putBoolean(PREF_YT_SIGNED_IN, false)
            .remove(PREF_YT_CHANNEL_ID)
            .remove(PREF_YT_CHANNEL_TITLE)
            .remove(PREF_YT_LIVE_STREAM_ID)
            .apply()
    }

    fun loadYouTubeChannelId(context: Context): String {
        return getPrefs(context).getString(PREF_YT_CHANNEL_ID, "").orEmpty()
    }

    fun loadYouTubeChannelTitle(context: Context): String {
        return getPrefs(context).getString(PREF_YT_CHANNEL_TITLE, "").orEmpty()
    }

    fun loadYouTubeLiveStreamId(context: Context): String? {
        return getPrefs(context).getString(PREF_YT_LIVE_STREAM_ID, null)?.takeIf { it.isNotBlank() }
    }

    fun saveYouTubeLiveStreamId(context: Context, streamId: String) {
        getPrefs(context).edit().putString(PREF_YT_LIVE_STREAM_ID, streamId.trim()).apply()
    }

    fun loadBroadcastTitle(context: Context): String {
        return getPrefs(context)
            .getString(PREF_YT_BROADCAST_TITLE, YouTubeLiveApi.DEFAULT_BROADCAST_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?: YouTubeLiveApi.DEFAULT_BROADCAST_TITLE
    }

    fun saveBroadcastTitle(context: Context, title: String) {
        getPrefs(context).edit().putString(PREF_YT_BROADCAST_TITLE, title.trim()).apply()
    }

    fun loadBroadcastPrivacy(context: Context): BroadcastPrivacy {
        return BroadcastPrivacy.fromPref(
            getPrefs(context).getString(PREF_YT_BROADCAST_PRIVACY, BroadcastPrivacy.PUBLIC.apiValue)
        )
    }

    fun saveBroadcastPrivacy(context: Context, privacy: BroadcastPrivacy) {
        getPrefs(context).edit().putString(PREF_YT_BROADCAST_PRIVACY, privacy.apiValue).apply()
    }

    fun createScreenCaptureIntent(context: Context): Intent {
        val manager =
            context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
    }

    fun startCapture(
        context: Context,
        resultCode: Int,
        resultData: Intent,
        mode: CaptureMode,
        micEnabled: Boolean,
        streamUrl: String,
        frameFit: FrameFit = FrameFit.FIT,
        orientation: CaptureOrientation = CaptureConfig.DEFAULT_ORIENTATION,
        quality: CaptureQuality = CaptureConfig.DEFAULT_QUALITY,
        bitrate: CaptureBitrate = CaptureConfig.DEFAULT_BITRATE,
        duckingEnabled: Boolean = true,
        youtubeBroadcastId: String? = null
    ): Boolean {
        // Never start the service without valid consent or on unsupported APIs: the
        // mediaProjection FGS type would throw, or the service could not call startForeground.
        if (!isSupportedApi() || resultCode != android.app.Activity.RESULT_OK) return false
        if (mode.includesStream && streamUrl.isBlank()) return false
        val intent = Intent(context, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_START
            putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, resultData)
            putExtra(ScreenCaptureService.EXTRA_MODE, mode.prefValue)
            putExtra(ScreenCaptureService.EXTRA_MIC_ENABLED, micEnabled)
            putExtra(ScreenCaptureService.EXTRA_STREAM_URL, streamUrl)
            putExtra(ScreenCaptureService.EXTRA_FRAME_FIT, frameFit.prefValue)
            putExtra(ScreenCaptureService.EXTRA_ORIENTATION, orientation.prefValue)
            putExtra(ScreenCaptureService.EXTRA_QUALITY, quality.prefValue)
            putExtra(ScreenCaptureService.EXTRA_BITRATE, bitrate.prefValue)
            putExtra(ScreenCaptureService.EXTRA_DUCKING_ENABLED, duckingEnabled)
            if (!youtubeBroadcastId.isNullOrBlank()) {
                putExtra(ScreenCaptureService.EXTRA_YOUTUBE_BROADCAST_ID, youtubeBroadcastId)
            }
        }
        ContextCompat.startForegroundService(context, intent)
        return true
    }

    fun stopCapture(context: Context) {
        val intent = Intent(context, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        }
        try {
            context.startService(intent)
        } catch (_: IllegalStateException) {
            // Service is already stopped
        }
    }
}
