package dev.nexime.ime

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceInputRealWorldFixesTest {

    @Test
    fun nativeTimeoutCommitsLastPartialWithoutRemovingItFirst() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val edits = mutableListOf<String>()
        val controller = AndroidVoiceInputController(
            app, {}, { text, _ -> edits += "commit:$text" }, { _, _ -> },
            onPartialComposingText = { edits += "compose:$it" }
        )
        try {
            controller.activeSessionId = 42L
            val listener = controller.createRecognitionListener(42L, "zh-CN", false) { true }
            val partial = android.os.Bundle().apply {
                putStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("还在这里"))
            }
            listener.onPartialResults(partial)
            listener.onError(android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            listener.onError(android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT)

            assertEquals(listOf("compose:还在这里", "commit:还在这里"), edits)
            assertFalse(controller.hasActivePartialComposing)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun voiceFinalReplacesTheComposingSpanWithOneEditorOperation() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val lifecycle = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        val service = lifecycle.get()
        try {
            val edits = mutableListOf<String>()
            val connection = object : BaseInputConnection(EditText(app), true) {
                override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                    edits += "compose:$text"
                    return true
                }

                override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence = "Done.hello".takeLast(n)

                override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                    edits += "commit:$text"
                    return true
                }
            }
            android.inputmethodservice.InputMethodService::class.java
                .getDeclaredField("mStartedInputConnection")
                .apply { isAccessible = true }
                .set(service, connection)
            service.updateVoiceEditorComposing("hello")
            service.commitVoiceTranscript("hello", "en-US")

            assertEquals(listOf("compose:hello", "commit: Hello"), edits)
            assertNull(service.voiceEditorComposing)
            assertEquals(" Hello", service.lastVoiceCommittedExact)
        } finally {
            lifecycle.destroy()
        }
    }

    @Test
    fun spaceReleasePreservesPendingRecognitionAndIgnoresLateReady() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val controller = AndroidVoiceInputController(app, {}, { _, _ -> }, { _, _ -> })
        try {
            controller.activeSessionId = 42L
            controller.emitState(controller.state.copy(status = VoiceStatus.PROCESSING))
            controller.stopListening()
            val listener = controller.createRecognitionListener(42L, "zh-CN", false) { true }
            listener.onReadyForSpeech(null)

            assertEquals(VoiceStatus.PROCESSING, controller.state.status)
            assertEquals(42L, controller.activeSessionId)
            assertTrue(controller.userRequestedStop)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun sameEditorRestartKeepsVoiceAndSpaceFailureOpensVoicePanel() {
        val lifecycle = Robolectric.buildService(NeximeInputMethodService::class.java).create()
        val service = lifecycle.get()
        val editor = EditorInfo().apply { inputType = android.text.InputType.TYPE_CLASS_TEXT }
        try {
            service.overlayPanel = NeximeOverlayPanel.VOICE
            service.onStartInput(editor, true)
            assertEquals(NeximeOverlayPanel.VOICE, service.overlayPanel)

            service.onStartInput(editor, false)
            assertEquals(NeximeOverlayPanel.NONE, service.overlayPanel)
            service.spaceVoiceSession = SpaceVoiceSession.HELD
            service.currentLayer = NeximeLayer.SYMBOL_1
            service.onStartInput(editor, true)
            assertEquals(SpaceVoiceSession.HELD, service.spaceVoiceSession)
            assertEquals(NeximeLayer.SYMBOL_1, service.currentLayer)
            assertEquals(NeximeOverlayPanel.NONE, service.overlayPanel)

            service.spaceVoiceSession = SpaceVoiceSession.FINISHING
            service.updateSpaceVoiceSession(VoiceStatus.ERROR)
            assertEquals(NeximeOverlayPanel.VOICE, service.overlayPanel)
            assertEquals(SpaceVoiceSession.NONE, service.spaceVoiceSession)
        } finally {
            lifecycle.destroy()
        }
    }

    @Test
    fun `VoiceAsrConfig infers provider URL when user pastes API key into blank BaseUrl in AUTO mode`() {
        val emptyBoth = VoiceAsrConfig(
            backendMode = VoiceAsrConfig.BACKEND_AUTO,
            baseUrl = "",
            apiKey = "",
            model = VoiceAsrConfig.DEFAULT_MODEL
        )
        assertFalse(emptyBoth.isConfigured())
        assertFalse(emptyBoth.shouldUseApi(systemRecognizerAvailable = true))

        val siliconKeyOnly = VoiceAsrConfig(
            backendMode = VoiceAsrConfig.BACKEND_AUTO,
            baseUrl = "",
            apiKey = "sk-siliconflow-demo",
            model = VoiceAsrConfig.DEFAULT_MODEL
        )
        assertTrue(siliconKeyOnly.isConfigured())
        assertTrue(siliconKeyOnly.shouldUseApi(systemRecognizerAvailable = true))
        assertEquals(
            "https://api.siliconflow.cn/v1/audio/transcriptions",
            siliconKeyOnly.resolvedEndpointUrl()
        )

        val groqKeyOnly = VoiceAsrConfig(
            backendMode = VoiceAsrConfig.BACKEND_AUTO,
            baseUrl = "",
            apiKey = "gsk_demo_key_123",
            model = "whisper-large-v3-turbo"
        )
        assertEquals(
            "https://api.groq.com/openai/v1/audio/transcriptions",
            groqKeyOnly.resolvedEndpointUrl()
        )

        val openaiKeyOnly = VoiceAsrConfig(
            backendMode = VoiceAsrConfig.BACKEND_AUTO,
            baseUrl = "",
            apiKey = "sk-proj-demo",
            model = "whisper-1"
        )
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            openaiKeyOnly.resolvedEndpointUrl()
        )
    }

    @Test
    fun `findAllUsableRecognitionServiceComponents prioritizes domestic or offline services ahead of Google`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = shadowOf(app.packageManager)

        val googleComp = ComponentName("com.google.android.tts", "com.google.android.tts.RecognitionServiceImpl")
        val sherpaComp = ComponentName("org.k2fsa.sherpa.onnx", "org.k2fsa.sherpa.onnx.SherpaRecognitionService")
        val lockedOemComp = ComponentName("com.xiaomi.mibrain.speech", "com.xiaomi.mibrain.OemPrivateService")

        pm.addOrUpdateService(
            ServiceInfo().apply {
                packageName = googleComp.packageName
                name = googleComp.className
                exported = true
                permission = "android.permission.BIND_RECOGNITION_SERVICE"
            }
        )
        pm.addIntentFilterForService(googleComp, IntentFilter(RecognitionService.SERVICE_INTERFACE))

        pm.addOrUpdateService(
            ServiceInfo().apply {
                packageName = sherpaComp.packageName
                name = sherpaComp.className
                exported = true
                permission = "android.permission.BIND_RECOGNITION_SERVICE"
            }
        )
        pm.addIntentFilterForService(sherpaComp, IntentFilter(RecognitionService.SERVICE_INTERFACE))

        // Private signature-gated OEM component must be rejected
        pm.addOrUpdateService(
            ServiceInfo().apply {
                packageName = lockedOemComp.packageName
                name = lockedOemComp.className
                exported = true
                permission = "com.xiaomi.permission.PRIVATE_SPEECH"
            }
        )
        pm.addIntentFilterForService(lockedOemComp, IntentFilter(RecognitionService.SERVICE_INTERFACE))

        val components = AndroidVoiceInputController.findAllUsableRecognitionServiceComponents(app)
        assertEquals(listOf(sherpaComp, googleComp), components)
    }

    @Test
    fun `AndroidVoiceInputController cascades to ACTION_RECOGNIZE_SPEECH Activity when no RecognitionService exists`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = shadowOf(app.packageManager)
        val recognizerActivity = ComponentName("com.vendor.speech", "com.vendor.speech.RecognizerDialogActivity")
        pm.addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = recognizerActivity.packageName
                name = recognizerActivity.className
                exported = true
            }
        )
        pm.addIntentFilterForActivity(recognizerActivity, IntentFilter(RecognizerIntent.ACTION_RECOGNIZE_SPEECH))

        var systemPromptStarted = false
        var committedText = ""
        val controller = AndroidVoiceInputController(
            context = app,
            onStateChanged = {},
            onCommitTranscript = { text, _ -> committedText = text },
            onReplaceLastCommitted = { _, _ -> },
            onSystemPromptStarted = { systemPromptStarted = true }
        )
        try {
            controller.updateAsrConfig(VoiceAsrConfig(backendMode = VoiceAsrConfig.BACKEND_SYSTEM))
            controller.startListening { true }
            assertTrue("Expected VoiceSystemRecognizerActivity cascade to launch", systemPromptStarted)
            assertTrue(controller.isAwaitingSystemPrompt())

            val startedIntent = shadowOf(app).nextStartedActivity
            assertNotNull("Expected VoiceSystemRecognizerActivity intent", startedIntent)
            assertEquals(VoiceSystemRecognizerActivity::class.java.name, startedIntent.component?.className)

            // Drive VoiceSystemRecognizerActivity lifecycle and simulate RESULT_OK speech result
            val actController = Robolectric.buildActivity(VoiceSystemRecognizerActivity::class.java, startedIntent).setup()
            val activity = actController.get()
            val speechDialogIntent = shadowOf(activity).nextStartedActivityForResult
            assertNotNull("Expected ACTION_RECOGNIZE_SPEECH startActivityForResult", speechDialogIntent)
            assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, speechDialogIntent.intent.action)

            val resultData = Intent().apply {
                putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("今天天气真不错 感叹号"))
            }
            shadowOf(activity).receiveResult(speechDialogIntent.intent, Activity.RESULT_OK, resultData)
            shadowOf(android.os.Looper.getMainLooper()).idle()

            assertFalse(controller.isAwaitingSystemPrompt())
            assertEquals("今天天气真不错 感叹号", committedText)
            assertEquals("今天天气真不错！", controller.state.lastCommittedText)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `late microphone permission result cannot restart a released voice hold`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        var resumedWhileHidden = false
        val controller = AndroidVoiceInputController(
            context = app,
            onStateChanged = {},
            onCommitTranscript = { _, _ -> },
            onReplaceLastCommitted = { _, _ -> },
            onPermissionGrantedWhileHidden = { resumedWhileHidden = true }
        )
        try {
            controller.updateAsrConfig(VoiceAsrConfig.freeSenseVoiceFallback())
            controller.startListening { false }
            assertEquals(VoiceStatus.REQUESTING_PERMISSION, controller.state.status)
            val intent = shadowOf(app).nextStartedActivity
            assertEquals(VoicePermissionActivity::class.java.name, intent.component?.className)
            val activity = Robolectric.buildActivity(VoicePermissionActivity::class.java, intent).create().get()
            val request = shadowOf(activity).lastRequestedPermission
            shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
            activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED))
            assertEquals(VoiceStatus.REQUESTING_PERMISSION, controller.state.status)
            controller.stopListening()
            assertEquals(VoiceStatus.IDLE, controller.state.status)
            shadowOf(android.os.Looper.getMainLooper()).idle()

            assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
            assertEquals(VoiceStatus.IDLE, controller.state.status)
            assertFalse(resumedWhileHidden)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `permission grant resume survives onWindowShown followed immediately by onStartInputView and flushes deferred commit`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)

        val svcController = Robolectric.buildService(NeximeInputMethodService::class.java)
        val service = svcController.create().get()
        try {
            // Verify LLM-to-Voice fallback derivation
            val siliconFallback = service.deriveFallbackAsrConfigFromLlm(
                llmBaseUrl = "https://api.siliconflow.cn/v1",
                llmApiKey = "sk-llm-shared"
            )
            assertNotNull(siliconFallback)
            assertEquals("FunAudioLLM/SenseVoiceSmall", siliconFallback!!.model)
            assertNull(
                service.deriveFallbackAsrConfigFromLlm(
                    llmBaseUrl = "https://api.deepseek.com/v1",
                    llmApiKey = "sk-deepseek"
                )
            )

            // 1. Exact AOSP showWindowInner sequence: onWindowShown() FIRST, then onStartInputView() SECOND!
            service.markPendingVoiceResumeForTest(15_000L)
            val editorInfo = EditorInfo().apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT
            }
            service.onWindowShown()
            assertEquals(NeximeOverlayPanel.VOICE, service.currentOverlayPanelForTest())

            service.onStartInputView(editorInfo, false)
            assertEquals(
                "onStartInputView must NOT wipe NeximeOverlayPanel.VOICE right after permission resume!",
                NeximeOverlayPanel.VOICE,
                service.currentOverlayPanelForTest()
            )

            // 2. Deferred transcript flush when InputConnection reconnects after system dialog closes
            service.commitVoiceTranscriptForTest("明天上午十点开会 问号", "zh-CN")
            val editText = EditText(app)
            val ic = checkNotNull(editText.onCreateInputConnection(editorInfo))
            val attachField = android.inputmethodservice.InputMethodService::class.java
                .getDeclaredField("mStartedInputConnection")
                .apply { isAccessible = true }
            attachField.set(service, ic)

            service.onStartInput(editorInfo, false)
            assertEquals("明天上午十点开会？", editText.text.toString())
        } finally {
            svcController.destroy()
        }
    }
}
