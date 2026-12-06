package com.babatts.overlay.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Handler
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.babatts.overlay.R
import com.babatts.overlay.databinding.DialogYoutubeChannelSheetBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Renders the connected YouTube channel avatar/monogram and presents the Material 3
 * channel-switcher BottomSheet ([show]).
 */
object YouTubeChannelSheet {

    private const val MAX_AVATAR_BYTES = 256 * 1024
    private const val AVATAR_DIR = "yt_avatars"

    private val memoryCache = LruCache<String, Bitmap>(8)
    private val cacheGeneration = AtomicLong(0L)
    private val inFlightLock = Any()
    private val inFlightWaiters = HashMap<String, MutableList<(Bitmap?) -> Unit>>()

    private val avatarExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "yt-avatar-loader").apply { isDaemon = true }
    }
    private val avatarClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        // Block HTTPS -> HTTP downgrades while allowing CDN HTTPS redirects.
        .followSslRedirects(false)
        .build()

    fun formatSubtitle(context: Context, handle: String, needsReconnect: Boolean): String = when {
        needsReconnect -> context.getString(R.string.capture_yt_subtitle_reconnect)
        handle.isNotBlank() -> context.getString(R.string.capture_yt_subtitle_channel_handle, handle)
        else -> context.getString(R.string.capture_yt_subtitle_channel)
    }

    fun applyStatusPill(context: Context, pill: TextView, needsReconnect: Boolean) {
        if (needsReconnect) {
            pill.setText(R.string.capture_yt_status_reconnect)
            pill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.baba_warning_bg))
            pill.setTextColor(ContextCompat.getColor(context, R.color.baba_warning_text))
        } else {
            pill.setText(R.string.capture_yt_status_connected)
            pill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.baba_green_soft))
            pill.setTextColor(ContextCompat.getColor(context, R.color.baba_green_text))
        }
    }

    fun bindAvatar(
        context: Context,
        avatarView: ImageView,
        monogramView: TextView,
        channelTitle: String,
        thumbnailUrl: String,
        mainHandler: Handler
    ) {
        val letter = channelTitle.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "Y"
        monogramView.text = letter

        val cleanUrl = thumbnailUrl.trim().takeIf { it.startsWith("https://", ignoreCase = true) }
        if (cleanUrl == null) {
            avatarView.tag = null
            avatarView.setImageDrawable(null)
            avatarView.visibility = View.GONE
            monogramView.visibility = View.VISIBLE
            return
        }

        avatarView.tag = cleanUrl
        memoryCache.get(cleanUrl)?.let { cached ->
            avatarView.setImageBitmap(cached)
            avatarView.visibility = View.VISIBLE
            monogramView.visibility = View.GONE
            return
        }

        avatarView.setImageDrawable(null)
        avatarView.visibility = View.GONE
        monogramView.visibility = View.VISIBLE

        val appContext = context.applicationContext
        val genAtRequest = cacheGeneration.get()
        val applyBitmap: (Bitmap?) -> Unit = { bmp ->
            mainHandler.post {
                if (bmp == null || cacheGeneration.get() != genAtRequest || avatarView.tag != cleanUrl) {
                    return@post
                }
                avatarView.setImageBitmap(bmp)
                avatarView.visibility = View.VISIBLE
                monogramView.visibility = View.GONE
            }
        }

        val shouldFetch = synchronized(inFlightLock) {
            if (cacheGeneration.get() != genAtRequest) return
            val waiters = inFlightWaiters[cleanUrl]
            if (waiters != null) {
                waiters.add(applyBitmap)
                false
            } else {
                inFlightWaiters[cleanUrl] = mutableListOf(applyBitmap)
                true
            }
        }
        if (!shouldFetch) return

        try {
            avatarExecutor.execute {
                val bmp = loadOrFetchBitmap(appContext, cleanUrl, genAtRequest)
                val callbacks = synchronized(inFlightLock) {
                    if (cacheGeneration.get() == genAtRequest) {
                        inFlightWaiters.remove(cleanUrl).orEmpty()
                    } else {
                        emptyList()
                    }
                }
                callbacks.forEach { it(bmp) }
            }
        } catch (_: Exception) {
            synchronized(inFlightLock) {
                inFlightWaiters.remove(cleanUrl)
            }
        }
    }

    fun clearAvatarCache(context: Context) {
        synchronized(inFlightLock) {
            cacheGeneration.incrementAndGet()
            memoryCache.evictAll()
            inFlightWaiters.clear()
        }
        val appContext = context.applicationContext
        try {
            avatarExecutor.execute {
                try {
                    File(appContext.cacheDir, AVATAR_DIR).deleteRecursively()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    fun show(
        context: Context,
        inflater: LayoutInflater,
        channelTitle: String,
        channelHandle: String,
        thumbnailUrl: String,
        needsReconnect: Boolean,
        mainHandler: Handler,
        onSwitchChannel: () -> Unit,
        onUseStreamKey: () -> Unit,
        onSignOut: () -> Unit,
        onDismissed: () -> Unit = {}
    ): BottomSheetDialog {
        val sheetBinding = DialogYoutubeChannelSheetBinding.inflate(inflater)
        sheetBinding.sheetYtChannelTitle.text = channelTitle.ifBlank {
            context.getString(R.string.capture_yt_subtitle_channel)
        }
        sheetBinding.sheetYtChannelSubtitle.text = formatSubtitle(context, channelHandle, needsReconnect)
        applyStatusPill(context, sheetBinding.sheetYtStatusPill, needsReconnect)
        bindAvatar(
            context = context,
            avatarView = sheetBinding.sheetYtAvatar,
            monogramView = sheetBinding.sheetYtMonogram,
            channelTitle = channelTitle,
            thumbnailUrl = thumbnailUrl,
            mainHandler = mainHandler
        )

        val baseBottomPad = sheetBinding.sheetContent.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(sheetBinding.root) { _, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            sheetBinding.sheetContent.setPadding(
                sheetBinding.sheetContent.paddingLeft,
                sheetBinding.sheetContent.paddingTop,
                sheetBinding.sheetContent.paddingRight,
                baseBottomPad + navBottom
            )
            insets
        }

        val dialog = BottomSheetDialog(context)
        dialog.setContentView(sheetBinding.root)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheet ->
                sheet.setBackgroundColor(Color.TRANSPARENT)
                BottomSheetBehavior.from(sheet).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                }
            }
        }
        dialog.setOnDismissListener {
            sheetBinding.sheetYtAvatar.tag = null
            onDismissed()
        }

        var actionHandled = false
        sheetBinding.rowYtSwitchChannel.setOnClickListener {
            if (actionHandled) return@setOnClickListener
            actionHandled = true
            dialog.dismiss()
            onSwitchChannel()
        }
        sheetBinding.rowYtUseStreamKey.setOnClickListener {
            if (actionHandled) return@setOnClickListener
            actionHandled = true
            dialog.dismiss()
            onUseStreamKey()
        }
        sheetBinding.rowYtSignOut.setOnClickListener {
            if (actionHandled) return@setOnClickListener
            actionHandled = true
            dialog.dismiss()
            onSignOut()
        }

        dialog.show()
        return dialog
    }

    private fun loadOrFetchBitmap(appContext: Context, url: String, genAtRequest: Long): Bitmap? {
        if (cacheGeneration.get() != genAtRequest) return null
        val dir = File(appContext.cacheDir, AVATAR_DIR)
        val file = File(dir, "${sha256Hex(url)}.img")
        if (file.isFile && file.length() in 1..MAX_AVATAR_BYTES) {
            BitmapFactory.decodeFile(file.absolutePath)?.let { bmp ->
                if (cacheGeneration.get() == genAtRequest) {
                    memoryCache.put(url, bmp)
                    return bmp
                }
                return null
            }
        }
        return try {
            val req = Request.Builder().url(url).get().build()
            avatarClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                val bytes = res.body?.byteStream()?.use { input ->
                    val buf = ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        total += n
                        if (total > MAX_AVATAR_BYTES) return null
                        buf.write(chunk, 0, n)
                    }
                    buf.toByteArray()
                } ?: return null
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
                synchronized(inFlightLock) {
                    if (cacheGeneration.get() != genAtRequest) return null
                    memoryCache.put(url, bmp)
                }
                try {
                    if (dir.exists() || dir.mkdirs()) {
                        file.writeBytes(bytes)
                    }
                } catch (_: Exception) {
                    // Best-effort disk cache; keep decoded bitmap in memory.
                }
                bmp
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
