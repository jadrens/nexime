package dev.nexime.ime

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nexime.ime.NeximeInputMethodService.CandidateStage
import dev.nexime.ime.NeximeInputMethodService.CandidateStage.ASYNC_ROW
import dev.nexime.ime.NeximeInputMethodService.CandidateStage.CLOUD_PINYIN
import dev.nexime.ime.NeximeInputMethodService.CandidateStage.LOCAL
import dev.nexime.ime.NeximeInputMethodService.CandidateStage.QWEN
import dev.nexime.ime.NeximeInputMethodService.Companion.PREFS_NAME
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_SCHEMA_ID
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImeInputRaceInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private var scenario: ActivityScenario<ImeRaceTestActivity>? = null
    private lateinit var ime: NeximeInputMethodService
    private val gates = ResultGates()

    @Before
    fun bindIme() {
        scenario = ActivityScenario.launch(ImeRaceTestActivity::class.java)
        await("NexIME binding to field A and loading its dictionary") { host ->
            val service = NeximeInputMethodService.activeInstanceForTest
            if (service?.currentInputEditorInfo?.fieldId == host.fieldA.id &&
                service.currentInputConnection != null && service.assetInitJob?.isCompleted == true
            ) {
                ime = service
                true
            } else {
                false
            }
        }
        onHost {
            ime.userPreferredInputLanguage = NeximeInputLanguage.CHINESE
            ime.inputLanguage = NeximeInputLanguage.CHINESE
            ime.schemaId = "quanpin"
            ime.currentLayer = NeximeLayer.PRIME
            ime.inlineComposing = true
            ime.twoRowCandidateMode = true
            ime.traditionalChinese = false
            ime.cloudSuggestionsEnabled = true
            ime.llmSuggestEnabled = false
            ime.candidateRaceHook = gates
        }
    }

    @After
    fun restoreIme() {
        try {
            if (::ime.isInitialized) onHost {
                ime.candidateRaceHook = null
                ime.keyboardCallbacks.onClearComposing()
                gates.releaseAll()
            }
        } finally {
            scenario?.close()
        }
    }

    @Test
    fun typingPastPendingLocalAndQwenKeepsNewComposition() {
        onHost {
            gates.hold(LOCAL, "ni")
            type("ni")
        }
        awaitHeld(LOCAL, "ni")
        onHost { type("hao") }
        awaitPublished("nihao")
        onHost { gates.release(LOCAL, "ni", listOf(stale("local"))) }
        assertCompose("nihao")
        onHost {
            ime.keyboardCallbacks.onClearComposing()
            type("ni")
        }
        awaitHeld(QWEN, "ni")
        onHost { type("hao") }
        awaitPublished("nihao")
        onHost {
            assertTrue(ime.asyncLlmLoading)
            gates.release(QWEN, "ni", emptyList(), latencyMs = null)
            assertTrue("Old Qwen terminal callback cleared current loading", ime.asyncLlmLoading)
            assertTrue(ime.asyncCandidates.isEmpty())
        }
        assertCompose("nihao")
        commit("你好")
        assertEditor("你好")
    }

    @Test
    fun typingPastPendingCloudAndAsyncRowKeepsNewCandidates() {
        onHost {
            gates.hold(ASYNC_ROW, "ni")
            type("ni")
        }
        awaitHeld(QWEN, "ni")
        onHost { gates.release(QWEN, "ni", listOf(stale("row")), latencyMs = 37) }
        awaitHeld(ASYNC_ROW, "ni")
        onHost { type("hao") }
        awaitPublished("nihao")
        awaitHeld(CLOUD_PINYIN, "nihao")
        onHost { gates.release(ASYNC_ROW, "ni") }
        assertCompose("nihao")
        onHost {
            assertTrue(ime.asyncCandidates.isEmpty())
            type("ma")
        }
        awaitPublished("nihaoma")
        onHost { gates.release(CLOUD_PINYIN, "nihao", listOf(stale("cloud"))) }
        assertCompose("nihaoma")
        onHost { assertTrue(ime.asyncCandidates.isEmpty()) }
        commit("你好吗")
        assertEditor("你好吗")
    }

    @Test
    fun backspaceAndImmediateKeyUseTheLatestGenerationIncludingAfterEmpty() {
        onHost {
            gates.hold(LOCAL, "niha")
            type("nihao")
            ime.keyboardCallbacks.onBackspaceTap()
        }
        awaitHeld(LOCAL, "niha")
        onHost { type("i") }
        awaitPublished("nihai")
        onHost { gates.release(LOCAL, "niha", listOf(stale("backspace"))) }
        assertCompose("nihai")
        commit("你还")
        assertEditor("你还")

        onHost {
            gates.hold(LOCAL, "n")
            type("n")
        }
        awaitHeld(LOCAL, "n")
        onHost {
            ime.keyboardCallbacks.onBackspaceTap()
            assertEquals("", ime.rawInput)
            type("zhongguo")
        }
        awaitPublished("zhongguo")
        onHost { gates.release(LOCAL, "n", listOf(stale("empty"))) }
        assertCompose("zhongguo")
        commit("中国")
        assertEditor("你还中国")
    }

    @Test
    fun switchingEditorsDiscardsPendingResultsCommitsAndStaleTaps() {
        onHost { type("ni") }
        awaitHeld(QWEN, "ni")
        lateinit var oldCandidate: RichCandidate
        lateinit var oldAsync: RichCandidate
        onHost {
            gates.release(QWEN, "ni", listOf(stale("visible A")), latencyMs = 12)
            oldAsync = ime.asyncCandidates.single()
            gates.hold(ASYNC_ROW, "nihao")
            type("hao")
        }
        awaitHeld(CLOUD_PINYIN, "nihao")
        onHost {
            oldCandidate = ime.candidates.first { it.text == "你好" }
            gates.release(QWEN, "nihao", listOf(stale("deferred A")), latencyMs = 14)
            type("m")
        }
        awaitHeld(QWEN, "nihaom")
        onHost {
            gates.hold(LOCAL, "nihaoma")
            type("a")
            ime.keyboardCallbacks.onSpaceTap()
            assertNotEquals(0L, ime.awaitingCommitGen)
        }
        awaitHeld(LOCAL, "nihaoma")
        onHost { assertTrue(it.fieldB.requestFocus()) }
        await("NexIME binding to field B") { ime.currentInputEditorInfo?.fieldId == it.fieldB.id }
        lateinit var fieldAAfterSwitch: String
        onHost {
            assertEquals(0L, ime.awaitingCommitGen)
            assertTrue(ime.pendingInputQueue.isEmpty())
            assertEquals("", ime.rawInput)
            fieldAAfterSwitch = it.fieldA.text.toString()
            gates.release(LOCAL, "nihaoma", listOf(stale("old local")))
            gates.release(CLOUD_PINYIN, "nihao", listOf(stale("old cloud")))
            gates.release(QWEN, "nihaom", listOf(stale("old Qwen")), latencyMs = 72)
            gates.release(ASYNC_ROW, "nihao")
            ime.keyboardCallbacks.onCandidateTap(0, oldCandidate)
            ime.keyboardCallbacks.onAsyncCandidateClick(0, oldAsync)
        }
        assertEditor("", useFieldB = true)
        onHost { type("xiexie") }
        awaitHeld(QWEN, "xiexie")
        onHost {
            gates.release(QWEN, "xiexie", listOf(stale("visible B")), latencyMs = 10)
            assertEquals(listOf("visible B"), ime.asyncCandidates.map { candidate -> candidate.text })
            ime.keyboardCallbacks.onAsyncCandidateClick(0, oldAsync)
        }
        assertCompose("xiexie", useFieldB = true)
        val committed = commit("谢谢")
        onHost {
            ime.keyboardCallbacks.onCandidateTap(0, committed)
            assertEquals(fieldAAfterSwitch, it.fieldA.text.toString())
        }
        assertEditor("谢谢", useFieldB = true)
    }

    @Test
    fun rapidCommitsReplayInOrderWithoutDroppingOrDuplicatingKeys() {
        onHost {
            ime.cloudSuggestionsEnabled = false
            for (word in listOf("nihao", "zhongguo", "xiexie")) {
                gates.hold(LOCAL, word)
                type(word)
                ime.keyboardCallbacks.onSpaceTap()
            }
            assertEquals("nihao", ime.rawInput)
            assertEquals(ime.composeGenCounter.get(), ime.awaitingCommitGen)
            assertEquals(17, ime.pendingInputQueue.size)
        }
        awaitHeld(LOCAL, "nihao")
        onHost { gates.release(LOCAL, "nihao") }
        awaitHeld(LOCAL, "zhongguo")
        onHost {
            assertEquals("zhongguo", ime.rawInput)
            assertEquals(ime.composeGenCounter.get(), ime.awaitingCommitGen)
            gates.release(LOCAL, "zhongguo")
        }
        awaitHeld(LOCAL, "xiexie")
        onHost {
            assertEquals("xiexie", ime.rawInput)
            assertEquals(ime.composeGenCounter.get(), ime.awaitingCommitGen)
            gates.release(LOCAL, "xiexie")
        }
        await("rapid commit queue draining") { ime.pendingInputQueue.isEmpty() && ime.awaitingCommitGen == 0L }
        assertEditor("你好中国谢谢")
    }

    private fun type(raw: String) = raw.forEach(ime.keyboardCallbacks::onPrimaryChar)

    private fun commit(expected: String): RichCandidate {
        lateinit var chosen: RichCandidate
        onHost {
            val index = ime.candidates.indexOfFirst { candidate -> candidate.text == expected }
            assertTrue("Expected $expected in ${ime.candidates.take(10).map { it.text }}", index >= 0)
            chosen = ime.candidates[index]
            ime.cloudSuggestionsEnabled = false
            ime.keyboardCallbacks.onCandidateTap(index, chosen)
        }
        return chosen
    }

    private fun assertCompose(raw: String, useFieldB: Boolean = false) {
        instrumentation.waitForIdleSync()
        onHost {
            assertEquals(raw, ime.rawInput)
            assertEquals(ime.composeGenCounter.get(), ime.publishedComposeGen)
            assertTrue(ime.candidates.isNotEmpty())
            assertFalse(ime.candidates.any { candidate -> candidate.id.startsWith("race:") })
            val editable = it.editor(useFieldB).text
            val start = BaseInputConnection.getComposingSpanStart(editable)
            val end = BaseInputConnection.getComposingSpanEnd(editable)
            assertTrue("No composing span in real editor \"$editable\"", start >= 0 && end > start)
            assertEquals(raw, editable.substring(start, end).replace(" ", "").replace("'", ""))
        }
    }

    private fun assertEditor(text: String, useFieldB: Boolean = false) {
        instrumentation.waitForIdleSync()
        onHost {
            val editable = it.editor(useFieldB).text
            assertEquals(text, editable.toString())
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(editable))
        }
    }

    private fun ImeRaceTestActivity.editor(useFieldB: Boolean): EditText = if (useFieldB) fieldB else fieldA

    private fun awaitPublished(raw: String) = await("local candidates for $raw") {
        ime.rawInput == raw && ime.publishedComposeGen == ime.composeGenCounter.get()
    }

    private fun awaitHeld(stage: CandidateStage, raw: String) = await("$stage query for $raw") {
        gates.isPending(stage, raw)
    }

    private fun await(description: String, condition: (ImeRaceTestActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        do {
            var done = false
            onHost { done = condition(it) }
            if (done) return
            SystemClock.sleep(20)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out waiting for $description")
    }

    private fun onHost(action: (ImeRaceTestActivity) -> Unit) = checkNotNull(scenario).onActivity { action(it) }

    private fun stale(label: String) = RichCandidate(id = "race:$label", text = label, source = "cloud_pinyin")

    private class ResultGates : NeximeInputMethodService.CandidateRaceHook {
        private val held = mutableSetOf<Pair<CandidateStage, String>>()
        private val pending = mutableMapOf<Pair<CandidateStage, String>, (List<RichCandidate>?, Int?) -> Unit>()

        fun hold(stage: CandidateStage, raw: String) {
            held.add(stage to raw)
        }

        fun isPending(stage: CandidateStage, raw: String): Boolean = stage to raw in pending

        override fun intercept(
            stage: CandidateStage,
            rawInput: String,
            deliver: (List<RichCandidate>?, Int?) -> Unit
        ): Boolean {
            val key = stage to rawInput
            if (stage != CLOUD_PINYIN && stage != QWEN && !held.remove(key)) return false
            pending[key] = deliver
            return true
        }

        fun release(stage: CandidateStage, raw: String, result: List<RichCandidate>? = null, latencyMs: Int? = null) {
            checkNotNull(pending.remove(stage to raw)) { "No pending $stage result for $raw" }(result, latencyMs)
        }

        fun releaseAll() {
            val callbacks = pending.values.toList()
            pending.clear()
            callbacks.forEach { it(null, null) }
        }
    }

    companion object {
        private const val IME_ID = "dev.nexime.ime/.NeximeInputMethodService"
        private var previousIme: String? = null
        private var previouslyEnabled = true
        private var previousSchema: String? = null

        private fun preferences() = InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        @BeforeClass
        @JvmStatic
        fun selectNexime() {
            previousSchema = preferences().getString(PREF_SCHEMA_ID, null)
            assertTrue(preferences().edit().putString(PREF_SCHEMA_ID, "quanpin").commit())
            previousIme = shell("settings get secure default_input_method").takeUnless { it == "null" || it.isBlank() }
            previouslyEnabled = IME_ID in shell("ime list -s").lines()
            shell("ime enable $IME_ID")
            shell("ime set $IME_ID")
            assertEquals(IME_ID, shell("settings get secure default_input_method"))
        }

        @AfterClass
        @JvmStatic
        fun restorePreviousIme() {
            previousIme?.let { shell("ime set $it") }
            if (!previouslyEnabled) shell("ime disable $IME_ID")
            assertTrue(preferences().edit().putString(PREF_SCHEMA_ID, previousSchema).commit())
        }

        private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ).bufferedReader().use { it.readText().trim() }
    }
}
