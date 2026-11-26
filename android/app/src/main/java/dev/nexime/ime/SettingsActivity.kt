package dev.nexime.ime

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Settings, GGUF Model Importer & Live Testbench Activity for Nexime Android IME.
 */
class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
        val modelsDir = File(filesDir, "models")
        val ggufTarget = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf")
        val sqliteTarget = File(modelsDir, "rime_base_words.sqlite")

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF2F65F5),
                    background = Color(0xFF121418),
                    surface = Color(0xFF1C1E24)
                )
            ) {
                val scope = rememberCoroutineScope()
                var selectedSchema by remember {
                    mutableStateOf(prefs.getString(NeximeInputMethodService.PREF_SCHEMA_ID, "microsoft") ?: "microsoft")
                }
                var typoTolerant by remember {
                    mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true))
                }
                var forceSemicolon by remember {
                    mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_FORCE_SEMICOLON_KEY, false))
                }
                var ggufPresent by remember { mutableStateOf(ggufTarget.exists() && ggufTarget.length() > 10_000_000L) }
                var sqlitePresent by remember { mutableStateOf(sqliteTarget.exists() && sqliteTarget.length() > 1_000_000L) }
                var importStatus by remember { mutableStateOf("") }
                var sandboxText by remember { mutableStateOf("") }

                LaunchedEffect(Unit) {
                    withContext(Dispatchers.IO) {
                        NeximeAssetInstaller.ensureBundledAssetsExtracted(this@SettingsActivity)
                    }
                    sqlitePresent = sqliteTarget.exists() && sqliteTarget.length() > 1_000_000L
                    ggufPresent = ggufTarget.exists() && ggufTarget.length() > 10_000_000L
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

                NeximeSettingsScreen(
                    selectedSchema = selectedSchema,
                    typoTolerant = typoTolerant,
                    forceSemicolon = forceSemicolon,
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
                    onImportGguf = {
                        ggufPicker.launch(arrayOf("*/*"))
                    },
                    onSelectSchema = { id ->
                        selectedSchema = id
                        prefs.edit().putString(NeximeInputMethodService.PREF_SCHEMA_ID, id).apply()
                    },
                    onToggleTypo = { enabled ->
                        typoTolerant = enabled
                        prefs.edit().putBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, enabled).apply()
                    },
                    onToggleSemicolon = { enabled ->
                        forceSemicolon = enabled
                        prefs.edit().putBoolean(NeximeInputMethodService.PREF_FORCE_SEMICOLON_KEY, enabled).apply()
                    }
                )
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

@Composable
private fun NeximeSettingsScreen(
    selectedSchema: String,
    typoTolerant: Boolean,
    forceSemicolon: Boolean,
    ggufPresent: Boolean,
    ggufSizeMb: Int,
    sqlitePresent: Boolean,
    jniLoaded: Boolean,
    importStatus: String,
    sandboxText: String,
    onSandboxChange: (String) -> Unit,
    onOpenSystemImeSettings: () -> Unit,
    onShowImePicker: () -> Unit,
    onImportGguf: () -> Unit,
    onSelectSchema: (String) -> Unit,
    onToggleTypo: (Boolean) -> Unit,
    onToggleSemicolon: (Boolean) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF121418))
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "Nexime · 千韵 Android",
            color = Color(0xFFF2F4F8),
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "内置 36.5 万 Rime 词库 + 5.1 万单字五笔/墨奇辅码 + Qwen3-0.6B (llama.cpp KleidiAI) 端侧神经引擎",
            color = Color(0xFF868E9C),
            fontSize = 13.sp
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = onOpenSystemImeSettings,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2F65F5))
            ) {
                Text("1. 启用 Nexime")
            }
            Button(
                onClick = onShowImePicker,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2D34))
            ) {
                Text("2. 切换输入法")
            }
        }

        OutlinedTextField(
            value = sandboxText,
            onValueChange = onSandboxChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("实时输入测试框（试试 bzj; / viyuruhe / yij;xplmwjle / nihk[wb）") },
            minLines = 2
        )

        // GGUF Model Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF1C1E24))
                .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(12.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Qwen3-0.6B 端侧神经大模型（可选增强）", color = Color(0xFFF2F4F8), fontWeight = FontWeight.SemiBold)
            Text(
                text = if (ggufPresent) {
                    "已加载端侧 GGUF 模型（${ggufSizeMb} MB）· 220ms 停顿预测 · 收起键盘自动休眠释放内存"
                } else {
                    "当前已内置 36.5 万词库与整句 DAG 引擎（开箱即用）；如需端侧 Qwen3-0.6B 语境预测，可点击下方导入 qwen3-0.6b-pinyin-v3-q4_k_m.gguf"
                },
                color = Color(0xFF868E9C),
                fontSize = 12.sp
            )
            Button(
                onClick = onImportGguf,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (ggufPresent) Color(0xFF2A2D34) else Color(0xFF2F65F5)
                )
            ) {
                Text(if (ggufPresent) "更换本地 .gguf 模型文件" else "导入本地 .gguf 模型文件")
            }
            if (importStatus.isNotEmpty()) {
                Text(importStatus, color = Color(0xFF60A5FA), fontSize = 12.sp)
            }
        }

        // Schema Selector Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF1C1E24))
                .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(12.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("输入方案 (Shuangpin / Quanpin)", color = Color(0xFFF2F4F8), fontWeight = FontWeight.SemiBold)
            for (schema in ShuangpinDecoder.SCHEMAS.values) {
                val active = schema.id == selectedSchema
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (active) Color(0x2E2F65F5) else Color(0xFF242730))
                        .border(
                            width = 1.dp,
                            color = if (active) Color(0xFF2F65F5) else Color.Transparent,
                            shape = RoundedCornerShape(8.dp)
                        )
                        .clickable { onSelectSchema(schema.id) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${schema.name} (${schema.shortName})",
                            color = Color(0xFFF2F4F8),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = schema.description,
                            color = Color(0xFF868E9C),
                            fontSize = 11.5.sp
                        )
                    }
                }
            }
        }

        // Engine Toggles & Status Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF1C1E24))
                .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(12.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("邻键纠错与模糊音容错", color = Color(0xFFF2F4F8), fontSize = 14.sp)
                    Text("启用 typo_graph.json 声韵邻键容错解码", color = Color(0xFF868E9C), fontSize = 11.5.sp)
                }
                Switch(checked = typoTolerant, onCheckedChange = onToggleTypo)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("始终显示分号键 (;)", color = Color(0xFFF2F4F8), fontSize = 14.sp)
                    Text("微软/搜狗双拼自动开启 ;=ing 键位", color = Color(0xFF868E9C), fontSize = 11.5.sp)
                }
                Switch(checked = forceSemicolon, onCheckedChange = onToggleSemicolon)
            }

            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "JNI C++ 引擎: ${if (jniLoaded) "llama.cpp + SQLite 已就绪" else "未加载"} · " +
                    "词库: ${if (sqlitePresent) "36.5万词 + 五笔辅码已挂载" else "正在解压内置词库"} · " +
                    "GGUF: ${if (ggufPresent) "已就绪" else "未导入 (可选)"}",
                color = Color(0xFF868E9C),
                fontSize = 11.5.sp
            )
        }
    }
}
