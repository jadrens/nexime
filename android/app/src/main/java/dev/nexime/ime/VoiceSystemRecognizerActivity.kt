package dev.nexime.ime

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent

/**
 * Lightweight translucent trampoline Activity that invokes the system's exported
 * [RecognizerIntent.ACTION_RECOGNIZE_SPEECH] dialog and returns the recognized transcript list
 * back to [AndroidVoiceInputController] / [NeximeInputMethodService].
 *
 * Why this matters on Chinese Android ROMs (HyperOS / MIUI, ColorOS, OriginOS, MagicOS / HarmonyOS):
 * Many domestic OEM speech engines lock background [android.speech.RecognitionService] binding behind
 * private signature permissions (causing `SpeechRecognizer.ERROR_CLIENT = 5` or silent hangs), yet
 * still expose an exported `ACTION_RECOGNIZE_SPEECH` Activity dialog to all apps.
 */
class VoiceSystemRecognizerActivity : Activity() {

    private var resultDelivered = false

    companion object {
        private const val REQ_SYSTEM_SPEECH = 4109
        private const val EXTRA_LANGUAGE_TAG = "extra_language_tag"
        private val mainHandler = Handler(Looper.getMainLooper())
        private val callbackLock = Any()

        @Volatile
        private var pendingCallback: ((matches: List<String>?, cancelled: Boolean) -> Unit)? = null

        fun isActivityRecognizerAvailable(context: Context): Boolean {
            return runCatching {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                context.packageManager.queryIntentActivities(intent, 0).isNotEmpty()
            }.getOrDefault(false)
        }

        fun launchSystemRecognizer(
            context: Context,
            languageTag: String,
            onResult: (matches: List<String>?, cancelled: Boolean) -> Unit
        ): Boolean {
            if (!isActivityRecognizerAvailable(context)) {
                mainHandler.post { onResult(null, false) }
                return false
            }
            synchronized(callbackLock) {
                pendingCallback = onResult
            }
            val intent = Intent(context, VoiceSystemRecognizerActivity::class.java).apply {
                putExtra(EXTRA_LANGUAGE_TAG, languageTag)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            return runCatching {
                context.startActivity(intent)
                true
            }.getOrElse {
                clearPendingCallback()
                mainHandler.post { onResult(null, false) }
                false
            }
        }

        fun clearPendingCallback() {
            synchronized(callbackLock) {
                pendingCallback = null
            }
        }

        private fun deliverResult(matches: List<String>?, cancelled: Boolean) {
            val cb = synchronized(callbackLock) {
                val current = pendingCallback
                pendingCallback = null
                current
            }
            if (cb != null) {
                mainHandler.post { cb(matches, cancelled) }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        val langTag = intent?.getStringExtra(EXTRA_LANGUAGE_TAG).orEmpty().ifBlank { "zh-CN" }
        val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            putExtra(
                RecognizerIntent.EXTRA_PROMPT,
                if (langTag.startsWith("en", ignoreCase = true)) "Speak now…" else "请说话…"
            )
        }
        runCatching {
            startActivityForResult(speechIntent, REQ_SYSTEM_SPEECH)
        }.onFailure {
            finishWithResult(matches = null, cancelled = false)
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SYSTEM_SPEECH) return
        if (resultCode == RESULT_OK && data != null) {
            val matches = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.filter { it.isNotBlank() }
            finishWithResult(matches = matches, cancelled = false)
        } else {
            finishWithResult(matches = null, cancelled = resultCode == RESULT_CANCELED)
        }
    }

    override fun onDestroy() {
        if (!resultDelivered && isFinishing) {
            resultDelivered = true
            deliverResult(matches = null, cancelled = true)
        }
        super.onDestroy()
    }

    private fun finishWithResult(matches: List<String>?, cancelled: Boolean) {
        if (!resultDelivered) {
            resultDelivered = true
            deliverResult(matches = matches, cancelled = cancelled)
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
