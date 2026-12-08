package dev.nexime.ime

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Lightweight translucent permission trampoline so [NeximeInputMethodService] can request
 * `android.permission.RECORD_AUDIO` in-place without navigating the user away from their app.
 */
class VoicePermissionActivity : Activity() {

    private var resultDelivered = false

    companion object {
        private const val REQ_RECORD_AUDIO = 4107
        private val mainHandler = Handler(Looper.getMainLooper())
        private val callbackLock = Any()

        @Volatile
        private var pendingCallback: ((granted: Boolean, permanentlyDenied: Boolean) -> Unit)? = null

        fun hasAudioPermission(context: Context): Boolean {
            return runCatching {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        }

        fun requestAudioPermission(
            context: Context,
            onResult: (granted: Boolean, permanentlyDenied: Boolean) -> Unit
        ): Boolean {
            if (hasAudioPermission(context)) {
                mainHandler.post { onResult(true, false) }
                return true
            }
            synchronized(callbackLock) {
                pendingCallback = onResult
            }
            val intent = Intent(context, VoicePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            return runCatching {
                context.startActivity(intent)
                true
            }.getOrElse {
                clearPendingCallback()
                mainHandler.post { onResult(false, false) }
                false
            }
        }

        fun clearPendingCallback() {
            synchronized(callbackLock) {
                pendingCallback = null
            }
        }

        private fun deliverResult(granted: Boolean, permanentlyDenied: Boolean) {
            val cb = synchronized(callbackLock) {
                val current = pendingCallback
                pendingCallback = null
                current
            }
            if (cb != null) {
                mainHandler.post { cb(granted, permanentlyDenied) }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (hasAudioPermission(this)) {
            finishWithResult(granted = true, permanentlyDenied = false)
            return
        }
        if (savedInstanceState == null) {
            runCatching {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            }.onFailure {
                finishWithResult(granted = false, permanentlyDenied = false)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_RECORD_AUDIO) return
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        val permanentlyDenied = !granted &&
            !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
        finishWithResult(granted = granted, permanentlyDenied = permanentlyDenied)
    }

    override fun onDestroy() {
        if (!resultDelivered && isFinishing) {
            resultDelivered = true
            deliverResult(granted = hasAudioPermission(this), permanentlyDenied = false)
        }
        super.onDestroy()
    }

    private fun finishWithResult(granted: Boolean, permanentlyDenied: Boolean) {
        if (!resultDelivered) {
            resultDelivered = true
            deliverResult(granted = granted, permanentlyDenied = permanentlyDenied)
        }
        finish()
        suppressTransitionAnimation()
    }

    @Suppress("DEPRECATION")
    private fun suppressTransitionAnimation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }
}
