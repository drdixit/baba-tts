package com.babatts.overlay.capture

import android.content.ContentResolver
import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.pedro.common.AudioCodec
import com.pedro.common.VideoCodec
import com.pedro.library.base.recording.RecordController
import com.pedro.library.util.AndroidMuxerRecordController
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Bridges RootEncoder's [RecordController] to Android 10+ scoped MediaStore video output
 * (`Movies/BabaTTS/BabaTTS_yyyyMMdd_HHmmss.mp4`) using `IS_PENDING` until finalized.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class MediaStoreVideoTarget(
    private val contentResolver: ContentResolver,
    val displayName: String = CaptureConfig.formatRecordingFilename(System.currentTimeMillis())
) : RecordController {

    private val delegate = AndroidMuxerRecordController()
    private var pendingUri: Uri? = null
    private var parcelFd: ParcelFileDescriptor? = null
    @Volatile
    private var hasStartedMuxer = false
    /** Video samples handed to the muxer after it started; 0 means the file has no playable content. */
    @Volatile
    private var videoSamplesAfterStart = 0L
    @Volatile
    private var failed = false
    private var finalized = false
    private var finalizedName: String? = null

    override fun startRecord(
        path: String,
        listener: RecordController.Listener?,
        tracks: RecordController.RecordTracks
    ) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, CaptureConfig.RECORDING_MIME_TYPE)
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_MOVIES}/BabaTTS"
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create MediaStore video entry for $displayName")
        pendingUri = uri

        val pfd = try {
            contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Failed to open FileDescriptor for $uri")
        } catch (e: Exception) {
            deleteQuietly(uri)
            pendingUri = null
            throw e
        }
        parcelFd = pfd
        finalized = false
        finalizedName = null
        hasStartedMuxer = false
        videoSamplesAfterStart = 0L
        failed = false

        val wrappedListener = object : RecordController.Listener {
            override fun onStatusChange(status: RecordController.Status) {
                if (status == RecordController.Status.RECORDING) {
                    hasStartedMuxer = true
                }
                listener?.onStatusChange(status)
            }

            override fun onError(e: Exception?) {
                failed = true
                listener?.onError(e)
            }

            override fun onNewBitrate(bitrate: Long) {
                listener?.onNewBitrate(bitrate)
            }
        }

        try {
            delegate.startRecord(pfd.fileDescriptor, wrappedListener, tracks)
        } catch (e: Exception) {
            finalizeMediaStore()
            throw e
        }
    }

    override fun startRecord(
        fd: FileDescriptor,
        listener: RecordController.Listener?,
        tracks: RecordController.RecordTracks
    ) {
        delegate.startRecord(fd, listener, tracks)
    }

    override fun stopRecord() {
        delegate.stopRecord()
        finalizeMediaStore()
    }

    /** Marks the recording as broken so [finalizeMediaStore] deletes it instead of publishing. */
    fun markFailed() {
        failed = true
    }

    /**
     * Closes the underlying file descriptor and clears `IS_PENDING` if frames were recorded
     * without a write error, or deletes the MediaStore entry otherwise. Safe to call repeatedly;
     * later calls return the cached result of the first one.
     */
    @Synchronized
    fun finalizeMediaStore(): String? {
        if (finalized) return finalizedName
        finalized = true

        try {
            parcelFd?.close()
        } catch (_: Exception) {
        } finally {
            parcelFd = null
        }

        val uri = pendingUri ?: return null
        pendingUri = null

        val publishable = hasStartedMuxer && videoSamplesAfterStart > 0 && !failed
        finalizedName = if (publishable) {
            val updated = try {
                val publishValues = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, publishValues, null, null)
            } catch (_: Exception) {
                0
            }
            if (updated > 0) {
                displayName
            } else {
                deleteQuietly(uri)
                null
            }
        } else {
            deleteQuietly(uri)
            null
        }
        return finalizedName
    }

    private fun deleteQuietly(uri: Uri) {
        try {
            contentResolver.delete(uri, null, null)
        } catch (_: Exception) {
        }
    }

    override fun recordVideo(videoBuffer: ByteBuffer, videoInfo: MediaCodec.BufferInfo) {
        delegate.recordVideo(videoBuffer, videoInfo)
        if (hasStartedMuxer) videoSamplesAfterStart++
    }

    override fun recordAudio(audioBuffer: ByteBuffer, audioInfo: MediaCodec.BufferInfo) {
        delegate.recordAudio(audioBuffer, audioInfo)
    }

    override fun setVideoFormat(videoFormat: MediaFormat) {
        delegate.setVideoFormat(videoFormat)
    }

    override fun setAudioFormat(audioFormat: MediaFormat) {
        delegate.setAudioFormat(audioFormat)
    }

    override fun resetFormats() {
        delegate.resetFormats()
    }

    override fun isRunning(): Boolean = delegate.isRunning()

    override fun isRecording(): Boolean = delegate.isRecording()

    override fun setVideoCodec(videoCodec: VideoCodec) {
        delegate.setVideoCodec(videoCodec)
    }

    override fun setAudioCodec(audioCodec: AudioCodec) {
        delegate.setAudioCodec(audioCodec)
    }

    override fun pauseRecord() {
        delegate.pauseRecord()
    }

    override fun resumeRecord() {
        delegate.resumeRecord()
    }

    override fun updateInfo(videoCodec: VideoCodec, audioCodec: AudioCodec) {
        delegate.updateInfo(videoCodec, audioCodec)
    }

    override fun getVideoCodec(): VideoCodec = delegate.getVideoCodec()

    override fun getAudioCodec(): AudioCodec = delegate.getAudioCodec()

    override fun setRequestKeyFrame(requestKeyFrame: RecordController.RequestKeyFrame?) {
        delegate.setRequestKeyFrame(requestKeyFrame)
    }

    override fun getStatus(): RecordController.Status = delegate.getStatus()
}
