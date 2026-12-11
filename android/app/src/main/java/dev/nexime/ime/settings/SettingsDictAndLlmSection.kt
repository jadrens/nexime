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
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.res.pluralStringResource

@Composable
internal fun SettingsScreenScope.FuzzyPinyinControls() {
    Gm3SwitchRow(
        title = stringResource(R.string.settings_layout_fuzzy),
        icon = NeximeIcons.Translate,
        subtitle = stringResource(R.string.settings_layout_fuzzy_detail),
        checked = fuzzyConfig.enabled,
        onCheckedChange = { enabled -> onUpdateFuzzyConfig(fuzzyConfig.copy(enabled = enabled)) }
    )

    if (fuzzyConfig.enabled) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            fuzzyRows.forEach { rowSpecs ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    rowSpecs.forEach { spec ->
                        Gm3PresetChip(
                            label = spec.label,
                            active = spec.isChecked(fuzzyConfig),
                            onClick = { onUpdateFuzzyConfig(spec.toggle(fuzzyConfig)) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (rowSpecs.size < 3) {
                        Spacer(modifier = Modifier.weight((3 - rowSpecs.size).toFloat()))
                    }
                }
            }
        }
    }
}

internal fun SettingsScreenScope.buildCorrectionAndDictSections(): List<SettingsSectionEntry> = listOf(
    // ==================== CATEGORY 3: 纠错与词库 ====================
    SettingsSectionEntry(
        id = "llm_suggest",
        categories = setOf(SettingsCategoryTab.AI_DICTIONARY),
        titleRes = R.string.settings_cloud_suggestions_ai,
        icon = NeximeIcons.Globe,
        keywords = "双行 异步 云拼音 ai two row 网络联想词 热词 百度 谷歌 wifi llm 续写 大模型 deepseek qwen 通义 ollama siliconflow 硅基流动 openai gemini api key url"
    ) {
        Gm3SectionCard(title = stringResource(R.string.settings_cloud_suggestions_ai), icon = NeximeIcons.Globe) {
            Gm3SwitchRow(
                title = if (BuildConfig.OFFLINE) stringResource(R.string.settings_two_row_candidates) else stringResource(R.string.settings_separate_row_for_ai_and_cloud),
                icon = NeximeIcons.TwoRowSplit,
                subtitle = if (BuildConfig.OFFLINE) stringResource(R.string.settings_show_local_model_suggestions_on_a)
                else stringResource(R.string.settings_the_first_row_keeps_local_suggestions),
                checked = twoRowCandidateMode,
                onCheckedChange = onToggleTwoRowCandidateMode
            )

            if (BuildConfig.OFFLINE) {
                Text(stringResource(R.string.offline_network_features_unavailable), color = cs.onSurfaceVariant, fontSize = 12.sp)
                return@Gm3SectionCard
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = stringResource(R.string.settings_cloud_suggestions_and_pinyin),
                icon = NeximeIcons.Globe,
                subtitle = stringResource(R.string.settings_get_trending_words_new_place_names),
                checked = cloudSuggestionsEnabled,
                onCheckedChange = onToggleCloudSuggestions
            )

            if (cloudSuggestionsEnabled) {
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

                Text(
                    text = stringResource(R.string.settings_cloud_suggestion_engine),
                    color = cs.onSurfaceVariant,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CloudProvider.entries.forEach { provider ->
                        Gm3PresetChip(
                            label = stringResource(provider.settingsLabelRes),
                            active = cloudProvider == provider.id,
                            onClick = { onSelectCloudProvider(provider.id) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

                Gm3SwitchRow(
                    title = stringResource(R.string.settings_wi_fi_only),
                    icon = NeximeIcons.Globe,
                    subtitle = stringResource(R.string.settings_skip_cloud_requests_on_mobile_data),
                    checked = cloudWifiOnly,
                    onCheckedChange = onToggleCloudWifiOnly
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = stringResource(R.string.settings_ai_next_word_prediction_api),
                icon = SettingsIcons.Sparkle,
                subtitle = stringResource(R.string.settings_after_text_is_entered_predict_the),
                checked = llmSuggestEnabled,
                onCheckedChange = onToggleLlmSuggestEnabled
            )

            if (llmSuggestEnabled) {
                var showLlmApiKey by remember { mutableStateOf(false) }
                val normalizedPreviewUrl = LlmNextWordEngine.normalizeChatCompletionsUrl(llmSuggestBaseUrl)
                val isUrlInvalid = llmSuggestBaseUrl.isNotBlank() && normalizedPreviewUrl == null

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.settings_use_an_api_preset),
                        color = cs.onSurfaceVariant,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (voiceApiKey.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(cs.secondaryContainer)
                                .border(0.8.dp, cs.primary.copy(alpha = 0.5f), RoundedCornerShape(50))
                                .clickable(onClick = onCrossFillLlmFromVoice)
                                .padding(horizontal = 9.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.settings_reuse_voice_api_key_and_url),
                                color = cs.onSecondaryContainer,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    LLM_API_PRESETS.forEach { preset ->
                        val isPresetActive = if (preset.baseUrl.isEmpty()) {
                            llmSuggestBaseUrl.isBlank()
                        } else {
                            llmSuggestBaseUrl.trim().trimEnd('/')
                                .equals(preset.baseUrl.trimEnd('/'), ignoreCase = true)
                        }
                        Gm3PresetChip(
                            label = stringResource(preset.labelRes),
                            active = isPresetActive,
                            onClick = { onSelectLlmPreset(preset.baseUrl, preset.model) }
                        )
                    }
                }

                OutlinedTextField(
                    value = llmSuggestBaseUrl,
                    onValueChange = onUpdateLlmSuggestBaseUrl,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text(stringResource(R.string.settings_api_base_url_or_full_endpoint), fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.Globe) },
                    placeholder = { Text(LlmNextWordEngine.DEFAULT_BASE_URL, fontSize = 12.sp) },
                    isError = isUrlInvalid,
                    supportingText = {
                        val hint = when {
                            isUrlInvalid -> stringResource(R.string.settings_use_https_for_public_endpoints_http)
                            normalizedPreviewUrl != null -> stringResource(R.string.settings_request_url_1_s, normalizedPreviewUrl)
                            else -> stringResource(R.string.settings_enter_an_openai_compatible_url_or)
                        }
                        Text(text = hint, fontSize = 10.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Next
                    ),
                    singleLine = true
                )

                OutlinedTextField(
                    value = llmSuggestModel,
                    onValueChange = onUpdateLlmSuggestModel,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text(stringResource(R.string.settings_model), fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(SettingsIcons.Sparkle) },
                    placeholder = { Text(LlmNextWordEngine.DEFAULT_MODEL, fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Next
                    ),
                    singleLine = true
                )

                OutlinedTextField(
                    value = llmSuggestApiKey,
                    onValueChange = onUpdateLlmSuggestApiKey,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text(stringResource(R.string.settings_api_key_optional_for_local_ollama), fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.LockClosed) },
                    placeholder = { Text(stringResource(R.string.settings_sk), fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { focusManager.clearFocus() }
                    ),
                    visualTransformation = if (showLlmApiKey) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        Text(
                            text = if (showLlmApiKey) stringResource(R.string.settings_hide) else stringResource(R.string.settings_show),
                            color = cs.primary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showLlmApiKey = !showLlmApiKey }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                )

                val canTestLlm = !llmTestBusy &&
                    normalizedPreviewUrl != null &&
                    llmSuggestModel.isNotBlank()

                if (!canTestLlm && !llmTestBusy) {
                    Text(
                        text = if (llmSuggestBaseUrl.isBlank() || normalizedPreviewUrl == null) {
                            stringResource(R.string.settings_choose_a_preset_above_or_enter)
                        } else {
                            stringResource(R.string.settings_enter_a_model_name)
                        },
                        color = cs.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                }

                FilledTonalButton(
                    onClick = onTestLlmConnection,
                    enabled = canTestLlm,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp)
                ) {
                    Icon(
                        imageVector = SettingsIcons.Sparkle,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (llmTestBusy) stringResource(R.string.settings_testing_connection) else stringResource(R.string.settings_test_connection),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                llmTestResult?.let { (ok, message) ->
                    Text(
                        text = message,
                        color = if (ok) cs.primary else cs.error,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                }
            }
        }
    },

    SettingsSectionEntry(
        id = "typo_fuzzy",
        categories = setOf(SettingsCategoryTab.INPUT),
        titleRes = R.string.settings_correction_fuzzy_pinyin,
        icon = NeximeIcons.SpellCheck,
        keywords = "纠错 邻键 容错 模糊音 fuzzy 前后鼻音 平翘舌 z zh c ch s sh l n f h r l an ang en eng in ing ian iang uan uang"
    ) {
        Gm3SectionCard(title = stringResource(R.string.settings_correction_fuzzy_pinyin), icon = NeximeIcons.SpellCheck) {
            Gm3SwitchRow(
                title = stringResource(R.string.settings_nearby_key_correction),
                icon = NeximeIcons.SpellCheck,
                subtitle = stringResource(R.string.settings_correct_nearby_key_typos_in_chinese),
                checked = typoTolerant,
                onCheckedChange = onToggleTypo
            )

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            FuzzyPinyinControls()
        }
    },

    SettingsSectionEntry(
        id = "shortcuts",
        categories = setOf(SettingsCategoryTab.AI_DICTIONARY),
        titleRes = R.string.settings_text_shortcuts,
        icon = NeximeIcons.InlineText,
        keywords = "快捷短语 快捷码 编码展开 个人词典 缩写 yx shortcut"
    ) {
        Gm3SectionCard(
            title = stringResource(R.string.settings_text_shortcuts),
            icon = NeximeIcons.InlineText,
            defaultExpanded = false
        ) {
            Text(
                text = stringResource(R.string.settings_show_the_expanded_phrase_first_when),
                color = cs.onSurfaceVariant,
                fontSize = 12.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = shortcutKeyDraft,
                    onValueChange = { if (it.length <= 24) shortcutKeyDraft = it },
                    modifier = Modifier.weight(0.36f),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text(stringResource(R.string.settings_shortcut), fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.EnglishModeAbc) },
                    placeholder = { Text(stringResource(R.string.settings_yx), fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Next
                    ),
                    singleLine = true
                )
                OutlinedTextField(
                    value = shortcutExpDraft,
                    onValueChange = { if (it.length <= 256) shortcutExpDraft = it },
                    modifier = Modifier.weight(0.64f),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text(stringResource(R.string.settings_expanded_phrase), fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.QuickPhrases) },
                    placeholder = { Text(stringResource(R.string.settings_me_example_com), fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (shortcutKeyDraft.trim().isNotEmpty() && shortcutExpDraft.trim().isNotEmpty()) {
                                onAddShortcut(shortcutKeyDraft, shortcutExpDraft)
                                shortcutKeyDraft = ""
                                shortcutExpDraft = ""
                                focusManager.clearFocus()
                            }
                        }
                    ),
                    singleLine = true
                )
            }
            val canAddShortcut = shortcutKeyDraft.trim().isNotEmpty() && shortcutExpDraft.trim().isNotEmpty()
            Button(
                onClick = {
                    onAddShortcut(shortcutKeyDraft, shortcutExpDraft)
                    shortcutKeyDraft = ""
                    shortcutExpDraft = ""
                },
                enabled = canAddShortcut,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.PlusAdd,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.settings_add_text_shortcut), fontWeight = FontWeight.SemiBold)
            }

            if (userShortcuts.isNotEmpty()) {
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    userShortcuts.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(cs.surfaceVariant.copy(alpha = 0.65f))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(cs.primaryContainer)
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = item.shortcut,
                                    color = cs.onPrimaryContainer,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                            Text(
                                text = item.expansion,
                                color = cs.onSurface,
                                fontSize = 13.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable { onRemoveShortcut(item.shortcut) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.DeleteTrash,
                                    contentDescription = stringResource(R.string.settings_delete_shortcut_1_s, item.shortcut),
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            } else {
                Text(
                    text = stringResource(R.string.settings_no_saved_text_shortcuts),
                    color = cs.onSurfaceVariant.copy(alpha = 0.75f),
                    fontSize = 12.sp
                )
            }
        }
    },

    SettingsSectionEntry(
        id = "dict_manage",
        categories = setOf(SettingsCategoryTab.AI_DICTIONARY),
        titleRes = R.string.settings_dictionary_management,
        icon = NeximeIcons.DictBook,
        keywords = "词库 外部词库 外挂词库 rime txt scel yaml zip 细胞词库 个人词频 学习词频 屏蔽 恢复 迁移 dictionary blocked migration gboard"
    ) {
        Gm3SectionCard(title = stringResource(R.string.settings_dictionary_management), icon = NeximeIcons.DictBook) {
            if (!sqlitePresent) {
                Text(
                    text = stringResource(R.string.settings_the_full_dictionary_is_unavailable_the),
                    color = cs.onSurfaceVariant,
                    fontSize = 12.sp
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DICT_FORMAT_BADGES.forEach { ext ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(cs.surfaceVariant)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = ext,
                            color = cs.onSurfaceVariant,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // External dictionary row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_imported_dictionary),
                        color = cs.onSurface,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = pluralStringResource(R.plurals.settings_1_d_entries, externalDictCount, externalDictCount),
                        color = cs.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                }
                Button(
                    onClick = onImportExternalDict,
                    enabled = !isDictBusy,
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.UploadImport,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(if (isDictBusy) stringResource(R.string.settings_importing) else stringResource(R.string.settings_import), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = { showClearExternalDictConfirm = true },
                    enabled = !isDictBusy,
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.DeleteTrash,
                        contentDescription = clearExternalDictCd,
                        modifier = Modifier.size(16.dp)
                    )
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

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            personalDictionaryMigration()

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // User learned words row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_personal_word_frequency),
                        color = cs.onSurface,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = pluralStringResource(R.plurals.settings_1_d_entries, userDictCount, userDictCount),
                        color = cs.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                }
                FilledTonalButton(
                    onClick = { showClearUserDictConfirm = true },
                    enabled = !isDictBusy,
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.DeleteTrash,
                        contentDescription = clearUserDictCd,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.settings_clear), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }

            if (blockedWords.isNotEmpty()) {
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = pluralStringResource(R.plurals.settings_blocked_words_1_d, blockedWords.size, blockedWords.size),
                        color = cs.onSurface,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = stringResource(R.string.settings_tap_to_show_a_word_again),
                        color = cs.onSurfaceVariant,
                        fontSize = 11.5.sp
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    blockedWords.forEach { word ->
                        val showAgainLabel = stringResource(R.string.settings_show_1_s_again, word)
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(cs.surfaceVariant)
                                .border(0.8.dp, cs.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(50))
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = showAgainLabel
                                }
                                .clickable { onUnblockWord(word) }
                                .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = word,
                                color = cs.onSurface,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                            Icon(
                                imageVector = NeximeIcons.CloseX,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                }
            }
        }
    },

    SettingsSectionEntry(
        id = "dictionary_backup",
        categories = setOf(SettingsCategoryTab.CLIPBOARD_SYNC),
        titleRes = R.string.settings_dictionary_backup,
        icon = NeximeIcons.DictBook,
        keywords = "词库 备份 恢复 詞庫 備份 還原 辞書 バックアップ 復元 dictionary backup restore nexime-dict"
    ) {
        Gm3SectionCard(title = stringResource(R.string.settings_dictionary_backup), icon = NeximeIcons.DictBook) {
            personalDictionaryBackup()
        }
    },
    SettingsSectionEntry(
        id = "neural_engine",
        categories = setOf(SettingsCategoryTab.AI_DICTIONARY),
        titleRes = R.string.settings_neural_engine_model_weights,
        icon = SettingsIcons.Sparkle,
        keywords = "神经引擎 模型 权重 下载 导入 gguf qwen3 jni 本地模型 离线大模型 neural weights download import cdn chiboard"
    ) {
        val modelContext = LocalContext.current
        var customUrlExpanded by remember { mutableStateOf(false) }
        var customModelUrl by remember { mutableStateOf("") }
        var pendingDeleteModel by remember { mutableStateOf<InstalledGgufModel?>(null) }
        val activeMainModel = remember(installedGgufModels) {
            installedGgufModels.firstOrNull { it.slot == GgufModelSlot.PINYIN_MAIN && it.isSelectedForSlot }
        }
        val activeChiboardModel = remember(installedGgufModels) {
            installedGgufModels.firstOrNull { it.slot == GgufModelSlot.CHIBOARD && it.isSelectedForSlot }
        }

        pendingDeleteModel?.let { toDelete ->
            AlertDialog(
                onDismissRequest = { pendingDeleteModel = null },
                title = {
                    Text(
                        stringResource(R.string.settings_delete_local_model),
                        fontWeight = FontWeight.SemiBold
                    )
                },
                text = {
                    Text(
                        stringResource(R.string.settings_delete_model_confirmation, toDelete.displayTitle(modelContext), toDelete.fileName, toDelete.sizeMb)
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingDeleteModel = null
                            onDeleteGgufModel(toDelete)
                        }
                    ) {
                        Text(stringResource(R.string.settings_delete), color = cs.error, fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDeleteModel = null }) {
                        Text(stringResource(R.string.settings_cancel))
                    }
                }
            )
        }

        Gm3SectionCard(
            title = stringResource(R.string.settings_neural_engine_model_weights),
            icon = SettingsIcons.Sparkle
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Gm3StatusBadge(
                    label = stringResource(R.string.settings_jni),
                    ready = jniLoaded,
                    modifier = Modifier.weight(1f)
                )
                Gm3StatusBadge(
                    label = stringResource(R.string.settings_dict),
                    ready = sqlitePresent,
                    modifier = Modifier.weight(1f)
                )
                Gm3StatusBadge(
                    label = if (ggufPresent) stringResource(R.string.settings_gguf_size_mb, ggufSizeMb)
                    else stringResource(R.string.settings_gguf_format),
                    ready = ggufPresent,
                    modifier = Modifier.weight(1.1f)
                )
                if (chiboardGgufPresent) {
                    Gm3StatusBadge(
                        label = stringResource(R.string.settings_chiboard_1_dm, chiboardGgufSizeMb),
                        ready = true,
                        modifier = Modifier.weight(1.2f)
                    )
                }
            }

            // 0. Clear Active Model Summary Banner
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        if (activeMainModel != null || activeChiboardModel != null) {
                            cs.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            cs.surfaceVariant.copy(alpha = 0.5f)
                        }
                    )
                    .border(
                        width = 1.dp,
                        color = if (activeMainModel != null || activeChiboardModel != null) {
                            cs.primary.copy(alpha = 0.45f)
                        } else {
                            cs.outlineVariant.copy(alpha = 0.45f)
                        },
                        shape = RoundedCornerShape(14.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (activeMainModel != null || activeChiboardModel != null) {
                            NeximeIcons.CheckCircle
                        } else {
                            SettingsIcons.Sparkle
                        },
                        contentDescription = null,
                        tint = if (activeMainModel != null || activeChiboardModel != null) cs.primary else cs.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(R.string.settings_currently_selected_model),
                        color = cs.onSurface,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (activeMainModel != null) {
                    Text(
                        text = stringResource(R.string.settings_general_1_s_2_d_mb, activeMainModel.displayTitle(modelContext), activeMainModel.sizeMb),
                        color = cs.onPrimaryContainer,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = activeMainModel.fileName,
                        color = cs.onSurfaceVariant,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                } else {
                    Text(
                        text = if (BuildConfig.OFFLINE) {
                            stringResource(R.string.settings_general_not_installed)
                        } else stringResource(R.string.settings_general_not_installed_download_or_import),
                        color = cs.onSurfaceVariant,
                        fontSize = 11.5.sp
                    )
                }
                if (activeChiboardModel != null) {
                    Text(
                        text = stringResource(R.string.settings_chiboard_1_s_2_d_mb, activeChiboardModel.displayTitle(modelContext), activeChiboardModel.sizeMb),
                        color = cs.onPrimaryContainer,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // 1. Installed Local Models List (select / switch / delete)
            if (installedGgufModels.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = pluralStringResource(R.plurals.settings_installed_local_models, installedGgufModels.size, installedGgufModels.size),
                        color = cs.onSurface,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.settings_tap_to_switch),
                        color = cs.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    installedGgufModels.forEach { model ->
                        val isSelected = model.isSelectedForSlot
                        val slotTag = when (model.slot) {
                            GgufModelSlot.PINYIN_MAIN -> stringResource(R.string.settings_general)
                            GgufModelSlot.CHIBOARD -> stringResource(R.string.settings_chiboard)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(13.dp))
                                .background(
                                    if (isSelected) cs.primaryContainer.copy(alpha = 0.72f)
                                    else cs.surfaceVariant.copy(alpha = 0.45f)
                                )
                                .border(
                                    width = if (isSelected) 1.25.dp else 0.8.dp,
                                    color = if (isSelected) cs.primary else cs.outlineVariant.copy(alpha = 0.45f),
                                    shape = RoundedCornerShape(13.dp)
                                )
                                .clickable(enabled = !isGgufBusy && !isSelected) {
                                    onSelectGgufModel(model)
                                }
                                .padding(horizontal = 11.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(if (isSelected) cs.primary else cs.secondaryContainer)
                                            .padding(horizontal = 6.dp, vertical = 1.5.dp)
                                    ) {
                                        Text(
                                            text = slotTag,
                                            color = if (isSelected) cs.onPrimary else cs.onSecondaryContainer,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1
                                        )
                                    }
                                    Text(
                                        text = model.displayTitle(modelContext),
                                        color = if (isSelected) cs.onPrimaryContainer else cs.onSurface,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.settings_model_filename_size, model.fileName, model.sizeMb),
                                    color = if (isSelected) {
                                        cs.onPrimaryContainer.copy(alpha = 0.78f)
                                    } else {
                                        cs.onSurfaceVariant
                                    },
                                    fontSize = 10.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (isSelected) {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(cs.primary)
                                        .padding(horizontal = 9.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.CheckDone,
                                        contentDescription = selectedCd,
                                        tint = cs.onPrimary,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.settings_selected),
                                        color = cs.onPrimary,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                            } else {
                                FilledTonalButton(
                                    onClick = { onSelectGgufModel(model) },
                                    enabled = !isGgufBusy,
                                    shape = RoundedCornerShape(18.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.settings_use),
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = !isGgufBusy) { pendingDeleteModel = model },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.DeleteTrash,
                                    contentDescription = stringResource(R.string.settings_delete_1_s, model.fileName),
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 2. Local file import (always supported, preserves filename & auto-selects)
            if (ggufPresent) {
                FilledTonalButton(
                    onClick = onImportGguf,
                    enabled = !isGgufBusy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.UploadImport,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        if (isGgufBusy) stringResource(R.string.settings_working)
                        else stringResource(R.string.settings_import_local_gguf_model_file),
                        fontWeight = FontWeight.Medium
                    )
                }
            } else {
                Button(
                    onClick = onImportGguf,
                    enabled = !isGgufBusy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.UploadImport,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        if (isGgufBusy) stringResource(R.string.settings_working)
                        else stringResource(R.string.settings_import_local_gguf_weight),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            if (BuildConfig.OFFLINE) {
                Text(stringResource(R.string.offline_import_model), color = cs.onSurfaceVariant, fontSize = 12.sp)
                if (importStatus.isNotEmpty()) {
                    Text(importStatus, color = cs.primary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
                return@Gm3SectionCard
            }

            // 3. Online CDN weight download presets (https://file.koi.ci/d/cdn/)
            Text(
                text = stringResource(R.string.settings_download_weights_online_official_cdn),
                color = cs.onSurface,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = stringResource(R.string.settings_download_quantized_gguf_weights_from_file),
                color = cs.onSurfaceVariant,
                fontSize = 11.5.sp,
                lineHeight = 16.sp
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GgufModelCatalog.PRESETS.forEach { preset ->
                    val isThisDownloading = isGgufBusy && activeGgufDownloadId == preset.id
                    val installedMatch = installedGgufModels.firstOrNull {
                        it.fileName.equals(preset.targetFileName, ignoreCase = true)
                    }
                    val isPresetActive = installedMatch?.isSelectedForSlot == true
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (isPresetActive) cs.primaryContainer.copy(alpha = 0.45f)
                                else cs.surfaceVariant.copy(alpha = 0.42f)
                            )
                            .border(
                                width = if (isThisDownloading || isPresetActive) 1.2.dp else 1.dp,
                                color = when {
                                    isThisDownloading -> cs.primary
                                    isPresetActive -> cs.primary.copy(alpha = 0.75f)
                                    else -> cs.outlineVariant.copy(alpha = 0.45f)
                                },
                                shape = RoundedCornerShape(14.dp)
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(preset.titleRes),
                                    color = cs.onSurface,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2
                                )
                                Text(
                                    text = stringResource(R.string.settings_model_filename_size, stringResource(preset.descriptionRes), preset.sizeMb),
                                    color = cs.onSurfaceVariant,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp
                                )
                            }
                            when {
                                isThisDownloading -> {
                                    OutlinedButton(
                                        onClick = onCancelGgufDownload,
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text(stringResource(R.string.settings_cancel), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                                isPresetActive -> {
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(50))
                                            .background(cs.primary)
                                            .padding(horizontal = 9.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Icon(
                                            imageVector = NeximeIcons.CheckDone,
                                            contentDescription = selectedCd,
                                            tint = cs.onPrimary,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Text(
                                            text = stringResource(R.string.settings_active),
                                            color = cs.onPrimary,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                                installedMatch != null -> {
                                    FilledTonalButton(
                                        onClick = { onSelectGgufModel(installedMatch) },
                                        enabled = !isGgufBusy,
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            stringResource(R.string.settings_use),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                                else -> {
                                    FilledTonalButton(
                                        onClick = { onDownloadGgufPreset(preset) },
                                        enabled = !isGgufBusy,
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            stringResource(R.string.settings_download),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }
                        }

                        if (isThisDownloading) {
                            val progress = ggufDownloadProgress
                            if (progress != null) {
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                )
                            }
                        }
                    }
                }
            }

            // 3. Optional custom download URL
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { customUrlExpanded = !customUrlExpanded }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.settings_download_gguf_from_custom_url),
                    color = cs.primary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = if (customUrlExpanded) "▲" else "▼",
                    color = cs.primary,
                    fontSize = 11.sp
                )
            }

            if (customUrlExpanded) {
                OutlinedTextField(
                    value = customModelUrl,
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.Globe) },
                    onValueChange = { customModelUrl = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !isGgufBusy,
                    placeholder = {
                        Text(
                            text = GgufModelCatalog.PRESETS.first().url,
                            fontSize = 11.5.sp
                        )
                    },
                    label = {
                        Text(stringResource(R.string.settings_direct_gguf_url_http_https), fontSize = 12.sp)
                    },
                    shape = RoundedCornerShape(12.dp)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val isCustomDownloading = isGgufBusy && activeGgufDownloadId == "custom_url"
                    if (isCustomDownloading) {
                        OutlinedButton(
                            onClick = onCancelGgufDownload,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Text(stringResource(R.string.settings_cancel_download), fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        Button(
                            onClick = { onDownloadGgufUrl(customModelUrl) },
                            enabled = !isGgufBusy && customModelUrl.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Text(stringResource(R.string.settings_download_install_from_url), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (isGgufBusy && activeGgufDownloadId == "custom_url") {
                    val progress = ggufDownloadProgress
                    if (progress != null) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                    }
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
        }
    },

    SettingsSectionEntry(
        id = "plugins_center",
        categories = setOf(SettingsCategoryTab.ADDONS),
        titleRes = R.string.settings_cross_platform_plugins_shared_settings,
        icon = NeximeIcons.AppsGrid,
        keywords = "插件 plugin 跨端 js nexplugin quickjs webview sdk 扩展 脚本 共用设置 桌面 windows linux settings 签名"
    ) {
        CrossPlatformPluginCenterCard()
    }
)
