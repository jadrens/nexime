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
import androidx.compose.ui.res.stringResource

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
        if (result.isFailure) message = context.getString(R.string.settings_couldn_t_read_the_saved_credentials)
        loaded = true
    }

    Box {
        TextButton(onClick = { expanded = true }, enabled = !busy) { Text(stringResource(provider.settingsLabelRes)) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            SpeechProvider.entries.forEach { option ->
                DropdownMenuItem(text = { Text(stringResource(option.settingsLabelRes)) }, onClick = {
                    provider = option
                    expanded = false
                })
            }
        }
    }
    Text(
        stringResource(R.string.settings_this_service_sends_audio_to_1, provider.host),
        style = MaterialTheme.typography.bodySmall
    )
    if (provider == SpeechProvider.GOOGLE) {
        Text(stringResource(R.string.settings_google_cloud_v1_sends_audio_when))
    }
    if (provider == SpeechProvider.CARTESIA) {
        Text(stringResource(R.string.settings_chinese_uses_the_mandarin_capable_ink))
    }
    for (field in provider.fields) {
        OutlinedTextField(
            value = values[field].orEmpty(),
            onValueChange = { values = values + (field to it) },
            label = { Text(stringResource(field.settingsLabelRes)) },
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
            message = if (result.isSuccess) context.getString(R.string.settings_saved_and_enabled_1_s, context.getString(provider.settingsLabelRes)) else context.getString(R.string.settings_couldn_t_securely_save_credentials)
            busy = false
        }
    }) { Text(stringResource(R.string.settings_save_and_enable)) }
    TextButton(enabled = loaded && !busy && config.isConfigured(), onClick = {
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { testSpeechProvider(config) }
            message = if (result?.ok == true) context.getString(R.string.settings_connection_successful) else context.getString(R.string.settings_couldn_t_connect_check_credentials_language)
            busy = false
        }
    }) { Text(stringResource(R.string.settings_test_connection)) }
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
