package com.babatts.overlay.capture

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide speaking state shared between [com.babatts.overlay.service.FloatingOverlayService]
 * and [DuckingAudioSource] so game audio ducks cleanly while Baba TTS is actively speaking.
 */
object TtsSpeakingState {

    private val speaking = AtomicBoolean(false)

    @Volatile
    var defaultTtsEnginePackage: String? = null

    fun isSpeaking(): Boolean = speaking.get()

    fun setSpeaking(active: Boolean) {
        speaking.set(active)
    }
}
