package dev.nexime.ime

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

/**
 * Settings & Live Testbench Activity for Nexime Android IME.
 */
class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
        val modelsDir = File(filesDir, "models")

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF2F65F5),
                    background = Color(0xFF121418),
                    surface = Color(0xFF1C1E24)
                )
            ) {
                var selectedSchema by remember {
                    mutableStateOf(prefs.getString(NeximeInputMethodService.PREF_SCHEMA_ID, "microsoft") ?: "microsoft")
                }
                var typoTolerant by remember {
                    mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true))
                }
                var forceSemicolon by remember {
                    mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_FORCE_SEMICOLON_KEY, false))
                }
                var sandboxText by remember { mutableStateOf("") }

                NeximeSettingsScreen(
                    selectedSchema = selectedSchema,
                    typoTolerant = typoTolerant,
                    forceSemicolon = forceSemicolon,
                    modelsDirPath = modelsDir.absolutePath,
                    ggufPresent = File(modelsDir, "qwen3_pinyin_0.6b_q4_k_m.gguf").exists(),
                    sqlitePresent = File(modelsDir, "rime_base_words.sqlite").exists(),
                    jniLoaded = NativeEngineBridge.isNativeLibraryLoaded,
                    sandboxText = sandboxText,
                    onSandboxChange = { sandboxText = it },
                    onOpenSystemImeSettings = {
                        startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                    },
                    onShowImePicker = {
                        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                        imm?.showInputMethodPicker()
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
}

@Composable
private fun NeximeSettingsScreen(
    selectedSchema: String,
    typoTolerant: Boolean,
    forceSemicolon: Boolean,
    modelsDirPath: String,
    ggufPresent: Boolean,
    sqlitePresent: Boolean,
    jniLoaded: Boolean,
    sandboxText: String,
    onSandboxChange: (String) -> Unit,
    onOpenSystemImeSettings: () -> Unit,
    onShowImePicker: () -> Unit,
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
            text = "Nexime · Android",
            color = Color(0xFFF2F4F8),
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Qwen3-0.6B 端侧神经双拼引擎 · 与桌面 Linux 100% 共享核心词库与双拼代数",
            color = Color(0xFF868E9C),
            fontSize = 13.sp
        )

        // Quick Enable / Switch Buttons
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

        // Live IME Sandbox Box
        OutlinedTextField(
            value = sandboxText,
            onValueChange = onSandboxChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("实时输入测试框（点击此处唤起键盘，尝试 bzj; / yij;xplmwjle）") },
            minLines = 2
        )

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
                text = "JNI 引擎: ${if (jniLoaded) "libnexime_jni.so 已就绪" else "未加载 (纯词库模式)"} · " +
                    "SQLite: ${if (sqlitePresent) "已挂载" else "内置兜底"} · " +
                    "GGUF: ${if (ggufPresent) "已挂载" else "待导入"}\n目录: $modelsDirPath",
                color = Color(0xFF868E9C),
                fontSize = 11.sp
            )
        }
    }
}
