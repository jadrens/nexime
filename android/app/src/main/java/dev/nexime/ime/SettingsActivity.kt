package dev.nexime.ime

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Gboard Material 3 Settings, Ergonomics & Height Customizer, External Dictionary Importer,
 * GGUF Model Importer & Live Testbench Activity for Nexime Android IME.
 */
class SettingsActivity : ComponentActivity() {

    companion object {
        private const val MIN_VALID_GGUF_BYTES = 10_000_000L
        private const val MIN_VALID_SQLITE_BYTES = 1_000_000L
        private const val MAX_EXTERNAL_DICT_BYTES = 64L * 1024L * 1024L
        private val ggufIoLock = Any()
    }

    private class DictStreamTooLargeException(message: String) : IOException(message)

    private class BoundedInputStream(
        delegate: InputStream,
        private val maxBytes: Long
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

    private data class ModelFileStatus(
        val sqlitePresent: Boolean,
        val ggufPresent: Boolean,
        val ggufSizeMb: Int
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
        val mainHandler = Handler(Looper.getMainLooper())
        val modelsDir = File(filesDir, "models")
        val ggufTarget = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf")
        val sqliteTarget = File(modelsDir, "rime_base_words.sqlite")
        val userDictTarget = File(modelsDir, "user_dict.sqlite")

        setContent {
            val scope = rememberCoroutineScope()

            var selectedSchema by remember {
                mutableStateOf(
                    prefs.getString(NeximeInputMethodService.PREF_SCHEMA_ID, "microsoft") ?: "microsoft"
                )
            }
            var themeMode by remember {
                mutableStateOf(
                    prefs.getString(NeximeInputMethodService.PREF_THEME_MODE, "system") ?: "system"
                )
            }
            var bottomPaddingDp by remember {
                mutableIntStateOf(
                    prefs.getInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, 8).coerceIn(0, 96)
                )
            }
            var respectNavBarInset by remember {
                mutableStateOf(
                    prefs.getBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, true)
                )
            }
            var keyboardHeightPercent by remember {
                mutableIntStateOf(
                    prefs.getInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100).coerceIn(75, 130)
                )
            }
            var keyboardWidthPercent by remember {
                mutableIntStateOf(
                    prefs.getInt(NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT, 100).coerceIn(72, 100)
                )
            }
            var keyboardOffsetXDp by remember {
                mutableIntStateOf(
                    prefs.getInt(NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP, 0).coerceIn(-80, 80)
                )
            }
            var oneHandedMode by remember {
                val raw = prefs.getString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, "off") ?: "off"
                mutableStateOf(if (raw == "left" || raw == "right") raw else "off")
            }
            var showNumberRow by remember {
                mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, false))
            }
            var showShuangpinHints by remember {
                mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, false))
            }
            var inlineComposing by remember {
                mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, false))
            }
            var hapticEnabled by remember {
                mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, true))
            }
            var typoTolerant by remember {
                mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true))
            }

            var userDictCount by remember { mutableIntStateOf(0) }
            var externalDictCount by remember { mutableIntStateOf(0) }
            var dictImportStatus by remember { mutableStateOf("") }
            var isDictBusy by remember { mutableStateOf(false) }

            var ggufPresent by remember { mutableStateOf(false) }
            var ggufSizeMb by remember { mutableIntStateOf(0) }
            var sqlitePresent by remember { mutableStateOf(false) }
            var importStatus by remember { mutableStateOf("") }
            var isGgufBusy by remember { mutableStateOf(false) }
            var sandboxText by remember { mutableStateOf("") }
            var initialLoadDone by remember { mutableStateOf(false) }

            var dictCountJob by remember { mutableStateOf<Job?>(null) }

            suspend fun refreshDictCountsSuspend() {
                val (uCount, extCount) = withContext(Dispatchers.IO) {
                    readUserDictCount(userDictTarget) to readExternalDictCount(userDictTarget)
                }
                userDictCount = uCount
                externalDictCount = extCount
            }

            fun refreshDictCountsAsync() {
                dictCountJob?.cancel()
                dictCountJob = scope.launch {
                    refreshDictCountsSuspend()
                }
            }

            // Stay bidirectionally synchronized with live in-keyboard Resize/Reposition overlay & toolbar toggles
            DisposableEffect(prefs) {
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
                    when (key) {
                        NeximeInputMethodService.PREF_SCHEMA_ID -> {
                            selectedSchema = sp.getString(NeximeInputMethodService.PREF_SCHEMA_ID, "microsoft") ?: "microsoft"
                        }
                        NeximeInputMethodService.PREF_THEME_MODE -> {
                            themeMode = sp.getString(NeximeInputMethodService.PREF_THEME_MODE, "system") ?: "system"
                        }
                        NeximeInputMethodService.PREF_BOTTOM_PADDING_DP -> {
                            bottomPaddingDp = sp.getInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, 8).coerceIn(0, 96)
                        }
                        NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET -> {
                            respectNavBarInset = sp.getBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, true)
                        }
                        NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT -> {
                            keyboardHeightPercent = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100).coerceIn(75, 130)
                        }
                        NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT -> {
                            keyboardWidthPercent = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT, 100).coerceIn(72, 100)
                        }
                        NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP -> {
                            keyboardOffsetXDp = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP, 0).coerceIn(-80, 80)
                        }
                        NeximeInputMethodService.PREF_ONE_HANDED_MODE -> {
                            val rawOh = sp.getString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, "off") ?: "off"
                            oneHandedMode = if (rawOh == "left" || rawOh == "right") rawOh else "off"
                        }
                        NeximeInputMethodService.PREF_SHOW_NUMBER_ROW -> {
                            showNumberRow = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, false)
                        }
                        NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS -> {
                            showShuangpinHints = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, false)
                        }
                        NeximeInputMethodService.PREF_INLINE_COMPOSING -> {
                            inlineComposing = sp.getBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, false)
                        }
                        NeximeInputMethodService.PREF_HAPTIC_ENABLED -> {
                            hapticEnabled = sp.getBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, true)
                        }
                        NeximeInputMethodService.PREF_TYPO_TOLERANT -> {
                            typoTolerant = sp.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true)
                        }
                        NeximeInputMethodService.PREF_USER_DICT_EPOCH,
                        NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH -> {
                            refreshDictCountsAsync()
                        }
                        null -> {
                            selectedSchema = sp.getString(NeximeInputMethodService.PREF_SCHEMA_ID, "microsoft") ?: "microsoft"
                            themeMode = sp.getString(NeximeInputMethodService.PREF_THEME_MODE, "system") ?: "system"
                            bottomPaddingDp = sp.getInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, 8).coerceIn(0, 96)
                            respectNavBarInset = sp.getBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, true)
                            keyboardHeightPercent = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100).coerceIn(75, 130)
                            keyboardWidthPercent = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT, 100).coerceIn(72, 100)
                            keyboardOffsetXDp = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP, 0).coerceIn(-80, 80)
                            val rawOh = sp.getString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, "off") ?: "off"
                            oneHandedMode = if (rawOh == "left" || rawOh == "right") rawOh else "off"
                            showNumberRow = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, false)
                            showShuangpinHints = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, false)
                            inlineComposing = sp.getBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, false)
                            hapticEnabled = sp.getBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, true)
                            typoTolerant = sp.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true)
                            refreshDictCountsAsync()
                        }
                    }
                }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                onDispose {
                    prefs.unregisterOnSharedPreferenceChangeListener(listener)
                }
            }

            DisposableEffect(Unit) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME && initialLoadDone) {
                        refreshDictCountsAsync()
                    }
                }
                this@SettingsActivity.lifecycle.addObserver(observer)
                onDispose {
                    this@SettingsActivity.lifecycle.removeObserver(observer)
                }
            }

            LaunchedEffect(sandboxText) {
                if (!initialLoadDone) return@LaunchedEffect
                delay(300L)
                refreshDictCountsSuspend()
            }

            LaunchedEffect(Unit) {
                val (status, hasBundledGguf) = withContext(Dispatchers.IO) {
                    modelsDir.mkdirs()
                    NeximeAssetInstaller.ensureBundledAssetsExtracted(this@SettingsActivity)
                    inspectModelFilesIo(sqliteTarget, ggufTarget) to
                        NeximeAssetInstaller.hasBundledGgufAsset(this@SettingsActivity)
                }
                sqlitePresent = status.sqlitePresent
                ggufPresent = status.ggufPresent
                ggufSizeMb = status.ggufSizeMb
                refreshDictCountsAsync()
                initialLoadDone = true

                if (!ggufPresent && hasBundledGguf && !isGgufBusy) {
                    isGgufBusy = true
                    importStatus = "正在解压内置 Qwen3-0.6B 模型..."
                    val progressActive = AtomicBoolean(true)
                    try {
                        val extractedStatus = withContext(Dispatchers.IO) {
                            val ok = synchronized(ggufIoLock) {
                                NeximeAssetInstaller.ensureBundledGgufExtracted(this@SettingsActivity) { mb ->
                                    if (progressActive.get()) {
                                        mainHandler.post {
                                            if (progressActive.get()) {
                                                importStatus = "正在解压内置 Qwen3-0.6B 模型 (${mb} MB)..."
                                            }
                                        }
                                    }
                                }
                            }
                            ok to inspectModelFilesIo(sqliteTarget, ggufTarget)
                        }
                        progressActive.set(false)
                        val (extracted, updated) = extractedStatus
                        sqlitePresent = updated.sqlitePresent
                        ggufPresent = updated.ggufPresent
                        ggufSizeMb = updated.ggufSizeMb
                        if (extracted && updated.ggufPresent) {
                            val nextEpoch = prefs.getLong(NeximeInputMethodService.PREF_MODEL_EPOCH, 0L) + 1L
                            prefs.edit().putLong(NeximeInputMethodService.PREF_MODEL_EPOCH, nextEpoch).apply()
                            importStatus = "内置 Qwen3-0.6B 模型已就绪（${updated.ggufSizeMb} MB）"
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
                                NeximeAssetInstaller.ensureBundledAssetsExtracted(this@SettingsActivity)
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
                            val nextEpoch = prefs.getLong(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, 0L) + 1L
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
                        val (ok, updated) = withContext(Dispatchers.IO) {
                            val imported = synchronized(ggufIoLock) {
                                importGgufUri(uri, ggufTarget) { copiedMb ->
                                    if (progressActive.get()) {
                                        mainHandler.post {
                                            if (progressActive.get()) {
                                                importStatus = "正在导入 GGUF 模型 (${copiedMb} MB)..."
                                            }
                                        }
                                    }
                                }
                            }
                            imported to inspectModelFilesIo(sqliteTarget, ggufTarget)
                        }
                        progressActive.set(false)
                        sqlitePresent = updated.sqlitePresent
                        ggufPresent = updated.ggufPresent
                        ggufSizeMb = updated.ggufSizeMb
                        if (ok && updated.ggufPresent) {
                            val nextEpoch = prefs.getLong(NeximeInputMethodService.PREF_MODEL_EPOCH, 0L) + 1L
                            prefs.edit().putLong(NeximeInputMethodService.PREF_MODEL_EPOCH, nextEpoch).apply()
                            importStatus = "Qwen3-0.6B GGUF 模型导入完成（${updated.ggufSizeMb} MB）"
                        } else {
                            importStatus = "导入失败，请选择有效的 .gguf 模型文件（需包含 GGUF 文件头且 >= 10 MB）"
                        }
                    } finally {
                        progressActive.set(false)
                        isGgufBusy = false
                    }
                }
            }

            val context = LocalContext.current
            var hasScreenshotMediaPerm by remember {
                mutableStateOf(AndroidClipboardStore.hasMediaReadPermission(context))
            }
            val screenshotPermLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission()
            ) { granted ->
                hasScreenshotMediaPerm = granted || AndroidClipboardStore.hasMediaReadPermission(context)
                if (hasScreenshotMediaPerm) {
                    Toast.makeText(
                        this@SettingsActivity,
                        "已开启截屏自动感知（截屏后打开键盘即可直接粘贴）",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (intent?.getBooleanExtra("request_screenshot_permission", false) == true) {
                        finish()
                    }
                } else {
                    Toast.makeText(
                        this@SettingsActivity,
                        "未授予相册权限（复制图片到系统剪贴板仍可免权限直接粘贴）",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            LaunchedEffect(Unit) {
                if (intent?.getBooleanExtra("request_screenshot_permission", false) == true) {
                    intent?.removeExtra("request_screenshot_permission")
                    if (!AndroidClipboardStore.hasMediaReadPermission(context)) {
                        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            Manifest.permission.READ_MEDIA_IMAGES
                        } else {
                            Manifest.permission.READ_EXTERNAL_STORAGE
                        }
                        screenshotPermLauncher.launch(perm)
                    } else {
                        Toast.makeText(
                            this@SettingsActivity,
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
            val colorScheme = remember(themeMode, useDarkTheme, context) {
                if (themeMode == "system" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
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
                    NeximeSettingsScreen(
                        selectedSchema = selectedSchema,
                        themeMode = themeMode,
                        bottomPaddingDp = bottomPaddingDp,
                        respectNavBarInset = respectNavBarInset,
                        keyboardHeightPercent = keyboardHeightPercent,
                        keyboardWidthPercent = keyboardWidthPercent,
                        keyboardOffsetXDp = keyboardOffsetXDp,
                        oneHandedMode = oneHandedMode,
                        showNumberRow = showNumberRow,
                        showShuangpinHints = showShuangpinHints,
                        inlineComposing = inlineComposing,
                        hapticEnabled = hapticEnabled,
                        typoTolerant = typoTolerant,
                        userDictCount = userDictCount,
                        externalDictCount = externalDictCount,
                        dictImportStatus = dictImportStatus,
                        isDictBusy = isDictBusy,
                        ggufPresent = ggufPresent,
                        ggufSizeMb = ggufSizeMb,
                        sqlitePresent = sqlitePresent,
                        jniLoaded = NativeEngineBridge.isNativeLibraryLoaded,
                        importStatus = importStatus,
                        isGgufBusy = isGgufBusy,
                        sandboxText = sandboxText,
                        onSandboxChange = { sandboxText = it },
                        onOpenSystemImeSettings = {
                            runCatching {
                                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                            }
                        },
                        onShowImePicker = {
                            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.showInputMethodPicker()
                        },
                        onUpdateBottomPaddingDp = { dp ->
                            val clamped = dp.coerceIn(0, 96)
                            if (clamped != bottomPaddingDp) {
                                bottomPaddingDp = clamped
                                prefs.edit().putInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, clamped).apply()
                            }
                        },
                        onToggleRespectNavBarInset = { enabled ->
                            if (enabled != respectNavBarInset) {
                                respectNavBarInset = enabled
                                prefs.edit().putBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, enabled).apply()
                            }
                        },
                        onUpdateKeyboardHeightPercent = { percent ->
                            val clamped = percent.coerceIn(75, 130)
                            if (clamped != keyboardHeightPercent) {
                                keyboardHeightPercent = clamped
                                prefs.edit().putInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, clamped).apply()
                            }
                        },
                        onUpdateKeyboardWidthPercent = { percent ->
                            val clamped = percent.coerceIn(72, 100)
                            if (clamped != keyboardWidthPercent) {
                                keyboardWidthPercent = clamped
                                prefs.edit().putInt(NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT, clamped).apply()
                            }
                        },
                        onUpdateKeyboardOffsetXDp = { offsetDp ->
                            val clamped = offsetDp.coerceIn(-80, 80)
                            if (clamped != keyboardOffsetXDp) {
                                keyboardOffsetXDp = clamped
                                prefs.edit().putInt(NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP, clamped).apply()
                            }
                        },
                        onResetKeyboardDimensions = {
                            bottomPaddingDp = 8
                            respectNavBarInset = true
                            keyboardHeightPercent = 100
                            keyboardWidthPercent = 100
                            keyboardOffsetXDp = 0
                            prefs.edit()
                                .putInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, 8)
                                .putBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, true)
                                .putInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100)
                                .putInt(NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT, 100)
                                .putInt(NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP, 0)
                                .apply()
                        },
                        onSelectOneHandedMode = { mode ->
                            val normalized = if (mode == "left" || mode == "right") mode else "off"
                            if (normalized != oneHandedMode) {
                                oneHandedMode = normalized
                                prefs.edit().putString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, normalized).apply()
                            }
                        },
                        onSelectThemeMode = { mode ->
                            if (mode != themeMode) {
                                themeMode = mode
                                prefs.edit().putString(NeximeInputMethodService.PREF_THEME_MODE, mode).apply()
                            }
                        },
                        onToggleNumberRow = { enabled ->
                            if (enabled != showNumberRow) {
                                showNumberRow = enabled
                                prefs.edit().putBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, enabled).apply()
                            }
                        },
                        onToggleShuangpinHints = { enabled ->
                            if (enabled != showShuangpinHints) {
                                showShuangpinHints = enabled
                                prefs.edit().putBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, enabled).apply()
                            }
                        },
                        onToggleInlineComposing = { enabled ->
                            if (enabled != inlineComposing) {
                                inlineComposing = enabled
                                prefs.edit().putBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, enabled).apply()
                            }
                        },
                        onToggleHaptic = { enabled ->
                            if (enabled != hapticEnabled) {
                                hapticEnabled = enabled
                                prefs.edit().putBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, enabled).apply()
                            }
                        },
                        onToggleTypo = { enabled ->
                            if (enabled != typoTolerant) {
                                typoTolerant = enabled
                                prefs.edit().putBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, enabled).apply()
                            }
                        },
                        onSelectSchema = { id ->
                            if (id != selectedSchema) {
                                selectedSchema = id
                                prefs.edit().putString(NeximeInputMethodService.PREF_SCHEMA_ID, id).apply()
                            }
                        },
                        onImportExternalDict = {
                            if (!isDictBusy) {
                                externalDictPicker.launch(arrayOf("*/*"))
                            }
                        },
                        onClearExternalDict = {
                            if (!isDictBusy) {
                                isDictBusy = true
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            runCatching { ExternalDictImporter.clearExternalWords(userDictTarget) }
                                        }
                                        val nextEpoch = prefs.getLong(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, 0L) + 1L
                                        prefs.edit().putLong(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, nextEpoch).apply()
                                        dictImportStatus = "已清空外部导入词库"
                                        refreshDictCountsAsync()
                                    } finally {
                                        isDictBusy = false
                                    }
                                }
                            }
                        },
                        onClearUserDict = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    if (userDictTarget.exists() && userDictTarget.length() > 0L) {
                                        runCatching { AndroidUserDict(userDictTarget).use { it.clearAll() } }
                                    }
                                }
                                val nextEpoch = prefs.getLong(NeximeInputMethodService.PREF_USER_DICT_EPOCH, 0L) + 1L
                                prefs.edit().putLong(NeximeInputMethodService.PREF_USER_DICT_EPOCH, nextEpoch).apply()
                                refreshDictCountsAsync()
                                Toast.makeText(
                                    this@SettingsActivity,
                                    "已清空个人自学习词频",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        onImportGguf = {
                            if (!isGgufBusy) {
                                ggufPicker.launch(arrayOf("*/*"))
                            }
                        }
                    )
                }
            }
        }
    }

    private fun inspectModelFilesIo(sqliteTarget: File, ggufTarget: File): ModelFileStatus {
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

    private fun hasGgufMagic(file: File): Boolean {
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

    private fun isGgufMagicBytes(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x47.toByte() &&
            bytes[1] == 0x47.toByte() &&
            bytes[2] == 0x55.toByte() &&
            bytes[3] == 0x46.toByte()
    }

    private fun readUserDictCount(userDictFile: File): Int {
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

    private fun readExternalDictCount(userDictFile: File): Int {
        return runCatching {
            if (!userDictFile.exists() || !userDictFile.isFile || userDictFile.length() == 0L) return 0
            ExternalDictImporter.countExternalWords(userDictFile)
        }.getOrDefault(0)
    }

    private fun queryOpenableSize(uri: Uri): Long {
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

    private fun resolveDisplayFileName(uri: Uri): String {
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

    private fun importGgufUri(uri: Uri, targetFile: File, onProgressMb: (Int) -> Unit): Boolean {
        val parentDir = targetFile.parentFile ?: filesDir
        parentDir.mkdirs()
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

    private fun atomicReplaceFile(tmpFile: File, targetFile: File): Boolean {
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

private data class ThemeOption(
    val id: String,
    val title: String,
    val subtitle: String
)

private val THEME_OPTIONS = listOf(
    ThemeOption("system", "跟随系统", "Material You"),
    ThemeOption("dark", "深色 GM3", "Gboard Dark"),
    ThemeOption("light", "浅色 GM3", "Gboard Light")
)

private data class OneHandedOption(
    val id: String,
    val title: String
)

private val ONE_HANDED_OPTIONS = listOf(
    OneHandedOption("off", "关闭"),
    OneHandedOption("left", "左手"),
    OneHandedOption("right", "右手")
)

private val BOTTOM_PADDING_PRESETS = listOf(
    0 to "0dp 贴底",
    8 to "8dp 默认",
    28 to "28dp 舒适",
    64 to "64dp 悬浮"
)

private val HEIGHT_PERCENT_PRESETS = listOf(
    88 to "紧凑 88%",
    100 to "标准 100%",
    112 to "加高 112%"
)

private val WIDTH_PERCENT_PRESETS = listOf(
    78 to "紧凑 78%",
    88 to "适中 88%",
    100 to "铺满 100%"
)

private val OFFSET_X_PRESETS = listOf(
    -40 to "左移 -40dp",
    0 to "居中 0dp",
    40 to "右移 +40dp"
)

@Composable
private fun Gm3IntSlider(
    value: Int,
    onValueChange: (Int) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier
) {
    var isDragging by remember { mutableStateOf(false) }
    var sliderPos by remember {
        mutableFloatStateOf(value.toFloat().coerceIn(valueRange.start, valueRange.endInclusive))
    }
    LaunchedEffect(value, isDragging) {
        if (!isDragging) {
            sliderPos = value.toFloat().coerceIn(valueRange.start, valueRange.endInclusive)
        }
    }
    Slider(
        value = sliderPos,
        onValueChange = { raw ->
            isDragging = true
            val clamped = raw.coerceIn(valueRange.start, valueRange.endInclusive)
            sliderPos = clamped
            onValueChange(clamped.roundToInt())
        },
        onValueChangeFinished = {
            isDragging = false
            val snapped = sliderPos.roundToInt().toFloat().coerceIn(valueRange.start, valueRange.endInclusive)
            sliderPos = snapped
            onValueChange(snapped.roundToInt())
        },
        valueRange = valueRange,
        modifier = modifier
    )
}

@Composable
private fun NeximeSettingsScreen(
    selectedSchema: String,
    themeMode: String,
    bottomPaddingDp: Int,
    respectNavBarInset: Boolean,
    keyboardHeightPercent: Int,
    keyboardWidthPercent: Int,
    keyboardOffsetXDp: Int,
    oneHandedMode: String,
    showNumberRow: Boolean,
    showShuangpinHints: Boolean,
    inlineComposing: Boolean,
    hapticEnabled: Boolean,
    typoTolerant: Boolean,
    userDictCount: Int,
    externalDictCount: Int,
    dictImportStatus: String,
    isDictBusy: Boolean,
    ggufPresent: Boolean,
    ggufSizeMb: Int,
    sqlitePresent: Boolean,
    jniLoaded: Boolean,
    importStatus: String,
    isGgufBusy: Boolean,
    sandboxText: String,
    onSandboxChange: (String) -> Unit,
    onOpenSystemImeSettings: () -> Unit,
    onShowImePicker: () -> Unit,
    onUpdateBottomPaddingDp: (Int) -> Unit,
    onToggleRespectNavBarInset: (Boolean) -> Unit,
    onUpdateKeyboardHeightPercent: (Int) -> Unit,
    onUpdateKeyboardWidthPercent: (Int) -> Unit,
    onUpdateKeyboardOffsetXDp: (Int) -> Unit,
    onResetKeyboardDimensions: () -> Unit,
    onSelectOneHandedMode: (String) -> Unit,
    onSelectThemeMode: (String) -> Unit,
    onToggleNumberRow: (Boolean) -> Unit,
    onToggleShuangpinHints: (Boolean) -> Unit,
    onToggleInlineComposing: (Boolean) -> Unit,
    onToggleHaptic: (Boolean) -> Unit,
    onToggleTypo: (Boolean) -> Unit,
    onSelectSchema: (String) -> Unit,
    onImportExternalDict: () -> Unit,
    onClearExternalDict: () -> Unit,
    onClearUserDict: () -> Unit,
    onImportGguf: () -> Unit
) {
    val cs = MaterialTheme.colorScheme

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "Nexime · 千韵输入法",
                color = cs.onBackground,
                fontSize = 23.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Gboard 18.6 Material 3 键盘架构 · 双拼/全拼/五笔86 + 外部词库导入 + Qwen3-0.6B 端侧神经引擎",
                color = cs.onSurfaceVariant,
                fontSize = 12.5.sp,
                lineHeight = 18.sp
            )
        }

        // 1. Quick Enable & Switch IME + Live Sandbox
        Gm3SectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onOpenSystemImeSettings,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("1. 启用 Nexime", fontWeight = FontWeight.SemiBold)
                }
                FilledTonalButton(
                    onClick = onShowImePicker,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("2. 切换输入法", fontWeight = FontWeight.SemiBold)
                }
            }

            OutlinedTextField(
                value = sandboxText,
                onValueChange = onSandboxChange,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                label = {
                    Text("实时输入沙盒（试试 bzj; / viyuruhe / 五笔 gggg / 英文联想）")
                },
                minLines = 2
            )
        }

        // 2. 高度、底部间距与位置换位 (Height, Bottom Spacing, Reposition & One-Handed)
        Gm3SectionCard(title = "高度、底部间距与位置换位") {
            // 2.1 Bottom Spacing Slider (0..96 dp) + Presets
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "底部抬高间距",
                    color = cs.onSurface,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "${bottomPaddingDp} dp",
                    color = cs.primary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Gm3IntSlider(
                value = bottomPaddingDp,
                onValueChange = onUpdateBottomPaddingDp,
                valueRange = 0f..96f,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for ((presetDp, label) in BOTTOM_PADDING_PRESETS) {
                    val active = bottomPaddingDp == presetDp
                    Gm3PresetChip(
                        label = label,
                        active = active,
                        onClick = { onUpdateBottomPaddingDp(presetDp) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Gm3SwitchRow(
                title = "计入系统底部手势条高度",
                subtitle = "关闭后可将键盘彻底贴紧屏幕物理底边；开启后在系统手势条基础上再叠加底部抬高间距",
                checked = respectNavBarInset,
                onCheckedChange = onToggleRespectNavBarInset
            )

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // 2.2 Keyboard Height Percent Slider (75%..130%) + Presets
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "键盘按键区高度",
                    color = cs.onSurface,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "${keyboardHeightPercent}%",
                    color = cs.primary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Gm3IntSlider(
                value = keyboardHeightPercent,
                onValueChange = onUpdateKeyboardHeightPercent,
                valueRange = 75f..130f,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for ((presetPct, label) in HEIGHT_PERCENT_PRESETS) {
                    val active = keyboardHeightPercent == presetPct
                    Gm3PresetChip(
                        label = label,
                        active = active,
                        onClick = { onUpdateKeyboardHeightPercent(presetPct) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // 2.3 Keyboard Width Percent Slider (72%..100%) + Presets
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "键盘宽度 (72% ~ 100%)",
                    color = cs.onSurface,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "${keyboardWidthPercent}%",
                    color = cs.primary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Gm3IntSlider(
                value = keyboardWidthPercent,
                onValueChange = onUpdateKeyboardWidthPercent,
                valueRange = 72f..100f,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for ((presetWidth, label) in WIDTH_PERCENT_PRESETS) {
                    val active = keyboardWidthPercent == presetWidth
                    Gm3PresetChip(
                        label = label,
                        active = active,
                        onClick = { onUpdateKeyboardWidthPercent(presetWidth) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // 2.4 Horizontal Offset X Slider (-80..+80 dp) + Presets + Reset
            val offsetSummary = when {
                keyboardOffsetXDp > 0 -> "+${keyboardOffsetXDp} dp (偏右)"
                keyboardOffsetXDp < 0 -> "${keyboardOffsetXDp} dp (偏左)"
                else -> "0 dp (居中)"
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "水平左右偏移 (-80 ~ +80 dp)",
                    color = cs.onSurface,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = offsetSummary,
                    color = cs.primary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Gm3IntSlider(
                value = keyboardOffsetXDp,
                onValueChange = onUpdateKeyboardOffsetXDp,
                valueRange = -80f..80f,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for ((presetOffset, label) in OFFSET_X_PRESETS) {
                    val active = keyboardOffsetXDp == presetOffset
                    Gm3PresetChip(
                        label = label,
                        active = active,
                        onClick = { onUpdateKeyboardOffsetXDp(presetOffset) },
                        modifier = Modifier.weight(1f)
                    )
                }
                Gm3PresetChip(
                    label = "恢复默认",
                    active = false,
                    onClick = onResetKeyboardDimensions,
                    modifier = Modifier.weight(1f)
                )
            }

            Text(
                text = "与键盘工具栏「位置与尺寸(换位)」面板双向实时同步，支持上抬悬浮与左右平移",
                color = cs.onSurfaceVariant,
                fontSize = 11.5.sp,
                lineHeight = 16.sp
            )

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // 2.5 One-Handed Mode 3-Segment Selector
            Text(
                text = "单手模式",
                color = cs.onSurface,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(cs.surfaceVariant)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for (opt in ONE_HANDED_OPTIONS) {
                    val selected = oneHandedMode == opt.id
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) cs.primaryContainer else Color.Transparent)
                            .border(
                                width = if (selected) 1.dp else 0.dp,
                                color = if (selected) cs.primary else Color.Transparent,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .clickable { onSelectOneHandedMode(opt.id) }
                            .padding(horizontal = 8.dp, vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = opt.title,
                            color = if (selected) cs.onPrimaryContainer else cs.onSurface,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // 3. 键盘布局与外观 (Gboard Layout & Appearance)
        Gm3SectionCard(title = "键盘布局与外观") {
            Text(
                text = "主题模式",
                color = cs.onSurface,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(cs.surfaceVariant)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for (opt in THEME_OPTIONS) {
                    val selected = themeMode == opt.id
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) cs.primaryContainer else Color.Transparent)
                            .border(
                                width = if (selected) 1.dp else 0.dp,
                                color = if (selected) cs.primary else Color.Transparent,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .clickable { onSelectThemeMode(opt.id) }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = opt.title,
                            color = if (selected) cs.onPrimaryContainer else cs.onSurface,
                            fontSize = 12.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = opt.subtitle,
                            color = if (selected) cs.onPrimaryContainer.copy(alpha = 0.8f) else cs.onSurfaceVariant,
                            fontSize = 10.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = "常驻数字行",
                subtitle = "在字母键盘顶部固定显示 1–0 数字行（Gboard 默认关闭，长按首行亦可输入数字）",
                checked = showNumberRow,
                onCheckedChange = onToggleNumberRow
            )

            Gm3SwitchRow(
                title = "按键双拼韵母提示",
                subtitle = "在键帽右上角显示当前双拼方案的声韵母映射（也可在键盘顶部工具栏一键切换）",
                checked = showShuangpinHints,
                onCheckedChange = onToggleShuangpinHints
            )

            Gm3SwitchRow(
                title = "文本框内嵌拼音 (Inline Composing)",
                subtitle = "关闭时遵循 Gboard 默认行为，仅在键盘顶部拼写栏显示分词拼音，避免与目标应用下划线冲突",
                checked = inlineComposing,
                onCheckedChange = onToggleInlineComposing
            )

            Gm3SwitchRow(
                title = "按键触感振动",
                subtitle = "按下按键时立即触发系统 KEYBOARD_TAP 清脆触觉反馈",
                checked = hapticEnabled,
                onCheckedChange = onToggleHaptic
            )

            Gm3SwitchRow(
                title = "邻键纠错容错",
                subtitle = "启用 typo_graph.json 声韵邻键容错与模糊音解码",
                checked = typoTolerant,
                onCheckedChange = onToggleTypo
            )
        }

        // 4. 输入方案 (Shuangpin / Quanpin / Wubi 86)
        Gm3SectionCard(title = "输入方案 (双拼 / 全拼 / 五笔86)") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (schema in ShuangpinDecoder.SCHEMAS.values) {
                    val active = schema.id == selectedSchema
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) cs.primaryContainer else cs.surfaceVariant.copy(alpha = 0.65f))
                            .border(
                                width = 1.dp,
                                color = if (active) cs.primary else Color.Transparent,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .clickable { onSelectSchema(schema.id) }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(CircleShape)
                                .border(
                                    width = if (active) 5.dp else 1.5.dp,
                                    color = if (active) cs.primary else cs.onSurfaceVariant,
                                    shape = CircleShape
                                )
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${schema.name} (${schema.shortName})",
                                color = if (active) cs.onPrimaryContainer else cs.onSurface,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = schema.description,
                                color = if (active) cs.onPrimaryContainer.copy(alpha = 0.82f) else cs.onSurfaceVariant,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }
                }
            }
        }

        // 5. 外部输入法词库导入 (.scel / .dict.yaml / Gboard .zip / .txt)
        Gm3SectionCard(
            title = "外部输入法词库导入 (兼容搜狗 .scel / Rime .dict.yaml / Gboard .zip / 文本词库 .txt)"
        ) {
            Text(
                text = "支持直接导入搜狗细胞词库 (.scel)、Rime 词库 (.dict.yaml)、Gboard 个人字典导出包 (.zip) 以及制表符/空格分隔的 .txt 词表；无拼音词条将自动结合内置字音表注音入库。",
                color = cs.onSurfaceVariant,
                fontSize = 12.sp,
                lineHeight = 17.5.sp
            )

            Text(
                text = "已导入外部词条：${externalDictCount} 条",
                color = cs.onSurface,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onImportExternalDict,
                    enabled = !isDictBusy,
                    modifier = Modifier.weight(1.25f),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text(if (isDictBusy) "正在处理..." else "选择词库文件导入", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onClearExternalDict,
                    enabled = !isDictBusy,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("清空外部导入词库", fontWeight = FontWeight.Medium)
                }
            }

            if (dictImportStatus.isNotEmpty()) {
                Text(
                    text = dictImportStatus,
                    color = cs.primary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // 6. 个人自学习词库 & Qwen3-0.6B 端侧 GGUF 模型导入
        Gm3SectionCard(title = "个人自学习词库与 Qwen3-0.6B 神经引擎") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "个人自学习词库（已学习 ${userDictCount} 条）",
                        color = cs.onSurface,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "自动记忆整句与分步选词词频；在候选栏长按个人词条即可单条删除",
                        color = cs.onSurfaceVariant,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp
                    )
                }
                FilledTonalButton(
                    onClick = onClearUserDict,
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Text("清空自学习词频", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Text(
                text = if (ggufPresent) {
                    "已加载端侧 Qwen3-0.6B GGUF 模型（${ggufSizeMb} MB）· 220ms 停顿预测 · 收起键盘自动休眠释放内存（五笔模式自动跳过大模型，保持 0ms 纯查表响应）"
                } else {
                    "当前已内置 36.5 万词库、五笔86码表与整句 DAG 引擎（开箱即用）；如需端侧 Qwen3-0.6B 语境预测，可点击下方导入 qwen3-0.6b-pinyin-v3-q4_k_m.gguf"
                },
                color = cs.onSurfaceVariant,
                fontSize = 12.5.sp,
                lineHeight = 18.sp
            )

            if (ggufPresent) {
                FilledTonalButton(
                    onClick = onImportGguf,
                    enabled = !isGgufBusy,
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text(if (isGgufBusy) "正在处理模型..." else "更换本地 .gguf 模型文件", fontWeight = FontWeight.Medium)
                }
            } else {
                Button(
                    onClick = onImportGguf,
                    enabled = !isGgufBusy,
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text(if (isGgufBusy) "正在处理模型..." else "导入本地 .gguf 模型文件", fontWeight = FontWeight.SemiBold)
                }
            }

            if (importStatus.isNotEmpty()) {
                Text(
                    text = importStatus,
                    color = cs.primary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Text(
                text = "JNI C++ 引擎: ${if (jniLoaded) "llama.cpp + SQLite 已就绪" else "未加载"} · " +
                    "词库: ${if (sqlitePresent) "36.5万词 + 五笔86已挂载" else "正在解压内置词库"} · " +
                    "GGUF: ${if (ggufPresent) "已就绪 (${ggufSizeMb} MB)" else "未导入 (可选)"}",
                color = cs.onSurfaceVariant,
                fontSize = 11.5.sp,
                lineHeight = 16.sp
            )
        }

        Spacer(modifier = Modifier.height(6.dp))
    }
}

@Composable
private fun Gm3PresetChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) cs.primaryContainer else cs.surfaceVariant)
            .border(
                width = 1.dp,
                color = if (active) cs.primary else cs.outlineVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (active) cs.onPrimaryContainer else cs.onSurfaceVariant,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun Gm3SectionCard(
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(cs.surface)
            .border(1.dp, cs.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(20.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (title != null) {
            Text(
                text = title,
                color = cs.primary,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        content()
    }
}

@Composable
private fun Gm3SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = cs.onSurface,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                color = cs.onSurfaceVariant,
                fontSize = 11.5.sp,
                lineHeight = 16.sp
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}
