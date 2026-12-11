package dev.nexime.ime

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.graphics.Rect as AndroidRect
import android.graphics.drawable.Icon
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import android.widget.Toast
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.ImageViewStyle
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.FileProvider
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.emoji2.bundled.BundledEmojiCompatConfig
import androidx.emoji2.text.EmojiCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import dev.nexime.ime.NeximeInputMethodService.*
import dev.nexime.ime.NeximeInputMethodService.Companion.DEFAULT_BOTTOM_PADDING_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_BOTTOM_PADDING_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_FLOATING_OFFSET_X_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_FLOATING_OFFSET_Y_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_KEYBOARD_HEIGHT_PERCENT
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_KEYBOARD_OFFSET_X_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_KEYBOARD_WIDTH_PERCENT
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_ONE_HANDED_MODE
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_RESPECT_NAV_BAR_INSET
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_TOOLBAR_ORDER
import dev.nexime.ime.NeximeInputMethodService.Companion.parseToolbarOrder

internal fun NeximeInputMethodService.updateSmartClipEntities(suggestion: ClipboardClipItem?) {
    if (isPrivacyHardened || suggestion == null || suggestion.isImage || suggestion.text.isBlank()) {
        smartClipEntities = emptyList()
        return
    }
    smartClipEntities = SmartClipEntityExtractor.extract(suggestion.text)
}

internal fun NeximeInputMethodService.refreshClipboardState(syncSystem: Boolean = true) {
    hasMediaPermission = MediaPermissionActivity.hasMediaPermission(this)
    hasPartialMediaPermissionOnly = MediaPermissionActivity.hasPartialMediaPermissionOnly(this)
    if (!isClipboardStoreInitialized) return
    clipboardStore.setRecordingPaused(isPrivacyHardened)
    if (isPrivacyHardened) {
        clipboardItems = clipboardStore.getClips()
        clipboardSuggestion = null
        smartClipEntities = emptyList()
        return
    }
    val clips = if (syncSystem) {
        clipboardStore.syncSystemClipboardNow()
    } else {
        clipboardStore.getClips()
    }
    clipboardItems = clips
    val suggestion = clipboardStore.getRecentSuggestion()
    clipboardSuggestion = suggestion
    updateSmartClipEntities(suggestion)
}

internal fun NeximeInputMethodService.scheduleClipboardSync(delayMs: Long = 0L) {
    clipboardSyncJob?.cancel()
    clipboardSyncJob = null
    if (!isClipboardStoreInitialized) return
    clipboardStore.setRecordingPaused(isPrivacyHardened)
    if (isPrivacyHardened) {
        clipboardSuggestion = null
        smartClipEntities = emptyList()
        return
    }
    clipboardSyncJob = mainScope.launch {
        if (delayMs > 0L) {
            delay(delayMs)
        }
        if (!isInputViewShown || isPrivacyHardened || !isClipboardStoreInitialized) return@launch
        val (clips, suggestion) = withContext(Dispatchers.IO) {
            val synced = clipboardStore.syncSystemClipboardNow()
            synced to clipboardStore.getRecentSuggestion()
        }
        if (!isInputViewShown || isPrivacyHardened) return@launch
        hasMediaPermission = MediaPermissionActivity.hasMediaPermission(selfService)
        hasPartialMediaPermissionOnly = MediaPermissionActivity.hasPartialMediaPermissionOnly(selfService)
        clipboardItems = clips
        clipboardSuggestion = suggestion
        updateSmartClipEntities(suggestion)
    }
}

/**
 * Rich Content Commit (`InputConnectionCompat.commitContent` -> direct native
 * API 25+ `InputConnection.commitContent` -> `ClipboardManager` + guarded `android.R.id.paste`
 * with literal `content://` rollback protection) for screenshots, copied images, GIFs, and stickers.
 *
 * Automatically transcodes `.webp`/`.bmp`/`.heic`/`.heif` to `.png` (or `.jpg`) on `Dispatchers.IO`
 * whenever the target editor does not explicitly accept the raw MIME (including when
 * `EditorInfo.contentMimeTypes` is empty).
 */
internal fun NeximeInputMethodService.commitImageFileToEditor(
    rawFile: File,
    rawMime: String,
    label: String
): Boolean {
    if (!runCatching { rawFile.exists() && rawFile.isFile && rawFile.length() > 0L }.getOrDefault(false)) {
        return false
    }
    val editorInfo = currentInputEditorInfo ?: EditorInfo()
    val supportedMimes = runCatching {
        EditorInfoCompat.getContentMimeTypes(editorInfo)
    }.getOrDefault(emptyArray())

    val targetTranscodeMime = RichImagePasteLogic.resolveTargetImageMimeForEditor(
        rawMime = rawMime,
        supportedMimes = supportedMimes
    )
    if (targetTranscodeMime != null) {
        mainScope.launch {
            val transcoded = withContext(Dispatchers.IO) {
                transcodeImageForEditorOrNull(rawFile, targetTranscodeMime)
            }
            val finalFile = transcoded ?: rawFile
            val finalMime = if (transcoded != null) targetTranscodeMime else rawMime
            dispatchFileProviderCommitContent(finalFile, finalMime, label, supportedMimes)
        }
        return true
    }

    return dispatchFileProviderCommitContent(rawFile, rawMime, label, supportedMimes)
}

internal fun NeximeInputMethodService.transcodeImageForEditorOrNull(sourceFile: File, targetMime: String): File? = runCatching {
    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(sourceFile.absolutePath, boundsOpts)
    val w = boundsOpts.outWidth
    val h = boundsOpts.outHeight
    if (w <= 0 || h <= 0) return null
    var sample = 1
    while ((w / sample) > 2560 || (h / sample) > 2560) {
        sample *= 2
    }
    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
    val bmp = BitmapFactory.decodeFile(sourceFile.absolutePath, decodeOpts) ?: return null
    try {
        val outDir = File(cacheDir, "stickers").apply { mkdirs() }
        // Keep at most 3 recent transcoded commit files so consecutive image pastes don't collide
        runCatching {
            outDir.listFiles { f -> f.isFile && f.name.startsWith("commit_transcoded_") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(2)
                ?.forEach { runCatching { it.delete() } }
        }
        val ext = if (targetMime == "image/jpeg") "jpg" else "png"
        val outFile = File(outDir, "commit_transcoded_${System.currentTimeMillis()}.$ext")
        java.io.FileOutputStream(outFile).use { fos ->
            val fmt = if (targetMime == "image/jpeg") {
                Bitmap.CompressFormat.JPEG
            } else {
                Bitmap.CompressFormat.PNG
            }
            if (!bmp.compress(fmt, 92, fos)) return null
            fos.flush()
        }
        outFile
    } finally {
        bmp.recycle()
    }
}.getOrNull()

internal fun NeximeInputMethodService.dispatchFileProviderCommitContent(
    sendFile: File,
    sendMime: String,
    label: String,
    supportedMimes: Array<String>
): Boolean {
    val ic = currentInputConnection ?: return false
    val editorInfo = currentInputEditorInfo ?: EditorInfo()
    val contentUri = runCatching {
        FileProvider.getUriForFile(this, "${packageName}.fileprovider", sendFile)
    }.getOrNull() ?: return false

    val targetPkg = editorInfo.packageName
    if (!targetPkg.isNullOrBlank()) {
        runCatching {
            grantUriPermission(
                targetPkg,
                contentUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
    }

    val description = ClipDescription(label.ifEmpty { getString(R.string.keyboard_image) }, arrayOf(sendMime))
    val contentInfo = InputContentInfoCompat(contentUri, description, null)
    val committed = runCatching {
        InputConnectionCompat.commitContent(
            ic,
            editorInfo,
            contentInfo,
            InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
            null
        )
    }.getOrDefault(false)

    if (committed) {
        return true
    }

    // Step 2 (API 25+): Direct native InputConnection.commitContent bypasses AndroidX's
    // early-reject guard when apps (WeChat, QQ, browsers, WebViews, Flutter/RN) omit
    // `EditorInfo.contentMimeTypes` yet still handle rich content via `commitContent`.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
        val nativeCommitted = runCatching {
            val nativeInfo = android.view.inputmethod.InputContentInfo(contentUri, description, null)
            ic.commitContent(
                nativeInfo,
                android.view.inputmethod.InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                null
            )
        }.getOrDefault(false)
        if (nativeCommitted) {
            return true
        }
    }

    // Step 3: Publish FileProvider URI onto system ClipboardManager (self-published guard prevents loop)
    runCatching {
        if (isClipboardStoreInitialized) {
            clipboardStore.markSelfPublishedClipUri(contentUri)
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newUri(contentResolver, label.ifEmpty { getString(R.string.keyboard_image) }, contentUri))
    }

    val editorAcceptsRichImage = RichImagePasteLogic.isMimeAcceptedByList(sendMime, supportedMimes) ||
        RichImagePasteLogic.isMimeAcceptedByList("image/*", supportedMimes)
    val safeForContextPaste = editorAcceptsRichImage ||
        !RichImagePasteLogic.isRestrictedPlainTextEditor(editorInfo.inputType)

    if (safeForContextPaste) {
        val uriStr = contentUri.toString()
        val beforePaste = runCatching { ic.getTextBeforeCursor(256, 0)?.toString() }.getOrNull()
        val pasted = runCatching {
            ic.performContextMenuAction(android.R.id.paste)
        }.getOrDefault(false)
        if (pasted) {
            val afterPaste = runCatching { ic.getTextBeforeCursor(256, 0)?.toString() }.getOrNull()
            val rollbackLen = RichImagePasteLogic.detectLiteralContentUriPasteRollbackLength(
                beforePaste = beforePaste,
                afterPaste = afterPaste,
                contentUriStr = uriStr
            )
            if (rollbackLen > 0) {
                // Editor coerced URI into literal `content://...` text — immediately undo it!
                runCatching { ic.deleteSurroundingText(rollbackLen, 0) }
            } else {
                return true
            }
        }
    }

    Toast.makeText(
        this,
        getString(R.string.service_image_copied_instead),
        Toast.LENGTH_SHORT
    ).show()
    return false
}

internal fun NeximeInputMethodService.handleCallbackOnUpdateBottomPaddingDp(dp: Int) {
    val clamped = dp.coerceIn(0, 96)
    if (clamped != bottomPaddingDp) {
        bottomPaddingDp = clamped
        if (isPrefsInitialized) {
            prefs.edit().putInt(PREF_BOTTOM_PADDING_DP, clamped).apply()
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnToggleRespectNavBarInset() {
    val next = !respectNavBarInset
    respectNavBarInset = next
    if (isPrefsInitialized) {
        prefs.edit().putBoolean(PREF_RESPECT_NAV_BAR_INSET, next).apply()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnUpdateKeyboardHeightPercent(percent: Int) {
    val clamped = percent.coerceIn(75, 130)
    if (clamped != keyboardHeightPercent) {
        keyboardHeightPercent = clamped
        if (isPrefsInitialized) {
            prefs.edit().putInt(PREF_KEYBOARD_HEIGHT_PERCENT, clamped).apply()
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnUpdateKeyboardWidthPercent(percent: Int) {
    val clamped = percent.coerceIn(72, 100)
    if (clamped != keyboardWidthPercent) {
        keyboardWidthPercent = clamped
        if (clamped >= 100 && !floatingMode) {
            activeFloatingBoundsRect = null
        }
        if (isPrefsInitialized) {
            prefs.edit().putInt(PREF_KEYBOARD_WIDTH_PERCENT, clamped).apply()
        }
        applyWindowNavigationBarStyle()
        runCatching { window?.window?.decorView?.requestLayout() }
        runCatching { activeComposeView?.requestLayout() }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnUpdateKeyboardOffsetXDp(offsetDp: Int) {
    val clamped = offsetDp.coerceIn(-80, 80)
    if (clamped != keyboardOffsetXDp) {
        keyboardOffsetXDp = clamped
        if (isPrefsInitialized) {
            prefs.edit().putInt(PREF_KEYBOARD_OFFSET_X_DP, clamped).apply()
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnResetKeyboardDimensions() {
    bottomPaddingDp = DEFAULT_BOTTOM_PADDING_DP
    respectNavBarInset = true
    keyboardHeightPercent = 100
    keyboardWidthPercent = 100
    keyboardOffsetXDp = 0
    oneHandedMode = "off"
    floatingMode = false
    floatingOffsetXDp = 0
    floatingOffsetYDp = 0
    if (isPrefsInitialized) {
        prefs.edit()
            .putInt(PREF_BOTTOM_PADDING_DP, DEFAULT_BOTTOM_PADDING_DP)
            .putBoolean(PREF_RESPECT_NAV_BAR_INSET, true)
            .putInt(PREF_KEYBOARD_HEIGHT_PERCENT, 100)
            .putInt(PREF_KEYBOARD_WIDTH_PERCENT, 100)
            .putInt(PREF_KEYBOARD_OFFSET_X_DP, 0)
            .putString(PREF_ONE_HANDED_MODE, "off")
            .putBoolean(PREF_FLOATING_MODE, false)
            .putInt(PREF_FLOATING_OFFSET_X_DP, 0)
            .putInt(PREF_FLOATING_OFFSET_Y_DP, 0)
            .remove(PREF_FLOATING_NORM_X)
            .remove(PREF_FLOATING_NORM_Y)
            .apply()
    }
    applyWindowNavigationBarStyle()
    activeFloatingBoundsRect = null
    runCatching { window?.window?.decorView?.requestLayout() }
    runCatching { activeComposeView?.requestLayout() }
}

internal fun NeximeInputMethodService.handleCallbackOnSetOneHandedMode(mode: String) {
    val normalized = if (mode == "left" || mode == "right") mode else "off"
    if (normalized != oneHandedMode) {
        oneHandedMode = normalized
        if (normalized != "off" && !floatingMode) {
            activeFloatingBoundsRect = null
        }
        if (isPrefsInitialized) {
            prefs.edit().putString(PREF_ONE_HANDED_MODE, normalized).apply()
        }
        applyWindowNavigationBarStyle()
        runCatching { window?.window?.decorView?.requestLayout() }
        runCatching { activeComposeView?.requestLayout() }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnUpdateToolbarOrder(order: List<String>) {
    val normalized = parseToolbarOrder(order.joinToString(","))
    if (normalized != toolbarOrder) {
        toolbarOrder = normalized
        if (isPrefsInitialized) {
            prefs.edit().putString(PREF_TOOLBAR_ORDER, normalized.joinToString(",")).apply()
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnToggleSelectionLock() {
    selectionLockActive = !selectionLockActive
}

internal fun NeximeInputMethodService.handleCallbackOnCursorDpad(keyCode: Int) {
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    clearUndoChip()
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    lastCommitWasAutoSpace = false
    markOwnEditorMutation()
    if (selectionLockActive) {
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        runCatching {
            ic.sendKeyEvent(
                KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, KeyEvent.META_SHIFT_ON)
            )
            ic.sendKeyEvent(
                KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, KeyEvent.META_SHIFT_ON)
            )
        }
    } else {
        runCatching { sendDownUpKeyEvents(keyCode) }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnTextEditUndo() {
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    clearUndoChip()
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    val ic = currentInputConnection ?: return
    markOwnEditorMutation()
    val handled = runCatching {
        ic.performContextMenuAction(android.R.id.undo)
    }.getOrDefault(false)
    if (!handled) {
        val now = SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        runCatching {
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Z, 0, meta))
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Z, 0, meta))
        }
    }
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.handleCallbackOnTextEditRedo() {
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    clearUndoChip()
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    val ic = currentInputConnection ?: return
    markOwnEditorMutation()
    val handled = runCatching {
        ic.performContextMenuAction(android.R.id.redo)
    }.getOrDefault(false)
    if (!handled) {
        val now = SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        runCatching {
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Y, 0, meta))
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Y, 0, meta))
        }
    }
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.handleCallbackOnTextContextAction(action: String) {
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    clearUndoChip()
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    when (action) {
        "select_all" -> {
            runCatching {
                currentInputConnection?.performContextMenuAction(android.R.id.selectAll)
            }
        }
        "copy" -> {
            runCatching {
                currentInputConnection?.performContextMenuAction(android.R.id.copy)
            }
            selectionLockActive = false
            if (!isPrivacyHardened) {
                scheduleClipboardSync(delayMs = 120L)
            }
        }
        "cut" -> {
            runCatching {
                currentInputConnection?.performContextMenuAction(android.R.id.cut)
            }
            selectionLockActive = false
            lastCommittedChineseWord = ""
            lastEnglishWord = ""
            rollingCtx = ""
            if (!isPrivacyHardened) {
                scheduleClipboardSync(delayMs = 120L)
            }
        }
        "paste" -> {
            val ic = currentInputConnection ?: return
            selectionLockActive = false
            lastCommittedChineseWord = ""
            lastEnglishWord = ""

            // IMPORTANT: If the system clipboard currently holds an image/screenshot URI clip,
            // NEVER blindly call EditText.performContextMenuAction(android.R.id.paste) first,
            // because plain TextViews coerce URI clips into ugly literal "content://..." text!
            // Instead, route directly through InputConnectionCompat.commitContent.
            if (!isPrivacyHardened && isClipboardStoreInitialized && clipboardStore.isSystemPrimaryClipImage()) {
                clipboardSyncJob?.cancel()
                clipboardSyncJob = mainScope.launch {
                    clipboardItems = withContext(Dispatchers.IO) {
                        clipboardStore.syncSystemClipboardNow()
                    }
                    var imgClip = clipboardItems.firstOrNull { it.isImage }
                    if (imgClip == null) {
                        // Wait briefly if async PFD copy just started
                        repeat(4) {
                            delay(45L)
                            clipboardItems = clipboardStore.getClips()
                            imgClip = clipboardItems.firstOrNull { it.isImage }
                            if (imgClip != null) return@repeat
                        }
                    }
                    val targetImg = imgClip
                    if (targetImg != null && !targetImg.imagePath.isNullOrEmpty() && !targetImg.mimeType.isNullOrEmpty()) {
                        commitImageFileToEditor(
                            rawFile = File(targetImg.imagePath),
                            rawMime = targetImg.mimeType,
                            label = targetImg.text.ifEmpty { getString(R.string.keyboard_image) }
                        )
                        clipboardStore.dismissSuggestion(targetImg.id)
                        refreshClipboardState(syncSystem = false)
                        overlayPanel = NeximeOverlayPanel.NONE
                    } else {
                        runCatching { ic.performContextMenuAction(android.R.id.paste) }
                    }
                }
                return
            }

            val handled = runCatching {
                ic.performContextMenuAction(android.R.id.paste)
            }.getOrDefault(false)
            if (!handled && !isPrivacyHardened && isClipboardStoreInitialized) {
                clipboardItems = clipboardStore.syncSystemClipboardNow()
                val newest = clipboardItems.firstOrNull()
                if (newest != null && newest.isImage && !newest.imagePath.isNullOrEmpty() && !newest.mimeType.isNullOrEmpty()) {
                    commitImageFileToEditor(
                        rawFile = File(newest.imagePath),
                        rawMime = newest.mimeType,
                        label = newest.text.ifEmpty { getString(R.string.keyboard_image) }
                    )
                } else {
                    val fallbackText = newest?.takeIf { !it.isImage }?.text
                    if (!fallbackText.isNullOrEmpty()) {
                        markOwnEditorMutation()
                        runCatching { ic.commitText(fallbackText, 1) }
                        appendCommittedContext(fallbackText)
                    }
                }
            }
        }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnSelectSchemaId(schemaId: String) {
    applySelectedSchemaId(schemaId)
}

internal fun NeximeInputMethodService.handleCallbackOnCommitClipboardClip(clip: ClipboardClipItem) {
    if (isPrivacyHardened) return
    forgetConfirmWord = null
    clearUndoChip()
    clearEnglishAutocorrectUndo()
    pendingSpaceUndo = null
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    lastCommitWasAutoSpace = false
    if (clip.isImage && !clip.imagePath.isNullOrEmpty() && !clip.mimeType.isNullOrEmpty()) {
        commitImageFileToEditor(
            rawFile = File(clip.imagePath),
            rawMime = clip.mimeType,
            label = clip.text.ifEmpty { getString(R.string.keyboard_image) }
        )
    } else if (clip.text.isNotEmpty()) {
        if (isInlineTranslateCapturing()) {
            appendToInlineTranslateSource(clip.text)
        } else {
            markOwnEditorMutation()
            safeCommitText(clip.text)
            appendCommittedContext(clip.text)
        }
    }
    if (isClipboardStoreInitialized) {
        clipboardStore.dismissSuggestion(clip.id)
        refreshClipboardState(syncSystem = false)
    }
    clipboardMultiSelectMode = false
    selectedClipIds = emptySet()
    overlayPanel = NeximeOverlayPanel.NONE
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.handleCallbackOnAddPinnedClip(text: String) {
    if (isPrivacyHardened || !isClipboardStoreInitialized) return
    if (text == "__PIN_SYSTEM_CLIP__") {
        val pinnedOk = clipboardStore.pinSystemClipboardNow()
        refreshClipboardState(syncSystem = false)
        Toast.makeText(
            selfService,
            if (pinnedOk) getString(R.string.service_clipboard_saved) else getString(R.string.service_clipboard_nothing_to_save),
            Toast.LENGTH_SHORT
        ).show()
        return
    }
    val candidateText = if (text.isNotBlank()) {
        text
    } else {
        runCatching {
            currentInputConnection?.getSelectedText(0)?.toString().orEmpty()
        }.getOrDefault("")
    }
    if (candidateText.isNotBlank()) {
        val added = clipboardStore.addPinnedClip(candidateText)
        refreshClipboardState(syncSystem = false)
        if (added) {
            Toast.makeText(
                selfService,
                getString(R.string.service_clipboard_pinned),
                Toast.LENGTH_SHORT
            ).show()
        }
    } else {
        Toast.makeText(
            selfService,
            getString(R.string.service_select_text_to_pin),
            Toast.LENGTH_SHORT
        ).show()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnDismissClipboardSuggestion(clipId: String) {
    if (!isClipboardStoreInitialized) return
    clipboardStore.dismissSuggestion(clipId)
    smartClipEntities = emptyList()
    refreshClipboardState(syncSystem = false)
}

internal fun NeximeInputMethodService.handleCallbackOnTogglePinClipboardClip(clipId: String) {
    if (!isClipboardStoreInitialized) return
    clipboardStore.togglePin(clipId)
    refreshClipboardState(syncSystem = false)
}

internal fun NeximeInputMethodService.handleCallbackOnDeleteClipboardClip(clipId: String) {
    if (!isClipboardStoreInitialized) return
    clipboardStore.deleteClip(clipId)
    selectedClipIds = selectedClipIds - clipId
    refreshClipboardState(syncSystem = false)
}

internal fun NeximeInputMethodService.handleCallbackOnToggleClipboardMultiSelect() {
    clipboardMultiSelectMode = !clipboardMultiSelectMode
    if (!clipboardMultiSelectMode) {
        selectedClipIds = emptySet()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnToggleClipboardSelection(clipId: String) {
    selectedClipIds = if (clipId in selectedClipIds) {
        selectedClipIds - clipId
    } else {
        selectedClipIds + clipId
    }
}

internal fun NeximeInputMethodService.handleCallbackOnBatchDeleteClipboard() {
    if (selectedClipIds.isNotEmpty() && isClipboardStoreInitialized) {
        clipboardStore.removeItems(selectedClipIds)
        refreshClipboardState(syncSystem = false)
    }
    selectedClipIds = emptySet()
    clipboardMultiSelectMode = false
}

internal fun NeximeInputMethodService.handleCallbackOnBatchPinClipboard(pin: Boolean) {
    if (selectedClipIds.isNotEmpty() && isClipboardStoreInitialized) {
        clipboardStore.pinItems(selectedClipIds, pin)
        refreshClipboardState(syncSystem = false)
    }
    selectedClipIds = emptySet()
    clipboardMultiSelectMode = false
}

internal fun NeximeInputMethodService.handleCallbackOnClearUnpinnedClips() {
    if (!isClipboardStoreInitialized) return
    clipboardStore.clearUnpinned()
    selectedClipIds = emptySet()
    clipboardMultiSelectMode = false
    refreshClipboardState(syncSystem = false)
}

internal fun NeximeInputMethodService.handleCallbackOnRequestMediaPermission() {
    MediaPermissionActivity.requestMediaPermission(selfService) { granted, permanentlyDenied ->
        hasMediaPermission = granted || MediaPermissionActivity.hasMediaPermission(selfService)
        hasPartialMediaPermissionOnly = MediaPermissionActivity.hasPartialMediaPermissionOnly(selfService)
        if (hasMediaPermission) {
            if (!isPrivacyHardened && isClipboardStoreInitialized) {
                clipboardStore.startScreenshotObserver()
                scheduleClipboardSync(delayMs = 0L)
            }
            Toast.makeText(
                selfService,
                getString(R.string.service_screenshot_detection_on),
                Toast.LENGTH_SHORT
            ).show()
        } else if (permanentlyDenied) {
            Toast.makeText(
                selfService,
                getString(R.string.service_screenshot_permission),
                Toast.LENGTH_SHORT
            ).show()
            AndroidVoiceInputController.openAppPermissionSettings(selfService)
        }
    }
}
