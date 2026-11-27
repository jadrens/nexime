package dev.nexime.ime

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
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
import androidx.compose.material3.OutlinedTextField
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Gboard Material 3 Settings, Appearance Customizer, GGUF Model Importer & Live Testbench
 * Activity for Nexime Android IME.
 */
class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
        val modelsDir = File(filesDir, "models")
        val ggufTarget = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf")
        val sqliteTarget = File(modelsDir, "rime_base_words.sqlite")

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

            var ggufPresent by remember {
                mutableStateOf(ggufTarget.exists() && ggufTarget.length() > 10_000_000L)
            }
            var sqlitePresent by remember {
                mutableStateOf(sqliteTarget.exists() && sqliteTarget.length() > 1_000_000L)
            }
            var importStatus by remember { mutableStateOf("") }
            var sandboxText by remember { mutableStateOf("") }

            // Stay synchronized with live toolbar toggles (Theme, Number Row, Shuangpin Hints, /schema)
            DisposableEffect(prefs) {
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
                    selectedSchema = sp.getString(NeximeInputMethodService.PREF_SCHEMA_ID, "microsoft") ?: "microsoft"
                    themeMode = sp.getString(NeximeInputMethodService.PREF_THEME_MODE, "system") ?: "system"
                    showNumberRow = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, false)
                    showShuangpinHints = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, false)
                    inlineComposing = sp.getBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, false)
                    hapticEnabled = sp.getBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, true)
                    typoTolerant = sp.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true)
                }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                onDispose {
                    prefs.unregisterOnSharedPreferenceChangeListener(listener)
                }
            }

            LaunchedEffect(Unit) {
                withContext(Dispatchers.IO) {
                    NeximeAssetInstaller.ensureBundledAssetsExtracted(this@SettingsActivity)
                }
                sqlitePresent = sqliteTarget.exists() && sqliteTarget.length() > 1_000_000L
                ggufPresent = ggufTarget.exists() && ggufTarget.length() > 10_000_000L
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
                        showNumberRow = showNumberRow,
                        showShuangpinHints = showShuangpinHints,
                        inlineComposing = inlineComposing,
                        hapticEnabled = hapticEnabled,
                        typoTolerant = typoTolerant,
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
                        onImportGguf = {
                            ggufPicker.launch(arrayOf("*/*"))
                        }
                    )
                }
            }
        }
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

@Composable
private fun NeximeSettingsScreen(
    selectedSchema: String,
    themeMode: String,
    showNumberRow: Boolean,
    showShuangpinHints: Boolean,
    inlineComposing: Boolean,
    hapticEnabled: Boolean,
    typoTolerant: Boolean,
    ggufPresent: Boolean,
    ggufSizeMb: Int,
    sqlitePresent: Boolean,
    jniLoaded: Boolean,
    importStatus: String,
    sandboxText: String,
    onSandboxChange: (String) -> Unit,
    onOpenSystemImeSettings: () -> Unit,
    onShowImePicker: () -> Unit,
    onSelectThemeMode: (String) -> Unit,
    onToggleNumberRow: (Boolean) -> Unit,
    onToggleShuangpinHints: (Boolean) -> Unit,
    onToggleInlineComposing: (Boolean) -> Unit,
    onToggleHaptic: (Boolean) -> Unit,
    onToggleTypo: (Boolean) -> Unit,
    onSelectSchema: (String) -> Unit,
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
                text = "Gboard 18.6 Material 3 键盘架构 · 36.5 万 Rime 词库 + 五笔/墨奇辅码 + Qwen3-0.6B 端侧神经引擎",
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
                    Text("实时输入沙盒（试试 bzj; / viyuruhe / yij;xplmwjle / nihk[wb）")
                },
                minLines = 2
            )
        }

        // 2. 键盘布局与外观 (Gboard Layout & Appearance)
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

        // 3. 输入方案 (6 Shuangpin / Quanpin Schemas)
        Gm3SectionCard(title = "输入方案 (Shuangpin / Quanpin)") {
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

        // 4. Qwen3-0.6B 端侧 GGUF 模型导入 & 引擎状态
        Gm3SectionCard(title = "Qwen3-0.6B 端侧神经大模型（可选增强）") {
            Text(
                text = if (ggufPresent) {
                    "已加载端侧 GGUF 模型（${ggufSizeMb} MB）· 220ms 停顿预测 · 收起键盘自动休眠释放内存"
                } else {
                    "当前已内置 36.5 万词库与整句 DAG 引擎（开箱即用）；如需端侧 Qwen3-0.6B 语境预测，可点击下方导入 qwen3-0.6b-pinyin-v3-q4_k_m.gguf"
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
                    "词库: ${if (sqlitePresent) "36.5万词 + 五笔辅码已挂载" else "正在解压内置词库"} · " +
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
