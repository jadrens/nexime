package dev.nexime.ime

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * Gboard Material 3 Settings, Ergonomics & Height Customizer, External Dictionary Importer,
 * GGUF Model Importer & Live Testbench Activity for Nexime Android IME.
 */
class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
        val modelsDir = File(filesDir, "models").apply { mkdirs() }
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
                    prefs.getInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, 8).coerceIn(0, 64)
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

            var ggufPresent by remember {
                mutableStateOf(ggufTarget.exists() && ggufTarget.length() > 10_000_000L)
            }
            var sqlitePresent by remember {
                mutableStateOf(sqliteTarget.exists() && sqliteTarget.length() > 1_000_000L)
            }
            var importStatus by remember { mutableStateOf("") }
            var sandboxText by remember { mutableStateOf("") }

            fun refreshDictCountsAsync() {
                scope.launch {
                    val (uCount, extCount) = withContext(Dispatchers.IO) {
                        readUserDictCount(userDictTarget) to readExternalDictCount(userDictTarget)
                    }
                    userDictCount = uCount
                    externalDictCount = extCount
                }
            }

            // Stay bidirectionally synchronized with live in-keyboard Resize overlay & toolbar toggles
            DisposableEffect(prefs) {
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
                    selectedSchema = sp.getString(NeximeInputMethodService.PREF_SCHEMA_ID, "microsoft") ?: "microsoft"
                    themeMode = sp.getString(NeximeInputMethodService.PREF_THEME_MODE, "system") ?: "system"
                    bottomPaddingDp = sp.getInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, 8).coerceIn(0, 64)
                    respectNavBarInset = sp.getBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, true)
                    keyboardHeightPercent = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100).coerceIn(75, 130)
                    val rawOh = sp.getString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, "off") ?: "off"
                    oneHandedMode = if (rawOh == "left" || rawOh == "right") rawOh else "off"
                    showNumberRow = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, false)
                    showShuangpinHints = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, false)
                    inlineComposing = sp.getBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, false)
                    hapticEnabled = sp.getBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, true)
                    typoTolerant = sp.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true)
                    if (
                        key == NeximeInputMethodService.PREF_USER_DICT_EPOCH ||
                        key == NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH
                    ) {
                        refreshDictCountsAsync()
                    }
                }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                onDispose {
                    prefs.unregisterOnSharedPreferenceChangeListener(listener)
                }
            }

            DisposableEffect(Unit) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        refreshDictCountsAsync()
                    }
                }
                this@SettingsActivity.lifecycle.addObserver(observer)
                onDispose {
                    this@SettingsActivity.lifecycle.removeObserver(observer)
                }
            }

            LaunchedEffect(sandboxText) {
                refreshDictCountsAsync()
            }

            LaunchedEffect(Unit) {
                withContext(Dispatchers.IO) {
                    NeximeAssetInstaller.ensureBundledAssetsExtracted(this@SettingsActivity)
                }
                sqlitePresent = sqliteTarget.exists() && sqliteTarget.length() > 1_000_000L
                ggufPresent = ggufTarget.exists() && ggufTarget.length() > 10_000_000L
                refreshDictCountsAsync()
                if (!ggufPresent && NeximeAssetInstaller.hasBundledGgufAsset(this@SettingsActivity)) {
                    importStatus = "正在解压内置 Qwen3-0.6B 模型..."
                    val extracted = withContext(Dispatchers.IO) {
                        NeximeAssetInstaller.ensureBundledGgufExtracted(this@SettingsActivity) { mb ->
                            scope.launch(Dispatchers.Main) {
                                importStatus = "正在解压内置 Qwen3-0.6B 模型 (${mb} MB)..."
                            }
                        }
                    }
                    if (extracted) {
                        ggufPresent = true
                        val nextEpoch = prefs.getLong(NeximeInputMethodService.PREF_MODEL_EPOCH, 0L) + 1L
                        prefs.edit().putLong(NeximeInputMethodService.PREF_MODEL_EPOCH, nextEpoch).apply()
                        importStatus = "内置 Qwen3-0.6B 模型已就绪（${ggufTarget.length() / (1024 * 1024)} MB）"
                    }
                }
            }

            val externalDictPicker = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                if (uri == null) return@rememberLauncherForActivityResult
                val displayName = resolveDisplayFileName(uri)
                dictImportStatus = "正在解析词库 $displayName..."
                scope.launch {
                    val summary = withContext(Dispatchers.IO) {
                        NeximeAssetInstaller.ensureBundledAssetsExtracted(this@SettingsActivity)
                        contentResolver.openInputStream(uri)?.use { stream ->
                            ExternalDictImporter.importDictionaryStream(
                                inputStream = stream,
                                fileName = displayName,
                                baseSqliteFile = sqliteTarget,
                                userSqliteFile = userDictTarget,
                                onProgressCount = { count ->
                                    scope.launch(Dispatchers.Main) {
                                        dictImportStatus = "正在导入 $displayName（已解析 $count 条）..."
                                    }
                                }
                            )
                        } ?: DictImportSummary(
                            ok = false,
                            importedCount = 0,
                            formatName = "unknown",
                            sourceName = displayName,
                            message = "无法读取所选词库文件"
                        )
                    }
                    dictImportStatus = summary.message
                    if (summary.ok) {
                        val nextEpoch = prefs.getLong(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, 0L) + 1L
                        prefs.edit().putLong(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, nextEpoch).apply()
                    }
                    refreshDictCountsAsync()
                }
            }

            val ggufPicker = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                if (uri == null) return@rememberLauncherForActivityResult
                importStatus = "正在导入 GGUF 模型..."
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        importGgufUri(uri, ggufTarget) { copiedMb ->
                            scope.launch(Dispatchers.Main) {
                                importStatus = "正在导入 GGUF 模型 (${copiedMb} MB)..."
                            }
                        }
                    }
                    if (ok) {
                        ggufPresent = true
                        val nextEpoch = prefs.getLong(NeximeInputMethodService.PREF_MODEL_EPOCH, 0L) + 1L
                        prefs.edit().putLong(NeximeInputMethodService.PREF_MODEL_EPOCH, nextEpoch).apply()
                        importStatus = "Qwen3-0.6B GGUF 模型导入完成（${ggufTarget.length() / (1024 * 1024)} MB）"
                    } else {
                        importStatus = "导入失败，请选择有效的 .gguf 模型文件"
                    }
                }
            }

            val context = LocalContext.current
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
                        oneHandedMode = oneHandedMode,
                        showNumberRow = showNumberRow,
                        showShuangpinHints = showShuangpinHints,
                        inlineComposing = inlineComposing,
                        hapticEnabled = hapticEnabled,
                        typoTolerant = typoTolerant,
                        userDictCount = userDictCount,
                        externalDictCount = externalDictCount,
                        dictImportStatus = dictImportStatus,
                        ggufPresent = ggufPresent,
                        ggufSizeMb = if (ggufPresent) (ggufTarget.length() / (1024 * 1024)).toInt() else 0,
                        sqlitePresent = sqlitePresent,
                        jniLoaded = NativeEngineBridge.isNativeLibraryLoaded,
                        importStatus = importStatus,
                        sandboxText = sandboxText,
                        onSandboxChange = { sandboxText = it },
                        onOpenSystemImeSettings = {
                            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                        },
                        onShowImePicker = {
                            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.showInputMethodPicker()
                        },
                        onUpdateBottomPaddingDp = { dp ->
                            val clamped = dp.coerceIn(0, 64)
                            bottomPaddingDp = clamped
                            prefs.edit().putInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, clamped).apply()
                        },
                        onToggleRespectNavBarInset = { enabled ->
                            respectNavBarInset = enabled
                            prefs.edit().putBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, enabled).apply()
                        },
                        onUpdateKeyboardHeightPercent = { percent ->
                            val clamped = percent.coerceIn(75, 130)
                            keyboardHeightPercent = clamped
                            prefs.edit().putInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, clamped).apply()
                        },
                        onResetKeyboardDimensions = {
                            bottomPaddingDp = 8
                            respectNavBarInset = true
                            keyboardHeightPercent = 100
                            prefs.edit()
                                .putInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, 8)
                                .putBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, true)
                                .putInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100)
                                .apply()
                        },
                        onSelectOneHandedMode = { mode ->
                            val normalized = if (mode == "left" || mode == "right") mode else "off"
                            oneHandedMode = normalized
                            prefs.edit().putString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, normalized).apply()
                        },
                        onSelectThemeMode = { mode ->
                            themeMode = mode
                            prefs.edit().putString(NeximeInputMethodService.PREF_THEME_MODE, mode).apply()
                        },
                        onToggleNumberRow = { enabled ->
                            showNumberRow = enabled
                            prefs.edit().putBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, enabled).apply()
                        },
                        onToggleShuangpinHints = { enabled ->
                            showShuangpinHints = enabled
                            prefs.edit().putBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, enabled).apply()
                        },
                        onToggleInlineComposing = { enabled ->
                            inlineComposing = enabled
                            prefs.edit().putBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, enabled).apply()
                        },
                        onToggleHaptic = { enabled ->
                            hapticEnabled = enabled
                            prefs.edit().putBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, enabled).apply()
                        },
                        onToggleTypo = { enabled ->
                            typoTolerant = enabled
                            prefs.edit().putBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, enabled).apply()
                        },
                        onSelectSchema = { id ->
                            selectedSchema = id
                            prefs.edit().putString(NeximeInputMethodService.PREF_SCHEMA_ID, id).apply()
                        },
                        onImportExternalDict = {
                            externalDictPicker.launch(arrayOf("*/*"))
                        },
                        onClearExternalDict = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    runCatching { ExternalDictImporter.clearExternalWords(userDictTarget) }
                                }
                                val nextEpoch = prefs.getLong(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, 0L) + 1L
                                prefs.edit().putLong(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, nextEpoch).apply()
                                dictImportStatus = "已清空外部导入词库"
                                refreshDictCountsAsync()
                            }
                        },
                        onClearUserDict = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    runCatching { AndroidUserDict(userDictTarget).use { it.clearAll() } }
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
                            ggufPicker.launch(arrayOf("*/*"))
                        }
                    )
                }
            }
        }
    }

    private fun readUserDictCount(userDictFile: File): Int {
        return runCatching {
            userDictFile.parentFile?.mkdirs()
            AndroidUserDict(userDictFile).use { it.countWords() }
        }.getOrDefault(0)
    }

    private fun readExternalDictCount(userDictFile: File): Int {
        return runCatching {
            if (!userDictFile.exists()) return 0
            ExternalDictImporter.countExternalWords(userDictFile)
        }.getOrDefault(0)
    }

    private fun resolveDisplayFileName(uri: Uri): String {
        val queried = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
        if (!queried.isNullOrBlank()) return queried
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "external_dict.txt"
    }

    private fun importGgufUri(uri: Uri, targetFile: File, onProgressMb: (Int) -> Unit): Boolean {
        return runCatching {
            targetFile.parentFile?.mkdirs()
            val tmpFile = File(targetFile.parentFile, "${targetFile.name}.importing")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(256 * 1024)
                    var total = 0L
                    var lastReportedMb = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        total += n
                        val mb = (total / (1024 * 1024)).toInt()
                        if (mb != lastReportedMb && mb % 10 == 0) {
                            lastReportedMb = mb
                            onProgressMb(mb)
                        }
                    }
                }
            } ?: return false
            if (tmpFile.length() < 10_000_000L) {
                tmpFile.delete()
                return false
            }
            if (targetFile.exists()) targetFile.delete()
            tmpFile.renameTo(targetFile)
        }.getOrDefault(false)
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
    20 to "20dp 舒适抬高",
    32 to "32dp 全面屏高位"
)

private val HEIGHT_PERCENT_PRESETS = listOf(
    88 to "紧凑 88%",
    100 to "标准 100%",
    112 to "加高 112%"
)

@Composable
private fun NeximeSettingsScreen(
    selectedSchema: String,
    themeMode: String,
    bottomPaddingDp: Int,
    respectNavBarInset: Boolean,
    keyboardHeightPercent: Int,
    oneHandedMode: String,
    showNumberRow: Boolean,
    showShuangpinHints: Boolean,
    inlineComposing: Boolean,
    hapticEnabled: Boolean,
    typoTolerant: Boolean,
    userDictCount: Int,
    externalDictCount: Int,
    dictImportStatus: String,
    ggufPresent: Boolean,
    ggufSizeMb: Int,
    sqlitePresent: Boolean,
    jniLoaded: Boolean,
    importStatus: String,
    sandboxText: String,
    onSandboxChange: (String) -> Unit,
    onOpenSystemImeSettings: () -> Unit,
    onShowImePicker: () -> Unit,
    onUpdateBottomPaddingDp: (Int) -> Unit,
    onToggleRespectNavBarInset: (Boolean) -> Unit,
    onUpdateKeyboardHeightPercent: (Int) -> Unit,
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

        // 2. 高度、底部间距与单手模式 (Height, Bottom Spacing & One-Handed)
        Gm3SectionCard(title = "高度、底部间距与单手模式") {
            // 2.1 Bottom Spacing Slider + Presets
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

            Slider(
                value = bottomPaddingDp.toFloat(),
                onValueChange = { onUpdateBottomPaddingDp(it.roundToInt()) },
                valueRange = 0f..64f,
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

            // 2.2 Keyboard Height Percent Slider + Presets + Reset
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

            Slider(
                value = keyboardHeightPercent.toFloat(),
                onValueChange = { onUpdateKeyboardHeightPercent(it.roundToInt()) },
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
                Gm3PresetChip(
                    label = "恢复默认尺寸",
                    active = false,
                    onClick = onResetKeyboardDimensions,
                    modifier = Modifier.weight(1.1f)
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // 2.3 One-Handed Mode 3-Segment Selector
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
                    modifier = Modifier.weight(1.25f),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("选择词库文件导入", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onClearExternalDict,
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
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("更换本地 .gguf 模型文件", fontWeight = FontWeight.Medium)
                }
            } else {
                Button(
                    onClick = onImportGguf,
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text("导入本地 .gguf 模型文件", fontWeight = FontWeight.SemiBold)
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
