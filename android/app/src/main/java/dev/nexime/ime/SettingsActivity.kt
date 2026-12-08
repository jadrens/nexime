package dev.nexime.ime

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.core.view.WindowCompat
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.SoftwareKeyboardController
import dev.nexime.ime.SettingsActivity.*
import kotlinx.coroutines.CoroutineScope

/**
 * Full Material 3 Settings, Live 2-Step IME Onboarding, Miniature Live Keyboard Preview,
 * Fuzzy Pinyin Per-Pair Config, Personal Shortcuts CRUD, External Dictionary & GGUF Importer,
 * and Live Testbench Activity for Nexime Android IME.
 */
class SettingsActivity : ComponentActivity() {

    companion object {
        const val EXTRA_TARGET_CATEGORY = "target_category"
        const val EXTRA_TARGET_SECTION = "target_section"

        internal const val MIN_VALID_GGUF_BYTES = 10_000_000L
        internal const val MIN_VALID_SQLITE_BYTES = 1_000_000L
        internal const val MAX_EXTERNAL_DICT_BYTES = 64L * 1024L * 1024L
        internal val ggufIoLock = Any()

        fun createDeepLinkIntent(
            context: Context,
            category: String? = null,
            section: String? = null
        ): Intent {
            return Intent(context, SettingsActivity::class.java).apply {
                if (!category.isNullOrBlank()) {
                    putExtra(EXTRA_TARGET_CATEGORY, category.trim())
                }
                if (!section.isNullOrBlank()) {
                    putExtra(EXTRA_TARGET_SECTION, section.trim())
                }
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }
    }

    internal val selfActivity: SettingsActivity get() = this

    internal var windowFocusEpoch by mutableIntStateOf(0)
    internal var deepLinkCategory by mutableStateOf<String?>(null)
    internal var deepLinkSection by mutableStateOf<String?>(null)
    internal var deepLinkEpoch by mutableIntStateOf(0)
    internal var screenshotPermRequestEpoch by mutableIntStateOf(0)

    internal fun consumeIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        val cat = incoming.getStringExtra(EXTRA_TARGET_CATEGORY)?.trim()?.takeIf { it.isNotEmpty() }
        val sec = incoming.getStringExtra(EXTRA_TARGET_SECTION)?.trim()?.takeIf { it.isNotEmpty() }
        if (cat != null || sec != null) {
            deepLinkCategory = cat
            deepLinkSection = sec
            deepLinkEpoch++
            incoming.removeExtra(EXTRA_TARGET_CATEGORY)
            incoming.removeExtra(EXTRA_TARGET_SECTION)
        }
        if (incoming.getBooleanExtra("request_screenshot_permission", false)) {
            screenshotPermRequestEpoch++
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIncomingIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            windowFocusEpoch++
        }
    }

    internal class DictStreamTooLargeException(message: String) : IOException(message)

    internal class BoundedInputStream(
        delegate: InputStream,
        internal val maxBytes: Long
    ) : FilterInputStream(delegate) {
        private var totalRead = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                totalRead++
                if (totalRead > maxBytes) {
                    throw DictStreamTooLargeException("词库文件大小超出限制 (最大 ${maxBytes / (1024 * 1024)} MB)")
                }
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                totalRead += n
                if (totalRead > maxBytes) {
                    throw DictStreamTooLargeException("词库文件大小超出限制 (最大 ${maxBytes / (1024 * 1024)} MB)")
                }
            }
            return n
        }
    }

    internal data class ModelFileStatus(
        val sqlitePresent: Boolean,
        val ggufPresent: Boolean,
        val ggufSizeMb: Int
    )

    internal data class ImeOnboardingStatus(
        val isEnabled: Boolean,
        val isDefault: Boolean
    )

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        consumeIncomingIntent(intent)

        val prefs = getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
        val mainHandler = Handler(Looper.getMainLooper())
        val modelsDir = File(filesDir, "models")
        val ggufTarget = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf")
        val sqliteTarget = File(modelsDir, "rime_base_words.sqlite")
        val userDictTarget = File(modelsDir, "user_dict.sqlite")

        setContent {
            val scope = rememberCoroutineScope()
            val context = LocalContext.current
            val appContext = context.applicationContext
            val lifecycleOwner = this@SettingsActivity

            val shortcutsDict = remember(userDictTarget) { AndroidUserDict(userDictTarget) }
            DisposableEffect(shortcutsDict) {
                onDispose {
                    runCatching { shortcutsDict.close() }
                }
            }

            val quickPhraseStore = remember(appContext) { QuickPhrasesStore(appContext) }
            DisposableEffect(quickPhraseStore) {
                onDispose {
                    runCatching { quickPhraseStore.close() }
                }
            }


            val hostState = remember(prefs, userDictTarget, quickPhraseStore) {
                SettingsHostState(
                    activity = selfActivity,
                    prefs = prefs,
                    mainHandler = mainHandler,
                    modelsDir = modelsDir,
                    ggufTarget = ggufTarget,
                    sqliteTarget = sqliteTarget,
                    userDictTarget = userDictTarget,
                    context = context,
                    appContext = appContext,
                    shortcutsDict = shortcutsDict,
                    quickPhraseStore = quickPhraseStore,
                    initialScope = scope
                )
            }
            hostState.scope = scope

            with(hostState) {
                // Refresh live onboarding status whenever window focus returns (e.g. after system IME picker)
                LaunchedEffect(windowFocusEpoch) {
                    onboardingStatus = inspectImeOnboardingStatus(context)
                }

                // Stay bidirectionally synchronized with live in-keyboard Resize/Reposition overlay & toolbar toggles
                DisposableEffect(prefs) {
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
                    syncFromSharedPreferenceChange(sp, key)
                }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                onDispose {
                    prefs.unregisterOnSharedPreferenceChangeListener(listener)
                }
            }

                // Refresh IME onboarding, permissions, voice availability, and dictionary counts on ON_RESUME
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            onboardingStatus = inspectImeOnboardingStatus(context)
                            hasMicPermission = VoicePermissionActivity.hasAudioPermission(context)
                            hasScreenshotMediaPerm = MediaPermissionActivity.hasFullMediaPermission(context)
                            hasPartialMediaPerm = MediaPermissionActivity.hasPartialMediaPermissionOnly(context)
                            onDeviceVoiceSupported = AndroidVoiceInputController.isOnDeviceRecognitionAvailable(context)
                            voiceServiceAvailable =
                                AndroidVoiceInputController.isStandardRecognitionAvailable(context) ||
                                    onDeviceVoiceSupported
                            if (initialLoadDone) {
                                refreshDictCountsAsync()
                            }
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                LaunchedEffect(sandboxText) {
                    if (!initialLoadDone) return@LaunchedEffect
                    delay(300L)
                    refreshDictCountsSuspend()
                }

                LaunchedEffect(Unit) {
                    val (sqliteOk, inventory, hasBundledGguf, ggufCurrent) = withContext(Dispatchers.IO) {
                        modelsDir.mkdirs()
                        NeximeAssetInstaller.ensureBundledAssetsExtracted(selfActivity)
                        val sqOk = sqliteTarget.exists() && sqliteTarget.length() >= MIN_VALID_SQLITE_BYTES
                        val inv = GgufModelCatalog.scanInstalledModels(
                            modelsDir = modelsDir,
                            selectedMainFileName = prefs.getString(NeximeInputMethodService.PREF_SELECTED_GGUF_FILE, null),
                            selectedChiboardFileName = prefs.getString(NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE, null)
                        )
                        Quadruple(
                            sqOk,
                            inv,
                            NeximeAssetInstaller.hasBundledGgufAsset(selfActivity),
                            NeximeAssetInstaller.isBundledGgufCurrent(selfActivity)
                        )
                    }
                    applyGgufInventory(sqliteOk, inventory)
                    refreshDictCountsAsync()
                    initialLoadDone = true

                    if ((!ggufPresent || !ggufCurrent) && hasBundledGguf && !isGgufBusy) {
                        isGgufBusy = true
                        importStatus = "正在解压内置 Qwen3-0.6B 模型..."
                        val progressActive = AtomicBoolean(true)
                        try {
                            val (extracted, sqOkAfter, invAfter) = withContext(Dispatchers.IO) {
                                val ok = synchronized(ggufIoLock) {
                                    NeximeAssetInstaller.ensureBundledGgufExtracted(selfActivity) { mb ->
                                        if (progressActive.get()) {
                                            mainHandler.post {
                                                if (progressActive.get()) {
                                                    importStatus = "正在解压内置 Qwen3-0.6B 模型 (${mb} MB)..."
                                                }
                                            }
                                        }
                                    }
                                }
                                val sqOk = sqliteTarget.exists() && sqliteTarget.length() >= MIN_VALID_SQLITE_BYTES
                                val inv = GgufModelCatalog.scanInstalledModels(
                                    modelsDir = modelsDir,
                                    selectedMainFileName = prefs.getString(NeximeInputMethodService.PREF_SELECTED_GGUF_FILE, null),
                                    selectedChiboardFileName = prefs.getString(NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE, null)
                                )
                                Triple(ok, sqOk, inv)
                            }
                            progressActive.set(false)
                            applyGgufInventory(sqOkAfter, invAfter)
                            if (extracted && ggufPresent) {
                                val nextEpoch = prefs.getLongCompat(NeximeInputMethodService.PREF_MODEL_EPOCH, 0L) + 1L
                                prefs.edit().putLong(NeximeInputMethodService.PREF_MODEL_EPOCH, nextEpoch).apply()
                                importStatus = "内置 Qwen3-0.6B 模型已就绪（${ggufSizeMb} MB）"
                            }
                        } finally {
                            progressActive.set(false)
                            isGgufBusy = false
                        }
                    }
                }

                val externalDictPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri: Uri? ->
                    if (uri == null || isDictBusy) return@rememberLauncherForActivityResult
                    isDictBusy = true
                    dictImportStatus = "正在解析所选词库文件..."
                    val progressActive = AtomicBoolean(true)
                    scope.launch {
                        try {
                            val summary = withContext(Dispatchers.IO) {
                                val displayName = resolveDisplayFileName(uri)
                                if (progressActive.get()) {
                                    mainHandler.post {
                                        if (progressActive.get()) {
                                            dictImportStatus = "正在解析词库 $displayName..."
                                        }
                                    }
                                }
                                runCatching {
                                    val knownSize = queryOpenableSize(uri)
                                    if (knownSize > MAX_EXTERNAL_DICT_BYTES) {
                                        return@runCatching DictImportSummary(
                                            ok = false,
                                            importedCount = 0,
                                            formatName = "Oversized",
                                            sourceName = displayName,
                                            message = "所选文件过大（超过 ${MAX_EXTERNAL_DICT_BYTES / (1024 * 1024)} MB），请选择词库文件而非模型文件"
                                        )
                                    }
                                    NeximeAssetInstaller.ensureBundledAssetsExtracted(selfActivity)
                                    contentResolver.openInputStream(uri)?.use { rawStream ->
                                        BoundedInputStream(rawStream, MAX_EXTERNAL_DICT_BYTES).use { stream ->
                                            ExternalDictImporter.importDictionaryStream(
                                                inputStream = stream,
                                                fileName = displayName,
                                                baseSqliteFile = sqliteTarget,
                                                userSqliteFile = userDictTarget,
                                                onProgressCount = { count ->
                                                    if (progressActive.get()) {
                                                        mainHandler.post {
                                                            if (progressActive.get()) {
                                                                dictImportStatus = "正在导入 $displayName（已解析 $count 条）..."
                                                            }
                                                        }
                                                    }
                                                }
                                            )
                                        }
                                    } ?: DictImportSummary(
                                        ok = false,
                                        importedCount = 0,
                                        formatName = "unknown",
                                        sourceName = displayName,
                                        message = "无法读取所选词库文件"
                                    )
                                }.getOrElse { err ->
                                    val reason = when (err) {
                                        is DictStreamTooLargeException -> err.message ?: "词库文件过大"
                                        is SecurityException -> "无权读取所选文件，请重新授权选择"
                                        else -> "读取词库失败: ${err.message ?: err.javaClass.simpleName}"
                                    }
                                    DictImportSummary(
                                        ok = false,
                                        importedCount = 0,
                                        formatName = "error",
                                        sourceName = displayName,
                                        message = reason
                                    )
                                }
                            }
                            progressActive.set(false)
                            dictImportStatus = summary.message
                            if (summary.ok) {
                                val nextEpoch = prefs.getLongCompat(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, 0L) + 1L
                                prefs.edit().putLong(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, nextEpoch).apply()
                            }
                            refreshDictCountsAsync()
                        } finally {
                            progressActive.set(false)
                            isDictBusy = false
                        }
                    }
                }

                val ggufPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri: Uri? ->
                    if (uri == null || isGgufBusy) return@rememberLauncherForActivityResult
                    isGgufBusy = true
                    importStatus = "正在导入 GGUF 模型..."
                    val progressActive = AtomicBoolean(true)
                    scope.launch {
                        try {
                            val pickedName = withContext(Dispatchers.IO) { resolveDisplayFileName(uri) }
                            val inferredSlot = GgufModelCatalog.inferSlotFromName(pickedName)
                            val isChiboardGguf = inferredSlot == GgufModelSlot.CHIBOARD
                            val targetFileName = GgufModelCatalog.sanitizeGgufFileName(pickedName, inferredSlot)
                            val destTarget = File(modelsDir, targetFileName)
                            val (ok, sqliteOkAfter, inventoryAfter, destMb) = withContext(Dispatchers.IO) {
                                val imported = synchronized(ggufIoLock) {
                                    importGgufUri(uri, destTarget) { copiedMb ->
                                        if (progressActive.get()) {
                                            mainHandler.post {
                                                if (progressActive.get()) {
                                                    val lang = NeximeUiLocale.currentLang(selfActivity)
                                                    val label = if (isChiboardGguf) {
                                                        NeximeUiLocale.tr(lang, "驰笔整句 GGUF", "Chiboard GGUF", "Chiboard GGUF")
                                                    } else {
                                                        NeximeUiLocale.tr(lang, "GGUF 模型", "GGUF model", "GGUF モデル")
                                                    }
                                                    importStatus = NeximeUiLocale.tr(
                                                        lang,
                                                        "正在导入 $label (${copiedMb} MB)...",
                                                        "Importing $label (${copiedMb} MB)...",
                                                        "$label をインポート中 (${copiedMb} MB)..."
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                val targetInfo = inspectModelFilesIo(sqliteTarget, destTarget)
                                val success = imported && targetInfo.ggufPresent
                                val nextMainPref = if (success && !isChiboardGguf) {
                                    targetFileName
                                } else {
                                    prefs.getString(NeximeInputMethodService.PREF_SELECTED_GGUF_FILE, selectedMainGgufFile)
                                }
                                val nextCbPref = if (success && isChiboardGguf) {
                                    targetFileName
                                } else {
                                    prefs.getString(NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE, selectedChiboardGgufFile)
                                }
                                val inv = GgufModelCatalog.scanInstalledModels(modelsDir, nextMainPref, nextCbPref)
                                Quadruple(
                                    success,
                                    targetInfo.sqlitePresent,
                                    inv,
                                    targetInfo.ggufSizeMb
                                )
                            }
                            progressActive.set(false)
                            val lang = NeximeUiLocale.currentLang(selfActivity)
                            if (ok) {
                                if (!isChiboardGguf) {
                                    NeximeAssetInstaller.markCustomGgufImported(selfActivity)
                                }
                                val nextEpoch = prefs.getLongCompat(NeximeInputMethodService.PREF_MODEL_EPOCH, 0L) + 1L
                                prefs.edit()
                                    .putString(
                                        if (isChiboardGguf) {
                                            NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE
                                        } else {
                                            NeximeInputMethodService.PREF_SELECTED_GGUF_FILE
                                        },
                                        targetFileName
                                    )
                                    .putLong(NeximeInputMethodService.PREF_MODEL_EPOCH, nextEpoch)
                                    .apply()
                                applyGgufInventory(sqliteOkAfter, inventoryAfter)
                                importStatus = NeximeUiLocale.tr(
                                    lang,
                                    "已导入并启用 $targetFileName（${destMb} MB）",
                                    "Imported & selected $targetFileName (${destMb} MB)",
                                    "$targetFileName をインポートして有効化しました（${destMb} MB）"
                                )
                            } else {
                                applyGgufInventory(sqliteOkAfter, inventoryAfter)
                                importStatus = NeximeUiLocale.tr(
                                    lang,
                                    "导入失败，请选择有效的 .gguf 模型文件（需包含 GGUF 文件头且 >= 10 MB）",
                                    "Import failed: please select a valid .gguf file (valid GGUF header and >= 10 MB)",
                                    "インポート失敗：有効な .gguf ファイルを選択してください（GGUF ヘッダー必須・10 MB 以上）"
                                )
                            }
                        } finally {
                            progressActive.set(false)
                            isGgufBusy = false
                        }
                    }
                }

                val micPermLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    hasMicPermission = granted || VoicePermissionActivity.hasAudioPermission(context)
                    Toast.makeText(
                        selfActivity,
                        if (hasMicPermission) "麦克风权限已授权，可直接使用语音输入" else "未授予麦克风权限",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                val screenshotPermLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    val fullNow = granted || MediaPermissionActivity.hasFullMediaPermission(context)
                    hasScreenshotMediaPerm = fullNow
                    hasPartialMediaPerm = MediaPermissionActivity.hasPartialMediaPermissionOnly(context)
                    if (fullNow) {
                        Toast.makeText(
                            selfActivity,
                            "已开启截屏自动感知（截屏后打开键盘即可直接粘贴）",
                            Toast.LENGTH_SHORT
                        ).show()
                        if (intent?.getBooleanExtra("request_screenshot_permission", false) == true) {
                            finish()
                        }
                    } else if (hasPartialMediaPerm) {
                        Toast.makeText(
                            selfActivity,
                            "当前仅允许访问所选照片；自动感知新截屏需授予「全部允许」权限",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            selfActivity,
                            "未授予相册权限（复制图片到系统剪贴板仍可免权限直接粘贴）",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                LaunchedEffect(screenshotPermRequestEpoch) {
                    if (intent?.getBooleanExtra("request_screenshot_permission", false) == true) {
                        intent?.removeExtra("request_screenshot_permission")
                        if (!MediaPermissionActivity.hasFullMediaPermission(context)) {
                            val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                Manifest.permission.READ_MEDIA_IMAGES
                            } else {
                                Manifest.permission.READ_EXTERNAL_STORAGE
                            }
                            screenshotPermLauncher.launch(perm)
                        } else {
                            Toast.makeText(
                                selfActivity,
                                "截屏自动感知已处于开启状态",
                                Toast.LENGTH_SHORT
                            ).show()
                            finish()
                        }
                    }
                }

                val systemDark = isSystemInDarkTheme()
                val useDarkTheme = when (themeMode) {
                    "dark" -> true
                    "light" -> false
                    else -> systemDark
                }
                val hostView = LocalView.current
                SideEffect {
                    val win = selfActivity.window ?: return@SideEffect
                    WindowCompat.getInsetsController(win, hostView).apply {
                        isAppearanceLightStatusBars = !useDarkTheme
                        isAppearanceLightNavigationBars = !useDarkTheme
                    }
                }
                val colorScheme = remember(themeMode, colorPreset, useDarkTheme, context) {
                    val useDynamic = colorPreset == NeximeColorPreset.DYNAMIC.id &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    if (useDynamic) {
                        if (useDarkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
                    } else if (useDarkTheme) {
                        darkColorScheme(
                            primary = Color(0xFFA8C7FA),
                            onPrimary = Color(0xFF062E6F),
                            primaryContainer = Color(0xFF0842A0),
                            onPrimaryContainer = Color(0xFFD3E3FD),
                            secondaryContainer = Color(0xFF282C34),
                            onSecondaryContainer = Color(0xFFE2E5EC),
                            background = Color(0xFF131314),
                            onBackground = Color(0xFFE3E3E3),
                            surface = Color(0xFF1E1F20),
                            onSurface = Color(0xFFE3E3E3),
                            surfaceVariant = Color(0xFF282A2C),
                            onSurfaceVariant = Color(0xFFC4C7C5),
                            outlineVariant = Color(0xFF444746)
                        )
                    } else {
                        lightColorScheme(
                            primary = Color(0xFF0B57D0),
                            onPrimary = Color(0xFFFFFFFF),
                            primaryContainer = Color(0xFFD3E3FD),
                            onPrimaryContainer = Color(0xFF041E49),
                            secondaryContainer = Color(0xFFE8EEF7),
                            onSecondaryContainer = Color(0xFF1E293B),
                            background = Color(0xFFF8FAFD),
                            onBackground = Color(0xFF1F1F1F),
                            surface = Color(0xFFFFFFFF),
                            onSurface = Color(0xFF1F1F1F),
                            surfaceVariant = Color(0xFFEEF2F8),
                            onSurfaceVariant = Color(0xFF444746),
                            outlineVariant = Color(0xFFDADCE0)
                        )
                    }
                }

                MaterialTheme(colorScheme = colorScheme) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        RenderBoundSettingsScreen(
                            hostState = hostState,
                            useDarkTheme = useDarkTheme,
                            externalDictPicker = externalDictPicker,
                            ggufPicker = ggufPicker,
                            micPermLauncher = micPermLauncher,
                            screenshotPermLauncher = screenshotPermLauncher
                        )
                    }
                }
            }
        }
    }

    internal fun inspectImeOnboardingStatus(context: Context): ImeOnboardingStatus {
        val imm = runCatching {
            context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        }.getOrNull()
        val isEnabled = runCatching {
            imm?.enabledInputMethodList?.any { it.packageName == context.packageName } == true
        }.getOrDefault(false)
        val defaultIme = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        }.getOrNull().orEmpty()
        val isDefault = defaultIme.startsWith("${context.packageName}/")
        return ImeOnboardingStatus(isEnabled = isEnabled, isDefault = isDefault)
    }

    internal fun inspectModelFilesIo(sqliteTarget: File, ggufTarget: File): ModelFileStatus {
        val sqliteOk = runCatching {
            sqliteTarget.exists() && sqliteTarget.isFile && sqliteTarget.length() >= MIN_VALID_SQLITE_BYTES
        }.getOrDefault(false)
        val ggufLen = runCatching {
            if (ggufTarget.exists() && ggufTarget.isFile && hasGgufMagic(ggufTarget)) {
                ggufTarget.length()
            } else {
                0L
            }
        }.getOrDefault(0L)
        val ggufOk = ggufLen >= MIN_VALID_GGUF_BYTES
        val ggufMb = if (ggufOk) (ggufLen / (1024L * 1024L)).toInt() else 0
        return ModelFileStatus(
            sqlitePresent = sqliteOk,
            ggufPresent = ggufOk,
            ggufSizeMb = ggufMb
        )
    }

    internal fun hasGgufMagic(file: File): Boolean {
        return runCatching {
            if (!file.exists() || !file.isFile || file.length() < 8L) return false
            val header = ByteArray(4)
            FileInputStream(file).use { fis ->
                var off = 0
                while (off < 4) {
                    val r = fis.read(header, off, 4 - off)
                    if (r < 0) return false
                    off += r
                }
            }
            isGgufMagicBytes(header)
        }.getOrDefault(false)
    }

    internal fun isGgufMagicBytes(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x47.toByte() &&
            bytes[1] == 0x47.toByte() &&
            bytes[2] == 0x55.toByte() &&
            bytes[3] == 0x46.toByte()
    }

    internal fun readUserDictCount(userDictFile: File): Int {
        if (!userDictFile.exists() || !userDictFile.isFile || userDictFile.length() == 0L) {
            return 0
        }
        return runCatching {
            SQLiteDatabase.openDatabase(
                userDictFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ).use { db ->
                val hasTable = db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='user_words' LIMIT 1",
                    null
                ).use { it.moveToFirst() }
                if (!hasTable) {
                    0
                } else {
                    db.rawQuery("SELECT COUNT(*) FROM user_words", null).use { c ->
                        if (c.moveToFirst()) c.getInt(0) else 0
                    }
                }
            }
        }.getOrDefault(0)
    }

    internal fun readUserShortcutsIo(userDictFile: File): List<UserShortcut> =
        UserLearningDictionary.readUserShortcutsIo(userDictFile)

    internal fun readBlockedWordsIo(userDictFile: File): Set<String> =
        UserLearningDictionary.readBlockedWordsIo(userDictFile)

    internal fun readExternalDictCount(userDictFile: File): Int {
        return runCatching {
            if (!userDictFile.exists() || !userDictFile.isFile || userDictFile.length() == 0L) return 0
            ExternalDictImporter.countExternalWords(userDictFile)
        }.getOrDefault(0)
    }

    internal fun queryOpenableSize(uri: Uri): Long {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else -1L
                } else {
                    -1L
                }
            } ?: -1L
        }.getOrDefault(-1L)
    }

    internal fun resolveDisplayFileName(uri: Uri): String {
        val queried = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
        if (!queried.isNullOrBlank()) return queried
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "external_dict.txt"
    }

    internal fun importGgufUri(uri: Uri, targetFile: File, onProgressMb: (Int) -> Unit): Boolean {
        val parentDir = targetFile.parentFile ?: filesDir
        parentDir.mkdirs()
        @Suppress("DEPRECATION")
        val tmpFile = File(
            parentDir,
            "${targetFile.name}.${Process.myPid()}_${Thread.currentThread().id}.importing"
        )
        var replaced = false
        return try {
            runCatching {
                var total = 0L
                val magic = ByteArray(4)
                var magicCollected = 0

                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(256 * 1024)
                        var lastReportedMb = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue

                            if (magicCollected < 4) {
                                val take = minOf(4 - magicCollected, n)
                                System.arraycopy(buf, 0, magic, magicCollected, take)
                                magicCollected += take
                                if (magicCollected == 4 && !isGgufMagicBytes(magic)) {
                                    return@runCatching false
                                }
                            }

                            output.write(buf, 0, n)
                            total += n
                            val mb = (total / (1024L * 1024L)).toInt()
                            if (mb != lastReportedMb && mb % 10 == 0) {
                                lastReportedMb = mb
                                onProgressMb(mb)
                            }
                        }
                        output.flush()
                        runCatching { output.fd.sync() }
                    }
                } ?: return@runCatching false

                if (magicCollected < 4 || !isGgufMagicBytes(magic)) {
                    return@runCatching false
                }
                if (total < MIN_VALID_GGUF_BYTES || tmpFile.length() < MIN_VALID_GGUF_BYTES) {
                    return@runCatching false
                }

                replaced = atomicReplaceFile(tmpFile, targetFile)
                replaced
            }.getOrDefault(false)
        } finally {
            if (!replaced && tmpFile.exists()) {
                runCatching { tmpFile.delete() }
            }
        }
    }

    internal fun atomicReplaceFile(tmpFile: File, targetFile: File): Boolean {
        return runCatching {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            true
        }.recoverCatching {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
            true
        }.getOrElse {
            tmpFile.renameTo(targetFile)
        }
    }
}
