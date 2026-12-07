package com.babatts.overlay.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.babatts.overlay.capture.youtube.YouTubeLiveApi

/**
 * Coordinates preferences, permissions, MediaProjection intents, and [ScreenCaptureService]
 * commands so [com.babatts.overlay.ui.MainActivity] stays minimal.
 */
object ScreenCaptureManager {

    const val PREFS_NAME = "baba_capture_prefs"
    private const val PREF_MODE = "capture_mode"
    private const val PREF_MIC_ENABLED = "capture_mic_enabled"
    private const val PREF_MIC_VOLUME = "capture_mic_volume"
    private const val PREF_MIC_NOISE_MODE = "capture_mic_noise_mode"
    private const val PREF_FRAME_FIT = "capture_frame_fit"
    private const val PREF_ORIENTATION = "capture_orientation"
    private const val PREF_QUALITY = "capture_quality"
    private const val PREF_BITRATE = "capture_bitrate"
    private const val PREF_DUCKING_ENABLED = "capture_ducking_enabled"
    private const val PREF_STREAM_TTS_VOLUME = "capture_stream_tts_volume"
    private const val PREF_CAMERA_ENABLED = "capture_camera_enabled"
    private const val PREF_CAMERA_POS_X = "capture_camera_pos_x"
    private const val PREF_CAMERA_POS_Y = "capture_camera_pos_y"
    private const val PREF_CAMERA_SIZE = "capture_camera_size"
    private const val PREF_CAMERA_MIRROR = "capture_camera_mirror"
    private const val PREF_CAMERA_FACING = "capture_camera_facing"
    private const val PREF_YT_SIGNED_IN = "capture_yt_signed_in"
    private const val PREF_YT_CHANNEL_ID = "capture_yt_channel_id"
    private const val PREF_YT_CHANNEL_TITLE = "capture_yt_channel_title"
    private const val PREF_YT_CHANNEL_HANDLE = "capture_yt_channel_handle"
    private const val PREF_YT_CHANNEL_THUMBNAIL = "capture_yt_channel_thumbnail"
    private const val PREF_YT_ACCOUNT_NAME = "capture_yt_account_name"
    private const val PREF_YT_LIVE_STREAM_ID = "capture_yt_live_stream_id"
    private const val PREF_YT_BROADCAST_TITLE = "capture_yt_broadcast_title"
    private const val PREF_YT_BROADCAST_CATEGORY = "capture_yt_broadcast_category"
    private const val PREF_SAVE_COPY = "capture_save_copy"
    private const val PREF_USE_STREAM_KEY = "capture_use_stream_key"
    private const val PREF_YT_BROADCAST_PRIVACY = "capture_yt_broadcast_privacy"

    fun isSupportedApi(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun hasMicPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasCameraPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    @Volatile
    private var cachedCameraFacings: Set<CameraFacing>? = null

    /** The cameras this phone has (front and/or back), read from the camera service. */
    fun cameraFacings(context: Context): Set<CameraFacing> {
        cachedCameraFacings?.let { return it }
        return refreshCameraCache(context)
    }

    /** Like [cameraFacings] but never asks the camera service; safe on the main thread. */
    fun peekCameraFacings(context: Context): Set<CameraFacing> {
        cachedCameraFacings?.let { return it }
        val pm = context.packageManager
        return buildSet {
            if (pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)) add(CameraFacing.FRONT)
            if (pm.hasSystemFeature(PackageManager.FEATURE_CAMERA)) add(CameraFacing.BACK)
        }
    }

    fun hasCamera(context: Context): Boolean = cameraFacings(context).isNotEmpty()

    fun peekCameraAvailable(context: Context): Boolean = peekCameraFacings(context).isNotEmpty()

    /** [wanted] when the phone has it, otherwise the camera it does have; null when it has none. */
    fun resolveCameraFacing(available: Set<CameraFacing>, wanted: CameraFacing): CameraFacing? =
        if (wanted in available) wanted else available.firstOrNull()

    fun refreshCameraCache(context: Context): Set<CameraFacing> {
        return try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return emptySet()
            val result = buildSet {
                for (id in manager.cameraIdList) {
                    when (manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                        CameraCharacteristics.LENS_FACING_FRONT -> add(CameraFacing.FRONT)
                        CameraCharacteristics.LENS_FACING_BACK -> add(CameraFacing.BACK)
                    }
                }
            }
            cachedCameraFacings = result
            result
        } catch (_: Exception) {
            cachedCameraFacings ?: emptySet()
        }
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

    /** "Also save a copy on phone". Falls back to the old three-way mode's "Both". */
    fun loadSaveCopy(context: Context): Boolean {
        val prefs = getPrefs(context)
        // Stored at once: choosing Record overwrites the old mode.
        if (!prefs.contains(PREF_SAVE_COPY)) saveSaveCopy(context, loadMode(context) == CaptureMode.BOTH)
        return prefs.getBoolean(PREF_SAVE_COPY, false)
    }

    fun saveSaveCopy(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(PREF_SAVE_COPY, enabled).apply()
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

    /** Copies the saved microphone settings into [MicAudioControls]. */
    fun applySavedMicAudio(context: Context) {
        val prefs = getPrefs(context)
        MicAudioControls.setVolumePercent(prefs.getInt(PREF_MIC_VOLUME, MicAudioControls.DEFAULT_VOLUME))
        MicAudioControls.noiseMode = MicNoiseMode.fromPref(prefs.getString(PREF_MIC_NOISE_MODE, null))
    }

    fun saveMicVolume(context: Context, percent: Int) {
        MicAudioControls.setVolumePercent(percent)
        getPrefs(context).edit().putInt(PREF_MIC_VOLUME, MicAudioControls.volumePercent).apply()
    }

    fun saveMicNoiseMode(context: Context, mode: MicNoiseMode) {
        MicAudioControls.noiseMode = mode
        getPrefs(context).edit().putString(PREF_MIC_NOISE_MODE, mode.prefValue).apply()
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

    fun loadCameraEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(PREF_CAMERA_ENABLED, false)
    }

    fun saveCameraEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(PREF_CAMERA_ENABLED, enabled).apply()
    }

    fun loadCameraSize(context: Context): CameraPipSize {
        return CameraPipSize.fromPref(
            getPrefs(context).getString(PREF_CAMERA_SIZE, CaptureConfig.DEFAULT_CAMERA_SIZE.prefValue)
        )
    }

    fun saveCameraSize(context: Context, size: CameraPipSize) {
        getPrefs(context).edit().putString(PREF_CAMERA_SIZE, size.prefValue).apply()
    }

    fun loadCameraPosX(context: Context): Float {
        return getPrefs(context)
            .getFloat(PREF_CAMERA_POS_X, CaptureConfig.DEFAULT_CAMERA_POS_X)
            .coerceIn(0f, 1f)
    }

    fun loadCameraPosY(context: Context): Float {
        return getPrefs(context)
            .getFloat(PREF_CAMERA_POS_Y, CaptureConfig.DEFAULT_CAMERA_POS_Y)
            .coerceIn(0f, 1f)
    }

    fun saveCameraPosition(context: Context, posX: Float, posY: Float) {
        getPrefs(context).edit()
            .putFloat(PREF_CAMERA_POS_X, posX.coerceIn(0f, 1f))
            .putFloat(PREF_CAMERA_POS_Y, posY.coerceIn(0f, 1f))
            .apply()
    }

    fun loadCameraMirror(context: Context): Boolean {
        return getPrefs(context).getBoolean(PREF_CAMERA_MIRROR, CaptureConfig.DEFAULT_CAMERA_MIRROR)
    }

    fun saveCameraMirror(context: Context, mirror: Boolean) {
        getPrefs(context).edit().putBoolean(PREF_CAMERA_MIRROR, mirror).apply()
    }

    fun loadCameraFacing(context: Context): CameraFacing =
        CameraFacing.fromPref(getPrefs(context).getString(PREF_CAMERA_FACING, null))

    fun saveCameraFacing(context: Context, facing: CameraFacing) {
        getPrefs(context).edit().putString(PREF_CAMERA_FACING, facing.prefValue).apply()
    }

    internal fun resolveUseStreamKey(
        explicitPref: Boolean?,
        isSignedIn: Boolean,
        hasStreamKey: Boolean
    ): Boolean = explicitPref ?: (!isSignedIn && hasStreamKey)

    internal fun shouldStreamWithSignedInChannel(
        useStreamKey: Boolean,
        isSignedIn: Boolean
    ): Boolean = !useStreamKey && isSignedIn

    fun loadUseStreamKey(context: Context): Boolean {
        val prefs = getPrefs(context)
        val explicit = if (prefs.contains(PREF_USE_STREAM_KEY)) {
            prefs.getBoolean(PREF_USE_STREAM_KEY, false)
        } else {
            null
        }
        return resolveUseStreamKey(
            explicitPref = explicit,
            isSignedIn = isYouTubeSignedIn(context),
            hasStreamKey = loadStreamKey(context).isNotBlank()
        )
    }

    fun saveUseStreamKey(context: Context, enabled: Boolean) {
        getPrefs(context).edit { putBoolean(PREF_USE_STREAM_KEY, enabled) }
    }

    fun isYouTubeSignedIn(context: Context): Boolean {
        val prefs = getPrefs(context)
        return prefs.getBoolean(PREF_YT_SIGNED_IN, false) &&
            !prefs.getString(PREF_YT_CHANNEL_ID, "").isNullOrBlank()
    }

    fun saveYouTubeSignIn(
        context: Context,
        channelId: String,
        channelTitle: String,
        accountName: String? = null,
        channelHandle: String = "",
        channelThumbnailUrl: String = ""
    ) {
        val channelChanged = loadYouTubeChannelId(context) != channelId.trim()
        getPrefs(context).edit()
            // A reusable live stream belongs to one channel.
            .apply { if (channelChanged) remove(PREF_YT_LIVE_STREAM_ID) }
            .putString(PREF_YT_ACCOUNT_NAME, accountName?.takeIf { it.isNotBlank() })
            .putBoolean(PREF_YT_SIGNED_IN, true)
            .putString(PREF_YT_CHANNEL_ID, channelId.trim())
            .putString(PREF_YT_CHANNEL_TITLE, channelTitle.trim())
            .putString(PREF_YT_CHANNEL_HANDLE, channelHandle.trim())
            .putString(PREF_YT_CHANNEL_THUMBNAIL, channelThumbnailUrl.trim())
            .apply()
    }

    fun clearYouTubeSignIn(context: Context) {
        getPrefs(context).edit()
            .putBoolean(PREF_YT_SIGNED_IN, false)
            .remove(PREF_YT_CHANNEL_ID)
            .remove(PREF_YT_CHANNEL_TITLE)
            .remove(PREF_YT_CHANNEL_HANDLE)
            .remove(PREF_YT_CHANNEL_THUMBNAIL)
            .remove(PREF_YT_ACCOUNT_NAME)
            .remove(PREF_YT_LIVE_STREAM_ID)
            .apply()
    }

    /** Google account chosen at sign-in, when reported by older Play Services builds. */
    fun loadYouTubeAccountName(context: Context): String? {
        return getPrefs(context).getString(PREF_YT_ACCOUNT_NAME, null)?.takeIf { it.isNotBlank() }
    }

    fun loadYouTubeChannelId(context: Context): String {
        return getPrefs(context).getString(PREF_YT_CHANNEL_ID, "").orEmpty()
    }

    fun loadYouTubeChannelTitle(context: Context): String {
        return getPrefs(context).getString(PREF_YT_CHANNEL_TITLE, "").orEmpty()
    }

    fun loadYouTubeChannelHandle(context: Context): String {
        return getPrefs(context).getString(PREF_YT_CHANNEL_HANDLE, "").orEmpty()
    }

    fun loadYouTubeChannelThumbnail(context: Context): String {
        return getPrefs(context).getString(PREF_YT_CHANNEL_THUMBNAIL, "").orEmpty()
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

    fun loadBroadcastCategory(context: Context): BroadcastCategory =
        BroadcastCategory.fromPref(getPrefs(context).getString(PREF_YT_BROADCAST_CATEGORY, null))

    fun saveBroadcastCategory(context: Context, category: BroadcastCategory) {
        getPrefs(context).edit().putString(PREF_YT_BROADCAST_CATEGORY, category.id).apply()
    }

    /** Channel ID of the signed-in YouTube account, or empty when signed out. */
    fun signedInChannelId(context: Context): String =
        if (isYouTubeSignedIn(context)) loadYouTubeChannelId(context) else ""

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
        youtubeBroadcastId: String? = null,
        broadcastCreatedByApp: Boolean = false,
        cameraEnabled: Boolean = false,
        cameraSize: CameraPipSize = CaptureConfig.DEFAULT_CAMERA_SIZE,
        cameraPosX: Float = CaptureConfig.DEFAULT_CAMERA_POS_X,
        cameraPosY: Float = CaptureConfig.DEFAULT_CAMERA_POS_Y,
        cameraMirror: Boolean = CaptureConfig.DEFAULT_CAMERA_MIRROR,
        cameraFacing: CameraFacing = CameraFacing.FRONT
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
            putExtra(ScreenCaptureService.EXTRA_CAMERA_ENABLED, cameraEnabled)
            putExtra(ScreenCaptureService.EXTRA_CAMERA_SIZE, cameraSize.prefValue)
            putExtra(ScreenCaptureService.EXTRA_CAMERA_POS_X, cameraPosX.coerceIn(0f, 1f))
            putExtra(ScreenCaptureService.EXTRA_CAMERA_POS_Y, cameraPosY.coerceIn(0f, 1f))
            putExtra(ScreenCaptureService.EXTRA_CAMERA_MIRROR, cameraMirror)
            putExtra(ScreenCaptureService.EXTRA_CAMERA_FACING, cameraFacing.prefValue)
            if (!youtubeBroadcastId.isNullOrBlank()) {
                putExtra(ScreenCaptureService.EXTRA_YOUTUBE_BROADCAST_ID, youtubeBroadcastId)
                putExtra(ScreenCaptureService.EXTRA_BROADCAST_CREATED_BY_APP, broadcastCreatedByApp)
            }
        }
        ContextCompat.startForegroundService(context, intent)
        return true
    }

    fun updateCameraConfig(
        context: Context,
        enabled: Boolean,
        size: CameraPipSize,
        posX: Float,
        posY: Float,
        mirror: Boolean,
        facing: CameraFacing
    ) {
        if (!isSupportedApi()) return
        val intent = Intent(context, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_UPDATE_CAMERA
            putExtra(ScreenCaptureService.EXTRA_CAMERA_ENABLED, enabled)
            putExtra(ScreenCaptureService.EXTRA_CAMERA_SIZE, size.prefValue)
            putExtra(ScreenCaptureService.EXTRA_CAMERA_POS_X, posX.coerceIn(0f, 1f))
            putExtra(ScreenCaptureService.EXTRA_CAMERA_POS_Y, posY.coerceIn(0f, 1f))
            putExtra(ScreenCaptureService.EXTRA_CAMERA_MIRROR, mirror)
            putExtra(ScreenCaptureService.EXTRA_CAMERA_FACING, facing.prefValue)
        }
        try {
            context.startService(intent)
        } catch (_: IllegalStateException) {
            // Capture service is not currently running
        }
    }

    fun updateMicEnabled(context: Context, enabled: Boolean, requestId: Long) {
        if (!isSupportedApi()) return
        val intent = Intent(context, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_UPDATE_MIC
            putExtra(ScreenCaptureService.EXTRA_MIC_ENABLED, enabled)
            putExtra(ScreenCaptureService.EXTRA_MIC_REQUEST_ID, requestId)
        }
        try {
            context.startService(intent)
        } catch (_: IllegalStateException) {
            // Capture service is not currently running
        }
    }

    /** [endBroadcast] also ends an existing broadcast the user picked; app-created ones always end. */
    fun stopCapture(context: Context, endBroadcast: Boolean = false) {
        val intent = Intent(context, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
            putExtra(ScreenCaptureService.EXTRA_END_BROADCAST, endBroadcast)
        }
        try {
            context.startService(intent)
        } catch (_: IllegalStateException) {
            // Service is already stopped
        }
    }
}
