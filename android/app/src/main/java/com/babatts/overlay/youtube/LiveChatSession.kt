package com.babatts.overlay.youtube

/**
 * The video the app itself is streaming to, so the chat reader can open its chat directly
 * (needed for unlisted streams, which the channel's public live page doesn't show).
 * In-process only and used from the main thread.
 */
object LiveChatSession {
    var videoId: String? = null
        private set

    var onChanged: (() -> Unit)? = null

    fun set(newVideoId: String?) {
        val clean = newVideoId?.trim()?.takeIf { it.isNotEmpty() }
        if (clean == videoId) return
        videoId = clean
        onChanged?.invoke()
    }
}
