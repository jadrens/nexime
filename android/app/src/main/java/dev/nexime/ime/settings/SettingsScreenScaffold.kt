package dev.nexime.ime

import androidx.activity.compose.BackHandler
import android.content.res.Configuration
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
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.core.view.WindowCompat
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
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
import java.util.Locale
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.SoftwareKeyboardController
import dev.nexime.ime.SettingsActivity.*
import dev.nexime.ime.SettingsActivity.Companion.EXTRA_TARGET_CATEGORY
import dev.nexime.ime.SettingsActivity.Companion.EXTRA_TARGET_SECTION
import androidx.compose.ui.res.pluralStringResource

internal class SettingsScreenScope(
    val useDarkTheme: Boolean,
    val deepLinkCategory: String?,
    val deepLinkSection: String?,
    val deepLinkEpoch: Int,
    val imeEnabled: Boolean,
    val imeDefault: Boolean,
    val keyboardLayoutSelection: KeyboardLayoutSelection,
    val onSelectKeyboardLayout: (KeyboardLayoutSelection) -> Unit,
    val themeMode: String,
    val colorPreset: String,
    val showKeyBorders: Boolean,
    val keyPreviewPopup: Boolean,
    val longPressDelayMs: Int,
    val handwritingAutoCommitMs: Int,
    val handwritingFullScreen: Boolean,
    val keySoundEnabled: Boolean,
    val keySoundVolume: Int,
    val hapticIntensity: Int,
    val keyFeedbackStyle: KeyFeedbackStyle,
    val autoCapEnabled: Boolean,
    val doubleSpacePeriod: Boolean,
    val glideTypingEnabled: Boolean,
    val chineseAutoPair: Boolean,
    val floatingMode: Boolean,
    val fuzzyConfig: FuzzyPinyinConfig,
    val cloudSuggestionsEnabled: Boolean,
    val cloudProvider: String,
    val cloudWifiOnly: Boolean,
    val llmSuggestEnabled: Boolean,
    val llmSuggestBaseUrl: String,
    val llmSuggestApiKey: String,
    val llmSuggestModel: String,
    val llmTestBusy: Boolean,
    val llmTestResult: Pair<Boolean, String>?,
    val flickUpEnabled: Boolean,
    val flickDownUppercase: Boolean,
    val smartDigitPunct: Boolean,
    val t9PunctOrder: List<String>,
    val fancyTextStyleId: String,
    val englishLetterMode: Boolean,
    val twoRowCandidateMode: Boolean,
    val toolbarOrder: List<String>,
    val hiddenToolbarTools: Set<String>,
    val translateDirectionId: String,
    val quickPhrases: List<QuickPhraseItem>,
    val voiceContinuous: Boolean,
    val hasScreenshotMediaPerm: Boolean,
    val hasPartialMediaPerm: Boolean,
    val userShortcuts: List<UserShortcut>,
    val blockedWords: List<String>,
    val bottomPaddingDp: Int,
    val respectNavBarInset: Boolean,
    val keyboardHeightPercent: Int,
    val keyboardWidthPercent: Int,
    val keyboardOffsetXDp: Int,
    val oneHandedMode: String,
    val showNumberRow: Boolean,
    val showShuangpinHints: Boolean,
    val hideJapaneseInput: Boolean = false,
    val inlineComposing: Boolean,
    val hapticEnabled: Boolean,
    val typoTolerant: Boolean,
    val hasMicPermission: Boolean,
    val voiceServiceAvailable: Boolean,
    val onDeviceVoiceSupported: Boolean,
    val voiceLanguageMode: String,
    val voicePreferOnDevice: Boolean,
    val voiceBackendMode: String,
    val voiceApiFormat: String,
    val voiceApiBaseUrl: String,
    val voiceApiKey: String,
    val voiceApiModel: String,
    val voiceApiPrompt: String,
    val voiceTestBusy: Boolean,
    val voiceTestResult: Pair<Boolean, String>?,
    val userDictCount: Int,
    val externalDictCount: Int,
    val dictImportStatus: String,
    val isDictBusy: Boolean,
    val ggufPresent: Boolean,
    val ggufSizeMb: Int,
    val chiboardGgufPresent: Boolean = false,
    val chiboardGgufSizeMb: Int = 0,
    val installedGgufModels: List<InstalledGgufModel> = emptyList(),
    val sqlitePresent: Boolean,
    val jniLoaded: Boolean,
    val importStatus: String,
    val isGgufBusy: Boolean,
    val ggufDownloadProgress: Float? = null,
    val activeGgufDownloadId: String? = null,
    val sandboxText: String,
    val onSandboxChange: (String) -> Unit,
    val onOpenSystemImeSettings: () -> Unit,
    val onShowImePicker: () -> Unit,
    val onSelectColorPreset: (String) -> Unit,
    val onToggleShowKeyBorders: (Boolean) -> Unit,
    val onToggleKeyPreviewPopup: (Boolean) -> Unit,
    val onUpdateLongPressDelayMs: (Int) -> Unit,
    val onUpdateHandwritingAutoCommitMs: (Int) -> Unit,
    val onSetHandwritingFullScreen: (Boolean) -> Unit,
    val onToggleKeySoundEnabled: (Boolean) -> Unit,
    val onUpdateKeySoundVolume: (Int) -> Unit,
    val onUpdateHapticIntensity: (Int) -> Unit,
    val onSelectKeyFeedbackStyle: (KeyFeedbackStyle) -> Unit,
    val onToggleAutoCap: (Boolean) -> Unit,
    val onToggleDoubleSpacePeriod: (Boolean) -> Unit,
    val onToggleGlideTyping: (Boolean) -> Unit,
    val onToggleChineseAutoPair: (Boolean) -> Unit,
    val onToggleFloatingMode: (Boolean) -> Unit,
    val onUpdateFuzzyConfig: (FuzzyPinyinConfig) -> Unit,
    val onToggleCloudSuggestions: (Boolean) -> Unit,
    val onSelectCloudProvider: (String) -> Unit,
    val onToggleCloudWifiOnly: (Boolean) -> Unit,
    val onToggleLlmSuggestEnabled: (Boolean) -> Unit,
    val onUpdateLlmSuggestBaseUrl: (String) -> Unit,
    val onUpdateLlmSuggestApiKey: (String) -> Unit,
    val onUpdateLlmSuggestModel: (String) -> Unit,
    val onSelectLlmPreset: (String, String) -> Unit,
    val onCrossFillLlmFromVoice: () -> Unit = {},
    val onTestLlmConnection: () -> Unit,
    val onToggleFlickUpEnabled: (Boolean) -> Unit,
    val onToggleFlickDownUppercase: (Boolean) -> Unit,
    val onToggleSmartDigitPunct: (Boolean) -> Unit,
    val onUpdateT9PunctOrder: (List<String>) -> Unit,
    val onSelectFancyTextStyle: (String) -> Unit,
    val onToggleEnglishLetterMode: (Boolean) -> Unit,
    val onToggleTwoRowCandidateMode: (Boolean) -> Unit,
    val onUpdateToolbarOrder: (List<String>) -> Unit = {},
    val onUpdateHiddenToolbarTools: (Set<String>) -> Unit = {},
    val onSelectTranslateDirection: (String) -> Unit = {},
    val onAddQuickPhrase: (QuickPhraseCategory, String, String) -> Unit = { _, _, _ -> },
    val onUpdateQuickPhrase: (String, QuickPhraseCategory?, String, String) -> Unit = { _, _, _, _ -> },
    val onToggleQuickPhrasePin: (String) -> Unit = {},
    val onRemoveQuickPhrase: (String) -> Unit = {},
    val onResetQuickPhrases: () -> Unit = {},
    val onAddShortcut: (String, String) -> Unit,
    val onRemoveShortcut: (String) -> Unit,
    val onUnblockWord: (String) -> Unit,
    val onRequestScreenshotPermission: () -> Unit,
    val onToggleVoiceContinuous: (Boolean) -> Unit,
    val onUpdateBottomPaddingDp: (Int) -> Unit,
    val onToggleRespectNavBarInset: (Boolean) -> Unit,
    val onUpdateKeyboardHeightPercent: (Int) -> Unit,
    val onUpdateKeyboardWidthPercent: (Int) -> Unit,
    val onUpdateKeyboardOffsetXDp: (Int) -> Unit,
    val onResetKeyboardDimensions: () -> Unit,
    val onSelectOneHandedMode: (String) -> Unit,
    val onSelectThemeMode: (String) -> Unit,
    val onToggleNumberRow: (Boolean) -> Unit,
    val onToggleShuangpinHints: (Boolean) -> Unit,
    val onSetHideJapanese: (Boolean) -> Unit = {},
    val onToggleInlineComposing: (Boolean) -> Unit,
    val onToggleHaptic: (Boolean) -> Unit,
    val onToggleTypo: (Boolean) -> Unit,
    val onRequestMicPermission: () -> Unit,
    val onSelectVoiceLanguageMode: (String) -> Unit,
    val onToggleVoicePreferOnDevice: (Boolean) -> Unit,
    val onOpenVoiceSystemSettings: () -> Unit,
    val onSelectVoiceBackendMode: (String) -> Unit,
    val onSelectVoiceApiFormat: (String) -> Unit,
    val onUpdateVoiceApiBaseUrl: (String) -> Unit,
    val onUpdateVoiceApiKey: (String) -> Unit,
    val onUpdateVoiceApiModel: (String) -> Unit,
    val onUpdateVoiceApiPrompt: (String) -> Unit,
    val onSelectVoiceAsrPreset: (String, String, String) -> Unit,
    val onCrossFillVoiceFromLlm: () -> Unit = {},
    val onTestVoiceApiConnection: () -> Unit,
    val onImportExternalDict: () -> Unit,
    val personalDictionaryMigration: @Composable () -> Unit,
    val personalDictionaryBackup: @Composable () -> Unit,
    val onClearExternalDict: () -> Unit,
    val onClearUserDict: () -> Unit,
    val onImportGguf: () -> Unit,
    val onDownloadGgufPreset: (GgufModelPreset) -> Unit = {},
    val onDownloadGgufUrl: (String) -> Unit = {},
    val onCancelGgufDownload: () -> Unit = {},
    val onSelectGgufModel: (InstalledGgufModel) -> Unit = {},
    val onDeleteGgufModel: (InstalledGgufModel) -> Unit = {},
    val cs: ColorScheme,
    val focusManager: FocusManager,
    val keyboardController: SoftwareKeyboardController?,
    val selectedCd: String,
    val resetDimensionsCd: String,
    val resetOrderCd: String,
    val moveLeftCd: String,
    val moveRightCd: String,
    val clearExternalDictCd: String,
    val clearUserDictCd: String,
    val fuzzyRows: List<List<FuzzyPairChipSpec>>,
    val presetRows: List<List<NeximeColorPreset>>,
    val fancyRows: List<List<FancyTextStyle>>,
    val pinToolToTopFive: (String) -> Unit,
    forceIdleHeaderEpochState: MutableIntState,
    shortcutKeyDraftState: MutableState<String>,
    shortcutExpDraftState: MutableState<String>,
    showClearExternalDictConfirmState: MutableState<Boolean>,
    showClearUserDictConfirmState: MutableState<Boolean>,
    showResetQuickPhrasesConfirmState: MutableState<Boolean>
) {
    var forceIdleHeaderEpoch by forceIdleHeaderEpochState
    var shortcutKeyDraft by shortcutKeyDraftState
    var shortcutExpDraft by shortcutExpDraftState
    var showClearExternalDictConfirm by showClearExternalDictConfirmState
    var showClearUserDictConfirm by showClearUserDictConfirmState
    var showResetQuickPhrasesConfirm by showResetQuickPhrasesConfirmState
}

internal data class SettingsPage(val category: SettingsCategoryTab, val sectionId: String?) {
    val depth: Int get() = when {
        sectionId != null -> 2
        category != SettingsCategoryTab.ALL -> 1
        else -> 0
    }
}

@Composable
internal fun NeximeSettingsScreen(
    useDarkTheme: Boolean = isSystemInDarkTheme(),
    deepLinkCategory: String? = null,
    deepLinkSection: String? = null,
    deepLinkEpoch: Int = 0,
    imeEnabled: Boolean,
    imeDefault: Boolean,
    keyboardLayoutSelection: KeyboardLayoutSelection,
    onSelectKeyboardLayout: (KeyboardLayoutSelection) -> Unit,
    themeMode: String,
    colorPreset: String,
    showKeyBorders: Boolean,
    keyPreviewPopup: Boolean,
    longPressDelayMs: Int,
    handwritingAutoCommitMs: Int,
    handwritingFullScreen: Boolean,
    keySoundEnabled: Boolean,
    keySoundVolume: Int,
    hapticIntensity: Int,
    keyFeedbackStyle: KeyFeedbackStyle,
    autoCapEnabled: Boolean,
    doubleSpacePeriod: Boolean,
    glideTypingEnabled: Boolean,
    chineseAutoPair: Boolean,
    floatingMode: Boolean,
    fuzzyConfig: FuzzyPinyinConfig,
    cloudSuggestionsEnabled: Boolean,
    cloudProvider: String,
    cloudWifiOnly: Boolean,
    llmSuggestEnabled: Boolean,
    llmSuggestBaseUrl: String,
    llmSuggestApiKey: String,
    llmSuggestModel: String,
    llmTestBusy: Boolean,
    llmTestResult: Pair<Boolean, String>?,
    flickUpEnabled: Boolean,
    flickDownUppercase: Boolean,
    smartDigitPunct: Boolean,
    t9PunctOrder: List<String>,
    fancyTextStyleId: String,
    englishLetterMode: Boolean,
    twoRowCandidateMode: Boolean,
    toolbarOrder: List<String> = DEFAULT_NEXIME_TOOLBAR_ORDER,
    hiddenToolbarTools: Set<String> = emptySet(),
    translateDirectionId: String = TranslateDirection.AUTO_ZH_EN.id,
    quickPhrases: List<QuickPhraseItem> = emptyList(),
    voiceContinuous: Boolean,
    hasScreenshotMediaPerm: Boolean,
    hasPartialMediaPerm: Boolean = false,
    userShortcuts: List<UserShortcut>,
    blockedWords: List<String>,
    bottomPaddingDp: Int,
    respectNavBarInset: Boolean,
    keyboardHeightPercent: Int,
    keyboardWidthPercent: Int,
    keyboardOffsetXDp: Int,
    oneHandedMode: String,
    showNumberRow: Boolean,
    showShuangpinHints: Boolean,
    hideJapaneseInput: Boolean = false,
    inlineComposing: Boolean,
    hapticEnabled: Boolean,
    typoTolerant: Boolean,
    hasMicPermission: Boolean,
    voiceServiceAvailable: Boolean,
    onDeviceVoiceSupported: Boolean,
    voiceLanguageMode: String,
    voicePreferOnDevice: Boolean,
    voiceBackendMode: String,
    voiceApiFormat: String,
    voiceApiBaseUrl: String,
    voiceApiKey: String,
    voiceApiModel: String,
    voiceApiPrompt: String,
    voiceTestBusy: Boolean,
    voiceTestResult: Pair<Boolean, String>?,
    userDictCount: Int,
    externalDictCount: Int,
    dictImportStatus: String,
    isDictBusy: Boolean,
    ggufPresent: Boolean,
    ggufSizeMb: Int,
    chiboardGgufPresent: Boolean = false,
    chiboardGgufSizeMb: Int = 0,
    installedGgufModels: List<InstalledGgufModel> = emptyList(),
    sqlitePresent: Boolean,
    jniLoaded: Boolean,
    importStatus: String,
    isGgufBusy: Boolean,
    ggufDownloadProgress: Float? = null,
    activeGgufDownloadId: String? = null,
    sandboxText: String,
    onSandboxChange: (String) -> Unit,
    onOpenSystemImeSettings: () -> Unit,
    onShowImePicker: () -> Unit,
    onSelectColorPreset: (String) -> Unit,
    onToggleShowKeyBorders: (Boolean) -> Unit,
    onToggleKeyPreviewPopup: (Boolean) -> Unit,
    onUpdateLongPressDelayMs: (Int) -> Unit,
    onUpdateHandwritingAutoCommitMs: (Int) -> Unit,
    onSetHandwritingFullScreen: (Boolean) -> Unit,
    onToggleKeySoundEnabled: (Boolean) -> Unit,
    onUpdateKeySoundVolume: (Int) -> Unit,
    onUpdateHapticIntensity: (Int) -> Unit,
    onSelectKeyFeedbackStyle: (KeyFeedbackStyle) -> Unit,
    onToggleAutoCap: (Boolean) -> Unit,
    onToggleDoubleSpacePeriod: (Boolean) -> Unit,
    onToggleGlideTyping: (Boolean) -> Unit,
    onToggleChineseAutoPair: (Boolean) -> Unit,
    onToggleFloatingMode: (Boolean) -> Unit,
    onUpdateFuzzyConfig: (FuzzyPinyinConfig) -> Unit,
    onToggleCloudSuggestions: (Boolean) -> Unit,
    onSelectCloudProvider: (String) -> Unit,
    onToggleCloudWifiOnly: (Boolean) -> Unit,
    onToggleLlmSuggestEnabled: (Boolean) -> Unit,
    onUpdateLlmSuggestBaseUrl: (String) -> Unit,
    onUpdateLlmSuggestApiKey: (String) -> Unit,
    onUpdateLlmSuggestModel: (String) -> Unit,
    onSelectLlmPreset: (String, String) -> Unit,
    onCrossFillLlmFromVoice: () -> Unit = {},
    onTestLlmConnection: () -> Unit,
    onToggleFlickUpEnabled: (Boolean) -> Unit,
    onToggleFlickDownUppercase: (Boolean) -> Unit,
    onToggleSmartDigitPunct: (Boolean) -> Unit,
    onUpdateT9PunctOrder: (List<String>) -> Unit,
    onSelectFancyTextStyle: (String) -> Unit,
    onToggleEnglishLetterMode: (Boolean) -> Unit,
    onToggleTwoRowCandidateMode: (Boolean) -> Unit,
    onUpdateToolbarOrder: (List<String>) -> Unit = {},
    onUpdateHiddenToolbarTools: (Set<String>) -> Unit = {},
    onSelectTranslateDirection: (String) -> Unit = {},
    onAddQuickPhrase: (QuickPhraseCategory, String, String) -> Unit = { _, _, _ -> },
    onUpdateQuickPhrase: (String, QuickPhraseCategory?, String, String) -> Unit = { _, _, _, _ -> },
    onToggleQuickPhrasePin: (String) -> Unit = {},
    onRemoveQuickPhrase: (String) -> Unit = {},
    onResetQuickPhrases: () -> Unit = {},
    onAddShortcut: (String, String) -> Unit,
    onRemoveShortcut: (String) -> Unit,
    onUnblockWord: (String) -> Unit,
    onRequestScreenshotPermission: () -> Unit,
    onToggleVoiceContinuous: (Boolean) -> Unit,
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
    onSetHideJapanese: (Boolean) -> Unit = {},
    onToggleInlineComposing: (Boolean) -> Unit,
    onToggleHaptic: (Boolean) -> Unit,
    onToggleTypo: (Boolean) -> Unit,
    onRequestMicPermission: () -> Unit,
    onSelectVoiceLanguageMode: (String) -> Unit,
    onToggleVoicePreferOnDevice: (Boolean) -> Unit,
    onOpenVoiceSystemSettings: () -> Unit,
    onSelectVoiceBackendMode: (String) -> Unit,
    onSelectVoiceApiFormat: (String) -> Unit,
    onUpdateVoiceApiBaseUrl: (String) -> Unit,
    onUpdateVoiceApiKey: (String) -> Unit,
    onUpdateVoiceApiModel: (String) -> Unit,
    onUpdateVoiceApiPrompt: (String) -> Unit,
    onSelectVoiceAsrPreset: (String, String, String) -> Unit,
    onCrossFillVoiceFromLlm: () -> Unit = {},
    onTestVoiceApiConnection: () -> Unit,
    onImportExternalDict: () -> Unit,
    personalDictionaryMigration: @Composable () -> Unit,
    personalDictionaryBackup: @Composable () -> Unit,
    onClearExternalDict: () -> Unit,
    onClearUserDict: () -> Unit,
    onImportGguf: () -> Unit,
    onDownloadGgufPreset: (GgufModelPreset) -> Unit = {},
    onDownloadGgufUrl: (String) -> Unit = {},
    onCancelGgufDownload: () -> Unit = {},
    onSelectGgufModel: (InstalledGgufModel) -> Unit = {},
    onDeleteGgufModel: (InstalledGgufModel) -> Unit = {}
) {
    val cs = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current

    val selectedCd = stringResource(R.string.cd_selected)
    val resetDimensionsCd = stringResource(R.string.cd_reset_dimensions)
    val resetOrderCd = stringResource(R.string.cd_reset_order)
    val moveLeftCd = stringResource(R.string.cd_move_left)
    val moveRightCd = stringResource(R.string.cd_move_right)
    val clearExternalDictCd = stringResource(R.string.cd_clear_external_dict)
    val clearUserDictCd = stringResource(R.string.cd_clear_user_dict)
    val fuzzyRows = remember { FUZZY_PAIR_SPECS.chunked(3) }
    val presetRows = remember { NeximeColorPreset.entries.chunked(2) }
    val fancyRows = remember { FancyTextStyle.entries.chunked(2) }

    var activeCategory by rememberSaveable { mutableStateOf(SettingsCategoryTab.ALL) }
    var activeSectionId by rememberSaveable { mutableStateOf<String?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val forceIdleHeaderEpochState = remember { mutableIntStateOf(0) }
    var forceIdleHeaderEpoch by forceIdleHeaderEpochState
    val shortcutKeyDraftState = remember { mutableStateOf("") }
    var shortcutKeyDraft by shortcutKeyDraftState
    val shortcutExpDraftState = remember { mutableStateOf("") }
    var shortcutExpDraft by shortcutExpDraftState

    // Destructive action confirmation dialogs
    val showClearExternalDictConfirmState = remember { mutableStateOf(false) }
    var showClearExternalDictConfirm by showClearExternalDictConfirmState
    val showClearUserDictConfirmState = remember { mutableStateOf(false) }
    var showClearUserDictConfirm by showClearUserDictConfirmState
    val showResetQuickPhrasesConfirmState = remember { mutableStateOf(false) }
    var showResetQuickPhrasesConfirm by showResetQuickPhrasesConfirmState
    var scrollResetEpoch by remember { mutableIntStateOf(0) }
    val isSystemImeOpen = WindowInsets.ime.getBottom(density) > 0

    if (showClearExternalDictConfirm) {
        AlertDialog(
            onDismissRequest = { showClearExternalDictConfirm = false },
            title = { Text(stringResource(R.string.settings_clear_the_imported_dictionary), fontWeight = FontWeight.SemiBold) },
            text = {
                Text(pluralStringResource(R.plurals.settings_clear_imported_entries_confirmation, externalDictCount, externalDictCount))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearExternalDictConfirm = false
                        onClearExternalDict()
                    }
                ) {
                    Text(stringResource(R.string.settings_confirm_clear), color = cs.error, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearExternalDictConfirm = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showClearUserDictConfirm) {
        AlertDialog(
            onDismissRequest = { showClearUserDictConfirm = false },
            title = { Text(stringResource(R.string.settings_clear_learned_word_frequencies), fontWeight = FontWeight.SemiBold) },
            text = {
                Text(pluralStringResource(R.plurals.settings_clear_learned_entries_confirmation, userDictCount, userDictCount))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearUserDictConfirm = false
                        onClearUserDict()
                    }
                ) {
                    Text(stringResource(R.string.settings_confirm_clear), color = cs.error, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearUserDictConfirm = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    if (showResetQuickPhrasesConfirm) {
        AlertDialog(
            onDismissRequest = { showResetQuickPhrasesConfirm = false },
            title = { Text(stringResource(R.string.settings_restore_default_quick_phrases), fontWeight = FontWeight.SemiBold) },
            text = {
                Text(stringResource(R.string.settings_the_built_in_quick_phrases_will))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetQuickPhrasesConfirm = false
                        onResetQuickPhrases()
                    }
                ) {
                    Text(stringResource(R.string.settings_restore), color = cs.error, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetQuickPhrasesConfirm = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        )
    }

    val pinToolToTopFive: (String) -> Unit = { toolId ->
        val normalized = resolveFullToolbarOrder(toolbarOrder).toMutableList()
        val existingIdx = normalized.indexOf(toolId)
        if (existingIdx > 0) {
            normalized.removeAt(existingIdx)
            normalized.add(0, toolId)
        } else if (existingIdx < 0) {
            normalized.add(0, toolId)
        }
        onUpdateToolbarOrder(normalized)
        onUpdateHiddenToolbarTools(hiddenToolbarTools - toolId)
        forceIdleHeaderEpoch++
    }


    val screenScope = SettingsScreenScope(
        useDarkTheme = useDarkTheme,
        deepLinkCategory = deepLinkCategory,
        deepLinkSection = deepLinkSection,
        deepLinkEpoch = deepLinkEpoch,
        imeEnabled = imeEnabled,
        imeDefault = imeDefault,
        keyboardLayoutSelection = keyboardLayoutSelection,
        onSelectKeyboardLayout = onSelectKeyboardLayout,
        themeMode = themeMode,
        colorPreset = colorPreset,
        showKeyBorders = showKeyBorders,
        keyPreviewPopup = keyPreviewPopup,
        longPressDelayMs = longPressDelayMs,
        handwritingAutoCommitMs = handwritingAutoCommitMs,
        handwritingFullScreen = handwritingFullScreen,
        keySoundEnabled = keySoundEnabled,
        keySoundVolume = keySoundVolume,
        hapticIntensity = hapticIntensity,
        keyFeedbackStyle = keyFeedbackStyle,
        autoCapEnabled = autoCapEnabled,
        doubleSpacePeriod = doubleSpacePeriod,
        glideTypingEnabled = glideTypingEnabled,
        chineseAutoPair = chineseAutoPair,
        floatingMode = floatingMode,
        fuzzyConfig = fuzzyConfig,
        cloudSuggestionsEnabled = cloudSuggestionsEnabled,
        cloudProvider = cloudProvider,
        cloudWifiOnly = cloudWifiOnly,
        llmSuggestEnabled = llmSuggestEnabled,
        llmSuggestBaseUrl = llmSuggestBaseUrl,
        llmSuggestApiKey = llmSuggestApiKey,
        llmSuggestModel = llmSuggestModel,
        llmTestBusy = llmTestBusy,
        llmTestResult = llmTestResult,
        flickUpEnabled = flickUpEnabled,
        flickDownUppercase = flickDownUppercase,
        smartDigitPunct = smartDigitPunct,
        t9PunctOrder = t9PunctOrder,
        fancyTextStyleId = fancyTextStyleId,
        englishLetterMode = englishLetterMode,
        twoRowCandidateMode = twoRowCandidateMode,
        toolbarOrder = toolbarOrder,
        hiddenToolbarTools = hiddenToolbarTools,
        translateDirectionId = translateDirectionId,
        quickPhrases = quickPhrases,
        voiceContinuous = voiceContinuous,
        hasScreenshotMediaPerm = hasScreenshotMediaPerm,
        hasPartialMediaPerm = hasPartialMediaPerm,
        userShortcuts = userShortcuts,
        blockedWords = blockedWords,
        bottomPaddingDp = bottomPaddingDp,
        respectNavBarInset = respectNavBarInset,
        keyboardHeightPercent = keyboardHeightPercent,
        keyboardWidthPercent = keyboardWidthPercent,
        keyboardOffsetXDp = keyboardOffsetXDp,
        oneHandedMode = oneHandedMode,
        showNumberRow = showNumberRow,
        showShuangpinHints = showShuangpinHints,
        hideJapaneseInput = hideJapaneseInput,
        inlineComposing = inlineComposing,
        hapticEnabled = hapticEnabled,
        typoTolerant = typoTolerant,
        hasMicPermission = hasMicPermission,
        voiceServiceAvailable = voiceServiceAvailable,
        onDeviceVoiceSupported = onDeviceVoiceSupported,
        voiceLanguageMode = voiceLanguageMode,
        voicePreferOnDevice = voicePreferOnDevice,
        voiceBackendMode = voiceBackendMode,
        voiceApiFormat = voiceApiFormat,
        voiceApiBaseUrl = voiceApiBaseUrl,
        voiceApiKey = voiceApiKey,
        voiceApiModel = voiceApiModel,
        voiceApiPrompt = voiceApiPrompt,
        voiceTestBusy = voiceTestBusy,
        voiceTestResult = voiceTestResult,
        userDictCount = userDictCount,
        externalDictCount = externalDictCount,
        dictImportStatus = dictImportStatus,
        isDictBusy = isDictBusy,
        ggufPresent = ggufPresent,
        ggufSizeMb = ggufSizeMb,
        chiboardGgufPresent = chiboardGgufPresent,
        chiboardGgufSizeMb = chiboardGgufSizeMb,
        installedGgufModels = installedGgufModels,
        sqlitePresent = sqlitePresent,
        jniLoaded = jniLoaded,
        importStatus = importStatus,
        isGgufBusy = isGgufBusy,
        ggufDownloadProgress = ggufDownloadProgress,
        activeGgufDownloadId = activeGgufDownloadId,
        sandboxText = sandboxText,
        onSandboxChange = onSandboxChange,
        onOpenSystemImeSettings = onOpenSystemImeSettings,
        onShowImePicker = onShowImePicker,
        onSelectColorPreset = onSelectColorPreset,
        onToggleShowKeyBorders = onToggleShowKeyBorders,
        onToggleKeyPreviewPopup = onToggleKeyPreviewPopup,
        onUpdateLongPressDelayMs = onUpdateLongPressDelayMs,
        onUpdateHandwritingAutoCommitMs = onUpdateHandwritingAutoCommitMs,
        onSetHandwritingFullScreen = onSetHandwritingFullScreen,
        onToggleKeySoundEnabled = onToggleKeySoundEnabled,
        onUpdateKeySoundVolume = onUpdateKeySoundVolume,
        onUpdateHapticIntensity = onUpdateHapticIntensity,
        onSelectKeyFeedbackStyle = onSelectKeyFeedbackStyle,
        onToggleAutoCap = onToggleAutoCap,
        onToggleDoubleSpacePeriod = onToggleDoubleSpacePeriod,
        onToggleGlideTyping = onToggleGlideTyping,
        onToggleChineseAutoPair = onToggleChineseAutoPair,
        onToggleFloatingMode = onToggleFloatingMode,
        onUpdateFuzzyConfig = onUpdateFuzzyConfig,
        onToggleCloudSuggestions = onToggleCloudSuggestions,
        onSelectCloudProvider = onSelectCloudProvider,
        onToggleCloudWifiOnly = onToggleCloudWifiOnly,
        onToggleLlmSuggestEnabled = onToggleLlmSuggestEnabled,
        onUpdateLlmSuggestBaseUrl = onUpdateLlmSuggestBaseUrl,
        onUpdateLlmSuggestApiKey = onUpdateLlmSuggestApiKey,
        onUpdateLlmSuggestModel = onUpdateLlmSuggestModel,
        onSelectLlmPreset = onSelectLlmPreset,
        onCrossFillLlmFromVoice = onCrossFillLlmFromVoice,
        onTestLlmConnection = onTestLlmConnection,
        onToggleFlickUpEnabled = onToggleFlickUpEnabled,
        onToggleFlickDownUppercase = onToggleFlickDownUppercase,
        onToggleSmartDigitPunct = onToggleSmartDigitPunct,
        onUpdateT9PunctOrder = onUpdateT9PunctOrder,
        onSelectFancyTextStyle = onSelectFancyTextStyle,
        onToggleEnglishLetterMode = onToggleEnglishLetterMode,
        onToggleTwoRowCandidateMode = onToggleTwoRowCandidateMode,
        onUpdateToolbarOrder = onUpdateToolbarOrder,
        onUpdateHiddenToolbarTools = onUpdateHiddenToolbarTools,
        onSelectTranslateDirection = onSelectTranslateDirection,
        onAddQuickPhrase = onAddQuickPhrase,
        onUpdateQuickPhrase = onUpdateQuickPhrase,
        onToggleQuickPhrasePin = onToggleQuickPhrasePin,
        onRemoveQuickPhrase = onRemoveQuickPhrase,
        onResetQuickPhrases = onResetQuickPhrases,
        onAddShortcut = onAddShortcut,
        onRemoveShortcut = onRemoveShortcut,
        onUnblockWord = onUnblockWord,
        onRequestScreenshotPermission = onRequestScreenshotPermission,
        onToggleVoiceContinuous = onToggleVoiceContinuous,
        onUpdateBottomPaddingDp = onUpdateBottomPaddingDp,
        onToggleRespectNavBarInset = onToggleRespectNavBarInset,
        onUpdateKeyboardHeightPercent = onUpdateKeyboardHeightPercent,
        onUpdateKeyboardWidthPercent = onUpdateKeyboardWidthPercent,
        onUpdateKeyboardOffsetXDp = onUpdateKeyboardOffsetXDp,
        onResetKeyboardDimensions = onResetKeyboardDimensions,
        onSelectOneHandedMode = onSelectOneHandedMode,
        onSelectThemeMode = onSelectThemeMode,
        onToggleNumberRow = onToggleNumberRow,
        onToggleShuangpinHints = onToggleShuangpinHints,
        onSetHideJapanese = onSetHideJapanese,
        onToggleInlineComposing = onToggleInlineComposing,
        onToggleHaptic = onToggleHaptic,
        onToggleTypo = onToggleTypo,
        onRequestMicPermission = onRequestMicPermission,
        onSelectVoiceLanguageMode = onSelectVoiceLanguageMode,
        onToggleVoicePreferOnDevice = onToggleVoicePreferOnDevice,
        onOpenVoiceSystemSettings = onOpenVoiceSystemSettings,
        onSelectVoiceBackendMode = onSelectVoiceBackendMode,
        onSelectVoiceApiFormat = onSelectVoiceApiFormat,
        onUpdateVoiceApiBaseUrl = onUpdateVoiceApiBaseUrl,
        onUpdateVoiceApiKey = onUpdateVoiceApiKey,
        onUpdateVoiceApiModel = onUpdateVoiceApiModel,
        onUpdateVoiceApiPrompt = onUpdateVoiceApiPrompt,
        onSelectVoiceAsrPreset = onSelectVoiceAsrPreset,
        onCrossFillVoiceFromLlm = onCrossFillVoiceFromLlm,
        onTestVoiceApiConnection = onTestVoiceApiConnection,
        onImportExternalDict = onImportExternalDict,
        personalDictionaryMigration = personalDictionaryMigration,
        personalDictionaryBackup = personalDictionaryBackup,
        onClearExternalDict = onClearExternalDict,
        onClearUserDict = onClearUserDict,
        onImportGguf = onImportGguf,
        onDownloadGgufPreset = onDownloadGgufPreset,
        onDownloadGgufUrl = onDownloadGgufUrl,
        onCancelGgufDownload = onCancelGgufDownload,
        onSelectGgufModel = onSelectGgufModel,
        onDeleteGgufModel = onDeleteGgufModel,
        cs = cs,
        focusManager = focusManager,
        keyboardController = keyboardController,
        selectedCd = selectedCd,
        resetDimensionsCd = resetDimensionsCd,
        resetOrderCd = resetOrderCd,
        moveLeftCd = moveLeftCd,
        moveRightCd = moveRightCd,
        clearExternalDictCd = clearExternalDictCd,
        clearUserDictCd = clearUserDictCd,
        fuzzyRows = fuzzyRows,
        presetRows = presetRows,
        fancyRows = fancyRows,
        pinToolToTopFive = pinToolToTopFive,
        forceIdleHeaderEpochState = forceIdleHeaderEpochState,
        shortcutKeyDraftState = shortcutKeyDraftState,
        shortcutExpDraftState = shortcutExpDraftState,
        showClearExternalDictConfirmState = showClearExternalDictConfirmState,
        showClearUserDictConfirmState = showClearUserDictConfirmState,
        showResetQuickPhrasesConfirmState = showResetQuickPhrasesConfirmState
    )

    val allSections: List<SettingsSectionEntry> = buildList {
        addAll(screenScope.buildOnboardingAndSchemaSections())
        addAll(screenScope.buildAppearanceAndFeelSections())
        addAll(screenScope.buildCorrectionAndDictSections())
        addAll(screenScope.buildClipboardAndVoiceSections())
        val punctuation = first { it.id == "t9_punct" }
        for (group in KeyboardLayoutGroup.entries) {
            add(SettingsSectionEntry(
                id = group.sectionId,
                categories = setOf(SettingsCategoryTab.INPUT),
                titleRes = group.title,
                icon = NeximeIcons.Grid9,
                keywords = group.keywords
            ) {
                screenScope.KeyboardLayoutGroupContent(group) { punctuation.content() }
            })
        }
        add(SettingsSectionEntry(
            id = "about",
            categories = setOf(SettingsCategoryTab.ABOUT),
            titleRes = R.string.settings_category_about,
            icon = SettingsCategoryTab.ABOUT.navigationIcon,
            keywords = "千韵 千韻 版本 许可 授權 开源 來源 ライセンス version license sources github nexime"
        ) {
            SettingsAboutCard()
        })
    }

    val searchTokens = remember(searchQuery) {
        searchQuery
            .trim()
            .lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
    }
    val isSearching = searchTokens.isNotEmpty()

    val resources = LocalContext.current.resources
    val activeSection = settingsSectionForPage(allSections, activeCategory, activeSectionId)
    val page = SettingsPage(activeCategory, activeSection?.id)

    // Handle Intent Deep-Links (`EXTRA_TARGET_CATEGORY` & `EXTRA_TARGET_SECTION`) on startup & `onNewIntent`
    LaunchedEffect(deepLinkEpoch) {
        if (deepLinkEpoch > 0) {
            val (targetTab, targetSecId) = resolveDeepLinkTarget(deepLinkCategory, deepLinkSection)
            searchQuery = ""
            activeCategory = allSections.firstOrNull { it.id == targetSecId }
                ?.categories?.firstOrNull() ?: targetTab
            activeSectionId = targetSecId
            scrollResetEpoch++
        }
    }

    @Composable
    fun PreviewContent() {
        val previewLanguage = if (activeCategory == SettingsCategoryTab.INPUT ||
            activeSection?.id in setOf("dimensions_position", "toolbar_order")
        ) keyboardLayoutSelection.language
        else NeximeInputLanguage.CHINESE
        SettingsKeyboardPreview(
            state = NeximeUiState(
                schema = keyboardLayoutSelection.schema,
                inputLanguage = previewLanguage,
                englishMode = previewLanguage == NeximeInputLanguage.ENGLISH,
                themeMode = themeMode,
                colorPreset = colorPreset,
                showKeyBorders = showKeyBorders,
                showNumberRow = showNumberRow,
                showShuangpinHints = showShuangpinHints,
                inlineComposing = inlineComposing,
                twoRowCandidateMode = twoRowCandidateMode,
                flickUpEnabled = flickUpEnabled,
                englishLetterMode = englishLetterMode,
                fancyTextStyle = FancyTextStyle.fromId(fancyTextStyleId),
                t9IdlePunctuations = t9PunctOrder,
                keyboardHeightPercent = keyboardHeightPercent,
                keyboardWidthPercent = keyboardWidthPercent,
                keyboardOffsetXDp = keyboardOffsetXDp,
                bottomPaddingDp = bottomPaddingDp,
                oneHandedMode = oneHandedMode,
                floatingMode = floatingMode,
                toolbarOrder = toolbarOrder,
                hiddenToolbarTools = hiddenToolbarTools,
                respectNavBarInset = respectNavBarInset
            ),
            forceIdleHeaderEpoch = forceIdleHeaderEpoch
        )
    }

    fun openPage(page: SettingsCategoryTab, sectionId: String? = null) {
        focusManager.clearFocus()
        searchQuery = ""
        activeCategory = page
        activeSectionId = sectionId
        scrollResetEpoch++
    }

    fun goBack() {
        openPage(if (activeSection != null) activeCategory else SettingsCategoryTab.ALL)
    }

    val canGoBack = activeSection != null || activeCategory != SettingsCategoryTab.ALL
    BackHandler(enabled = canGoBack) {
        goBack()
    }

    @Composable
    fun SettingsCardsLazyList(destination: SettingsPage) {
        val lazyListState = rememberLazyListState()
        LaunchedEffect(scrollResetEpoch) {
            if (scrollResetEpoch > 0 && destination == page) lazyListState.requestScrollToItem(0)
        }
        val category = destination.category
        val section = settingsSectionForPage(allSections, category, destination.sectionId)
        val categorySections = allSections.filter { category in it.categories }
        val showCategoryCards = category in setOf(SettingsCategoryTab.SOUND_VIBRATION, SettingsCategoryTab.ADDONS, SettingsCategoryTab.ABOUT)
        val visibleSections = when {
            isSearching -> allSections.filter { matchesSettingsSearch(searchTokens, it, resources.getString(it.titleRes)) }
            section != null -> listOf(section)
            category == SettingsCategoryTab.ALL && (!imeEnabled || !imeDefault) -> allSections.filter { it.id == "onboarding_sandbox" }
            showCategoryCards -> categorySections
            else -> emptyList()
        }
        LazyColumn(
            state = lazyListState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!isSearching && section == null) {
                if (category == SettingsCategoryTab.ALL) {
                    item(key = "category_navigation") {
                        SettingsNavigationGroup {
                            SettingsCategoryTab.entries.filter { it != SettingsCategoryTab.ALL }.forEach { page ->
                                SettingsNavigationRow(page.navigationIcon, stringResource(page.labelRes)) { openPage(page) }
                            }
                        }
                    }
                } else if (!showCategoryCards) {
                    val t9Punctuation = categorySections.firstOrNull { it.id == "t9_punct" }
                    if (category == SettingsCategoryTab.INPUT) {
                        items(KeyboardLayoutGroup.entries, key = { it.sectionId }) { group ->
                            screenScope.KeyboardLayoutGroupContent(group) {
                                if (t9Punctuation != null) {
                                    SettingsNavigationRow(t9Punctuation.icon, stringResource(t9Punctuation.titleRes)) {
                                        openPage(category, t9Punctuation.id)
                                    }
                                }
                            }
                        }
                    }
                    for (group in category.subgroups()) {
                        val entries = group.sectionIds.mapNotNull { id -> categorySections.firstOrNull { it.id == id } }
                        if (entries.isNotEmpty()) {
                            item(key = entries.first().id + "_navigation") {
                                SettingsNavigationGroup(stringResource(group.labelRes)) {
                                    entries.forEach { entry ->
                                        SettingsNavigationRow(entry.icon, stringResource(entry.titleRes)) {
                                            openPage(category, entry.id)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (visibleSections.isEmpty() && isSearching) {
                item(key = "empty_search_state") {
                    Gm3SectionCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = NeximeIcons.Search,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(28.dp)
                            )
                            Text(
                                text = stringResource(R.string.settings_no_settings_matching_1_s, searchQuery.trim()),
                                color = cs.onSurface,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center
                            )
                            FilledTonalButton(
                                onClick = { searchQuery = "" },
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.CloseX,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(stringResource(R.string.settings_clear_search), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            } else {
                items(
                    items = visibleSections,
                    key = { it.id }
                ) { entry ->
                    entry.content()
                }
                item(key = "bottom_spacer") {
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }

    @Composable
    fun SettingsPageContent(modifier: Modifier = Modifier) {
        AnimatedContent(
            targetState = page,
            modifier = modifier,
            transitionSpec = {
                val direction = if (targetState.depth < initialState.depth) -1 else 1
                (fadeIn(tween(220)) + slideInHorizontally(tween(220)) { direction * it / 10 }) togetherWith
                    (fadeOut(tween(180)) + slideOutHorizontally(tween(220)) { -direction * it / 10 })
            },
            label = "settingsPage"
        ) { destination ->
            SettingsCardsLazyList(destination)
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
    ) {
        val isCompactLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            maxHeight < 480.dp
        val canShowPreview = activeCategory.hasKeyboardPreview && !isSearching
        val showPreview = canShowPreview && !isSystemImeOpen
        val useSideBySideSplit = isCompactLandscape && showPreview
        var searchExpanded by rememberSaveable { mutableStateOf(false) }

        Column(modifier = Modifier.fillMaxSize()) {
            // Clean calibox-style top header: quiet title + on-demand search & preview actions
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cs.background)
                    .padding(
                        start = 16.dp,
                        end = 16.dp,
                        top = if (isCompactLandscape) 6.dp else 12.dp,
                        bottom = if (isCompactLandscape) 6.dp else 8.dp
                    ),
                verticalArrangement = Arrangement.spacedBy(if (isCompactLandscape) 6.dp else 10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (canGoBack) {
                        IconButton(onClick = {
                            searchExpanded = false
                            goBack()
                        }) {
                            Icon(NeximeIcons.ArrowBack, contentDescription = stringResource(R.string.settings_back))
                        }
                    }
                    Text(
                        text = if (activeCategory == SettingsCategoryTab.ALL) stringResource(R.string.settings_brand)
                        else stringResource(activeCategory.labelRes),
                        color = cs.onBackground,
                        fontSize = if (isCompactLandscape || activeCategory != SettingsCategoryTab.ALL) 18.sp else 22.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = if (isCompactLandscape) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (isCompactLandscape && searchExpanded) Modifier else Modifier.weight(1f)
                    )

                    if (isCompactLandscape && searchExpanded) {
                        CompactSettingsSearchBar(
                            query = searchQuery,
                            onQueryChange = { searchQuery = it },
                            onSearchDone = { focusManager.clearFocus() },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    if (canShowPreview && isSystemImeOpen) Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(cs.secondaryContainer)
                            .clickable {
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                            }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = NeximeIcons.KeyboardHide,
                            contentDescription = null,
                            tint = cs.onSecondaryContainer,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = stringResource(R.string.settings_live_ime),
                            color = cs.onSecondaryContainer,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(
                                if (searchExpanded || searchQuery.isNotEmpty()) cs.primaryContainer
                                else cs.surfaceVariant.copy(alpha = 0.75f)
                            )
                            .clickable {
                                if (searchExpanded && searchQuery.isNotEmpty()) {
                                    searchQuery = ""
                                } else {
                                    searchExpanded = !searchExpanded
                                    if (!searchExpanded) {
                                        searchQuery = ""
                                        focusManager.clearFocus()
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (searchExpanded) NeximeIcons.CloseX else NeximeIcons.Search,
                            contentDescription = stringResource(R.string.settings_search_settings),
                            tint = if (searchExpanded || searchQuery.isNotEmpty()) cs.onPrimaryContainer else cs.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                if (!isCompactLandscape) {
                    AnimatedVisibility(
                        visible = searchExpanded || searchQuery.isNotEmpty(),
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        CompactSettingsSearchBar(
                            query = searchQuery,
                            onQueryChange = { searchQuery = it },
                            onSearchDone = { focusManager.clearFocus() },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                if (showPreview && !useSideBySideSplit) {
                    PreviewContent()
                }
            }

            if (useSideBySideSplit) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                ) {
                    Column(
                        modifier = Modifier
                            .weight(0.42f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PreviewContent()
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(cs.outlineVariant.copy(alpha = 0.35f))
                    )
                    SettingsPageContent(modifier = Modifier.weight(0.58f).fillMaxHeight())
                }
            } else {
                SettingsPageContent(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                )
            }
        }
    }
}

@Composable
private fun SettingsAboutCard() {
    val links = LocalUriHandler.current
    Gm3SectionCard(title = stringResource(R.string.app_name), icon = SettingsCategoryTab.ABOUT.navigationIcon) {
        Text(stringResource(R.string.settings_about_version, BuildConfig.VERSION_NAME))
        TextButton(onClick = { runCatching { links.openUri("https://github.com/jadrens/nexime") } }) {
            Text(stringResource(R.string.settings_about_project))
        }
        TextButton(onClick = { runCatching { links.openUri("https://github.com/jadrens/nexime/blob/main/LICENSE") } }) {
            Text(stringResource(R.string.settings_about_license))
        }
        TextButton(onClick = { runCatching { links.openUri("https://github.com/jadrens/nexime/blob/main/android/app/src/main/assets/dict/SOURCES.md") } }) {
            Text(stringResource(R.string.settings_about_sources))
        }
    }
}

@Composable
private fun SettingsNavigationGroup(
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Column {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = cs.primary,
                modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 4.dp)
                    .semantics { heading() }
            )
        }
        content()
        HorizontalDivider(color = cs.outlineVariant)
    }
}

@Composable
private fun SettingsNavigationRow(icon: ImageVector, title: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(19.dp)
            )
        }
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Icon(
            NeximeIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
internal fun CompactSettingsSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearchDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    OutlinedTextField(
        value = query,
        onValueChange = { if (it.length <= 80) onQueryChange(it) },
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        placeholder = {
            Text(
                text = stringResource(R.string.settings_search_settings),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        leadingIcon = {
            Icon(
                imageVector = NeximeIcons.Search,
                contentDescription = stringResource(R.string.settings_search_settings),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(17.dp)
            )
        },
        trailingIcon = if (query.isNotEmpty()) {
            {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable { onQueryChange("") },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = NeximeIcons.CloseX,
                        contentDescription = stringResource(R.string.settings_clear_search_2),
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
        } else {
            null
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Search
        ),
        keyboardActions = KeyboardActions(
            onSearch = { onSearchDone() }
        ),
        singleLine = true
    )
}
