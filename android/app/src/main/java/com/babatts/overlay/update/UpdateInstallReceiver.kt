package com.babatts.overlay.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Handler
import android.os.Looper
import androidx.core.content.IntentCompat
import com.babatts.overlay.R

/**
 * Gets the installer's answer for an update started by [AppUpdater.install]. Not exported: only
 * the PendingIntent this app hands to the installer can reach it.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm == null) UpdateEvents.fail(R.string.update_error_install)
                else UpdateEvents.confirm(confirm)
            }
            // Android stops the app to replace it; the user opens the new version themselves.
            PackageInstaller.STATUS_SUCCESS -> Unit
            // The user said no on Android's own screen; nothing to report.
            PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
            // A different signing key shows up as a conflict with the installed app.
            PackageInstaller.STATUS_FAILURE_CONFLICT -> UpdateEvents.fail(R.string.update_error_signature)
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> UpdateEvents.fail(R.string.update_error_incompatible)
            PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateEvents.fail(R.string.update_error_storage)
            else -> UpdateEvents.fail(R.string.update_error_install)
        }
    }
}

/**
 * Hands installer events to the visible screen. Android blocks activity starts from the
 * background, so when no screen is showing, the latest event waits until one starts.
 */
object UpdateEvents {
    interface Listener {
        /** Show Android's install confirm screen. */
        fun onUpdateConfirm(intent: Intent)
        fun onUpdateFailure(messageRes: Int)
    }

    private val main = Handler(Looper.getMainLooper())
    private var listener: Listener? = null
    private var pendingConfirm: Intent? = null
    private var pendingFailure: Int? = null

    fun confirm(intent: Intent) {
        main.post {
            pendingFailure = null
            listener?.onUpdateConfirm(intent) ?: run { pendingConfirm = intent }
        }
    }

    fun fail(messageRes: Int) {
        main.post {
            pendingConfirm = null
            listener?.onUpdateFailure(messageRes) ?: run { pendingFailure = messageRes }
        }
    }

    /** Main thread only. */
    fun attach(l: Listener) {
        listener = l
        pendingConfirm?.let {
            pendingConfirm = null
            l.onUpdateConfirm(it)
        }
        pendingFailure?.let {
            pendingFailure = null
            l.onUpdateFailure(it)
        }
    }

    /** Main thread only. */
    fun detach(l: Listener) {
        if (listener === l) listener = null
    }
}
