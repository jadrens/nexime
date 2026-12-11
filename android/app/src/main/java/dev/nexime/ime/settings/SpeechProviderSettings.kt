package dev.nexime.ime

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun SpeechProviderSettings() {
    val context = LocalContext.current
    val store = remember(context) { SpeechProviderStore(context) }
    val scope = rememberCoroutineScope()
    var provider by remember(store) { mutableStateOf(store.active() ?: SpeechProvider.IFLYTEK) }
    var values by remember(provider) { mutableStateOf<Map<SpeechField, String>>(emptyMap()) }
    var loaded by remember(provider) { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember(provider) { mutableStateOf("") }

    LaunchedEffect(store, provider) {
        val selected = provider
        val result = withContext(Dispatchers.IO) { runCatching { store.load(selected) } }
        values = result.getOrDefault(emptyMap())
        if (result.isFailure) message = "无法读取已保存的凭据，请重新填写。"
        loaded = true
    }

    Box {
        TextButton(onClick = { expanded = true }, enabled = !busy) { Text(provider.label) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            SpeechProvider.entries.forEach { option ->
                DropdownMenuItem(text = { Text(option.label) }, onClick = {
                    provider = option
                    expanded = false
                })
            }
        }
    }
    Text(
        "使用此服务时，音频将发送至 ${provider.host}。如果重试仍失败，刚才的录音可能发送至 exapi.jadren.cn 识别。凭据加密保存在本机，测试连接只发送合成静音，可能消耗额度。",
        style = MaterialTheme.typography.bodySmall
    )
    if (provider == SpeechProvider.GOOGLE) {
        Text("Google Cloud V1 在松手后发送音频，不显示流式结果。")
    }
    if (provider == SpeechProvider.CARTESIA) {
        Text("中文默认使用支持普通话的 ink-preview 模型。")
    }
    for (field in provider.fields) {
        OutlinedTextField(
            value = values[field].orEmpty(),
            onValueChange = { values = values + (field to it) },
            label = { Text(field.label) },
            leadingIcon = { SettingsLeadingIcon(if (field.secret) NeximeIcons.LockClosed else NeximeIcons.InlineText) },
            modifier = Modifier.fillMaxWidth(),
            enabled = loaded && !busy,
            singleLine = true,
            visualTransformation = if (field.secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (field.secret) KeyboardType.Password else KeyboardType.Ascii)
        )
    }
    val config = SpeechProviderConfig(provider, values)
    Button(enabled = loaded && !busy && config.isConfigured(), onClick = {
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { store.save(provider, values) } }
            message = if (result.isSuccess) "已保存并启用 ${provider.label}" else "无法安全保存凭据。"
            busy = false
        }
    }) { Text("保存并启用") }
    TextButton(enabled = loaded && !busy && config.isConfigured(), onClick = {
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { testSpeechProvider(config) }
            message = if (result?.ok == true) "连接成功" else "连接失败，请检查凭据、语种、额度及网络。"
            busy = false
        }
    }) { Text("测试连接") }
    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
}

private suspend fun testSpeechProvider(config: SpeechProviderConfig): VoiceAsrResult? {
    val completion = CompletableDeferred<VoiceAsrResult>()
    val stream = runCatching { openProviderSpeechStream(config, "zh-CN", {}, { completion.complete(it) }) }
        .getOrElse { return null }
    return try {
        val silence = ByteArray(640)
        repeat(30) {
            if (!completion.isCompleted) {
                stream.audio(silence, silence.size)
                delay(20)
            }
        }
        stream.stop()
        withTimeoutOrNull(22_000) { completion.await() }
    } finally {
        stream.cancel()
    }
}
