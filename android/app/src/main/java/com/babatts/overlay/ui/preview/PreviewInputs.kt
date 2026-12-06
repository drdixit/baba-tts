package com.babatts.overlay.ui.preview

import com.babatts.overlay.capture.CameraFacing
import com.babatts.overlay.capture.CameraPipSize
import com.babatts.overlay.capture.CaptureBitrate
import com.babatts.overlay.capture.CaptureMode
import com.babatts.overlay.capture.CaptureOrientation
import com.babatts.overlay.capture.CaptureQuality
import com.babatts.overlay.capture.CaptureStatus
import com.babatts.overlay.capture.FrameFit

/** Pure immutable UI/service snapshot driving both inline and fullscreen stream composition previews. */
data class PreviewInputs(
    val mode: CaptureMode,
    val orientation: CaptureOrientation,
    val quality: CaptureQuality,
    val bitrate: CaptureBitrate,
    val fit: FrameFit,
    val cameraSwitchOn: Boolean,
    val cameraHardware: Boolean,
    val cameraPermission: Boolean,
    val apiSupported: Boolean,
    val cameraSize: CameraPipSize,
    val cameraPosX: Float,
    val cameraPosY: Float,
    val facing: CameraFacing,
    val mirror: Boolean,
    val micEnabled: Boolean,
    val micVolumePercent: Int,
    val micLevel: Float,
    val streamTtsVolumePercent: Int,
    val ttsSpeakingNow: Boolean,
    val captureLaunchInFlight: Boolean,
    val serviceRunning: Boolean,
    val status: CaptureStatus,
    val overlayRunning: Boolean,
    val overlayWillAutoStart: Boolean,
    val bubbleFontSize: String,
    val bubbleFontStyle: String,
    val bubbleThemeIndex: Int,
    val bubbleAnchorX: Int,
    val bubbleAnchorY: Int,
    val bubbleShowMessage: Boolean,
    val lifecycleStarted: Boolean,
    val tabGoLiveActive: Boolean,
    val inlineCollapsed: Boolean,
    val inlineVisibleEnough: Boolean,
    val fullscreenOpen: Boolean,
    val cameraUiEnabled: Boolean,
    val fitUiEnabled: Boolean
) {
    val overlayVisibleInPreview: Boolean
        get() = overlayRunning || overlayWillAutoStart
}
