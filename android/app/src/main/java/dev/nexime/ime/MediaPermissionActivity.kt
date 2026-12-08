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

/**
 * Lightweight translucent permission trampoline so [NeximeInputMethodService] can request
 * `READ_MEDIA_IMAGES` (API 33+) or `READ_EXTERNAL_STORAGE` (API <= 32) in-place without
 * navigating the user away from their active chat/editor app.
 */
class MediaPermissionActivity : Activity() {

    private var resultDelivered = false

    companion object {
        private const val REQ_MEDIA_IMAGES = 4108
        private val mainHandler = Handler(Looper.getMainLooper())
        private val callbackLock = Any()

        @Volatile
        private var pendingCallback: ((granted: Boolean, permanentlyDenied: Boolean) -> Unit)? = null

        fun requiredPermission(): String {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
        }

        fun hasFullMediaPermission(context: Context): Boolean {
            return AndroidClipboardStore.hasFullMediaPermission(context)
        }

        fun hasPartialMediaPermissionOnly(context: Context): Boolean {
            return AndroidClipboardStore.hasPartialMediaPermissionOnly(context)
        }

        fun hasMediaPermission(context: Context): Boolean {
            return hasFullMediaPermission(context)
        }

        fun requestMediaPermission(
            context: Context,
            onResult: (granted: Boolean, permanentlyDenied: Boolean) -> Unit
        ): Boolean {
            if (hasMediaPermission(context)) {
                mainHandler.post { onResult(true, false) }
                return true
            }
            synchronized(callbackLock) {
                pendingCallback = onResult
            }
            val intent = Intent(context, MediaPermissionActivity::class.java).apply {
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
        if (hasMediaPermission(this)) {
            finishWithResult(granted = true, permanentlyDenied = false)
            return
        }
        if (savedInstanceState == null) {
            runCatching {
                requestPermissions(arrayOf(requiredPermission()), REQ_MEDIA_IMAGES)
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
        if (requestCode != REQ_MEDIA_IMAGES) return
        val perm = requiredPermission()
        val permIdx = permissions.indexOf(perm)
        val resultGranted = if (permIdx >= 0 && permIdx < grantResults.size) {
            grantResults[permIdx] == PackageManager.PERMISSION_GRANTED
        } else {
            grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        }
        val granted = resultGranted || hasFullMediaPermission(this)
        val partialOnly = !granted && hasPartialMediaPermissionOnly(this)
        val permanentlyDenied = !granted && !partialOnly && !shouldShowRequestPermissionRationale(perm)
        finishWithResult(granted = granted, permanentlyDenied = permanentlyDenied)
    }

    override fun onDestroy() {
        if (!resultDelivered && isFinishing) {
            resultDelivered = true
            deliverResult(granted = hasMediaPermission(this), permanentlyDenied = false)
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
