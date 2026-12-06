package com.babatts.overlay.capture.youtube

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.babatts.overlay.ui.MainActivity

/**
 * Receives Google's sign-in answer from the external browser and forwards it to [MainActivity].
 * Only the answer to the sign-in this app started (same state) is forwarded; anything else is
 * dropped quietly.
 */
class YouTubeAuthRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val data = intent?.data
        if (YouTubeAuthHelper.isAnswerToPendingSignIn(this, data)) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .setAction(MainActivity.ACTION_YOUTUBE_AUTH_REDIRECT)
                    .setData(data)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
            )
        }
        finish()
    }
}
