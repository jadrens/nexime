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
 * Formats Shuangpin finals / Wubi 86 root hints for miniature keycaps WITHOUT `.take(3)` truncation
 * so compound finals like `"iang/uang"` and `"iong/ong"` are never corrupted into `"ian"` / `"ion"`.
 */
internal fun formatCompactKeycapHint(raw: String): String {
    val clean = raw.trim()
    if (clean.length <= 5) return clean
    return when (clean) {
        "zh·ui/ü" -> "zh·ui"
        "zh·ou" -> "zh·ou"
        "ch·uo" -> "ch·uo"
        "sh·u" -> "sh"
        "ch·i" -> "ch"
        else -> clean.replace(" ", "")
    }
}

/**
 * 100% Real-Time Live Miniature Keyboard Preview reflecting ALL visual, toolbar & layout settings:
 * - Authentic 9-key Row 2 (`A..L`) + Row 3 left `;`/`ing` key when composing in semicolon-ing Shuangpin schemas
 * - `showShuangpinHints` honored for both Shuangpin finals AND Wubi 86 roots without `.take(3)` corruption
 * - Authentic 1:1 `NeximeT9Layer` layout (Left syllable/punct rail + 3x3 T9 pad + 5-key bottom row `!?# | 123 | 中/En | 九键 | 26键` + 3-key right rail `⌫ | 重输/， | ↵`)
 * - Toggleable `"拼写态"` vs `"空闲顶栏"` header showing live top-5 `toolbarOrder` tools
 * - Row 2 & Row 3 secondary symbol hints (`flickUpEnabled`) + bottom gesture bar indicator (`respectNavBarInset`)
 */
@Composable
internal fun MiniatureKeyboardPreview(
    selectedSchema: String,
    themeMode: String,
    colorPreset: String,
    showKeyBorders: Boolean,
    showNumberRow: Boolean,
    showShuangpinHints: Boolean,
    inlineComposing: Boolean,
    twoRowCandidateMode: Boolean,
    flickUpEnabled: Boolean,
    englishLetterMode: Boolean,
    fancyTextStyleId: String,
    t9PunctOrder: List<String>,
    keyboardHeightPercent: Int,
    keyboardWidthPercent: Int,
    keyboardOffsetXDp: Int,
    bottomPaddingDp: Int,
    oneHandedMode: String,
    floatingMode: Boolean,
    toolbarOrder: List<String> = DEFAULT_NEXIME_TOOLBAR_ORDER,
    respectNavBarInset: Boolean = true,
    forceIdleHeaderEpoch: Int = 0
) {
    val palette = rememberNeximeColorPalette(
        themeMode = themeMode,
        colorPreset = colorPreset,
        showKeyBorders = showKeyBorders
    )
    val schema = remember(selectedSchema) { ShuangpinDecoder.getSchema(selectedSchema) }
    val isT9 = schema.type == SchemaType.T9
    val rowHeight = (17.5f * (keyboardHeightPercent.coerceIn(75, 130) / 100f)).coerceIn(13.5f, 23f).dp
    val keyBg = if (palette.showKeyBorders) palette.letterKeyBg else Color.Transparent
    val modBg = if (palette.showKeyBorders) palette.modifierKeyBg else Color.Transparent
    val outerShape = RoundedCornerShape(if (floatingMode) 16.dp else 12.dp)
    val chinPreviewDp = (bottomPaddingDp.coerceIn(0, 96) * 0.16f).dp
    val widthFrac = when {
        floatingMode -> 0.84f
        oneHandedMode == "left" || oneHandedMode == "right" -> 0.82f
        else -> (keyboardWidthPercent.coerceIn(72, 100) / 100f)
    }

    var showIdleToolbarPreview by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(forceIdleHeaderEpoch) {
        if (forceIdleHeaderEpoch > 0) {
            showIdleToolbarPreview = true
        }
    }

    val topFiveTools = remember(toolbarOrder) {
        resolveVisibleToolbarSlots(toolbarOrder, maxCount = 5)
    }
    val row1 = remember { listOf('Q', 'W', 'E', 'R', 'T', 'Y', 'U', 'I', 'O', 'P') }
    val row2 = remember { listOf('A', 'S', 'D', 'F', 'G', 'H', 'J', 'K', 'L') }
    val row3 = remember { listOf('Z', 'X', 'C', 'V', 'B', 'N', 'M') }
    val digits = remember { listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0") }
    val row2SecZh = remember { listOf("@", "#", "$", "_", "&", "-", "+", "（", "）") }
    val row3SecZh = remember { listOf("、", "\"", ".", "：", "；", "！", "？") }
    val showComposingPreview = !showIdleToolbarPreview
    val englishDirectLetterMode = englishLetterMode
    val previewEnglishMode = false
    val t9Grid = remember(showComposingPreview) {
        listOf(
            listOf("1" to if (showComposingPreview) "分词" else "，/.", "2" to "abc", "3" to "def"),
            listOf("4" to "ghi", "5" to "jkl", "6" to "mno"),
            listOf("7" to "pqrs", "8" to "tuv", "9" to "wxyz")
        )
    }
    val t9IdlePuncts = remember(t9PunctOrder) {
        (t9PunctOrder + DEFAULT_T9_IDLE_PUNCTUATIONS).distinct().take(4)
    }
    val fancyActive = FancyTextStyle.fromId(fancyTextStyleId) != FancyTextStyle.OFF

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (floatingMode) "实时预览 · 悬浮窗" else "实时预览 · ${schema.name}",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f))
                    .border(
                        width = 0.7.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(50)
                    )
                    .clickable { showIdleToolbarPreview = !showIdleToolbarPreview }
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = if (showIdleToolbarPreview) "预览: 空闲顶栏 ⇄" else "预览: 拼写态 ⇄",
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }

        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = when {
                !floatingMode && oneHandedMode == "left" -> Alignment.CenterStart
                !floatingMode && oneHandedMode == "right" -> Alignment.CenterEnd
                else -> Alignment.Center
            }
        ) {
            val maxShiftDp = if (maxWidth != Dp.Infinity && maxWidth > 0.dp && !floatingMode && oneHandedMode == "off") {
                ((maxWidth * (1f - widthFrac)) / 2f).coerceAtLeast(0.dp)
            } else {
                0.dp
            }
            val previewOffsetX = (keyboardOffsetXDp * 0.45f).dp.coerceIn(-maxShiftDp, maxShiftDp)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                if (!floatingMode && oneHandedMode == "right") {
                    Box(
                        modifier = Modifier
                            .weight(0.18f)
                            .height(48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.ExpandFull,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }

                Box(
                    modifier = if (!floatingMode && (oneHandedMode == "left" || oneHandedMode == "right")) {
                        Modifier.weight(0.82f)
                    } else {
                        Modifier
                            .fillMaxWidth(widthFrac)
                            .offset(x = previewOffsetX)
                    }
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(outerShape)
                            .background(palette.keyboardBg)
                            .border(1.dp, palette.divider.copy(alpha = 0.65f), outerShape)
                            .padding(horizontal = 5.dp, vertical = 5.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        if (showIdleToolbarPreview) {
                            // Authentic Idle Toolbar Preview showing live top-5 `toolbarOrder`
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(16.dp)
                                    .padding(horizontal = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(14.dp)
                                        .clip(CircleShape)
                                        .background(palette.pillKeyBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.AppsGrid,
                                        contentDescription = null,
                                        tint = palette.pillKeyContent,
                                        modifier = Modifier.size(8.5.dp)
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(palette.pillKeyBg)
                                        .padding(horizontal = 4.5.dp, vertical = 1.dp)
                                ) {
                                    Text(
                                        text = schema.shortName,
                                        color = palette.pillKeyContent,
                                        fontSize = 7.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                                Row(
                                    modifier = Modifier.weight(1f),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    topFiveTools.forEach { toolId ->
                                        val (toolTitle, toolIcon) = toolbarToolMeta(toolId)
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(1.5.dp)
                                        ) {
                                            Icon(
                                                imageVector = toolIcon,
                                                contentDescription = toolTitle,
                                                tint = palette.headerIcon,
                                                modifier = Modifier.size(9.5.dp)
                                            )
                                            Text(
                                                text = toolTitle.take(2),
                                                color = palette.keyHintLabel,
                                                fontSize = 6.2.sp,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }
                                Icon(
                                    imageVector = NeximeIcons.Mic,
                                    contentDescription = null,
                                    tint = palette.headerIcon,
                                    modifier = Modifier.size(10.dp)
                                )
                            }
                        } else {
                            // Composing state: Top preedit strip when inlineComposing is OFF
                            if (!inlineComposing) {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(palette.composingPopupBg)
                                        .padding(horizontal = 5.dp, vertical = 1.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "ni'hao",
                                        color = palette.keyLabel,
                                        fontSize = 7.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1
                                    )
                                }
                            }

                            // Header strip (1-row standard OR 2-row async Cloud/AI mode)
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(14.dp)
                                        .padding(horizontal = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(50))
                                                .background(palette.pillKeyBg)
                                                .padding(horizontal = 5.dp, vertical = 1.dp)
                                        ) {
                                            Text(
                                                text = schema.shortName,
                                                color = palette.pillKeyContent,
                                                fontSize = 7.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1
                                            )
                                        }
                                        if (englishLetterMode) {
                                            Text(
                                                text = "字母",
                                                color = palette.candidateHighlightText,
                                                fontSize = 7.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                        if (fancyActive) {
                                            Text(
                                                text = "花漾",
                                                color = palette.candidateHighlightText,
                                                fontSize = 7.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                        Text(
                                            text = "你好  世界",
                                            color = palette.candidateHighlightText,
                                            fontSize = 8.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1
                                        )
                                    }
                                    Icon(
                                        imageVector = NeximeIcons.Mic,
                                        contentDescription = null,
                                        tint = palette.headerIcon,
                                        modifier = Modifier.size(10.dp)
                                    )
                                }

                                if (twoRowCandidateMode) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(13.dp)
                                            .padding(horizontal = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(palette.modifierKeyBg)
                                                .padding(horizontal = 4.dp)
                                        ) {
                                            Text(
                                                text = "云/AI",
                                                color = palette.keyHintLabel,
                                                fontSize = 6.5.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                        Text(
                                            text = "AI 左炔诺孕酮雌醚片",
                                            color = palette.candidateText,
                                            fontSize = 7.5.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }

                        if (showNumberRow && !isT9) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height((rowHeight * 0.76f).coerceAtLeast(12.dp)),
                                horizontalArrangement = Arrangement.spacedBy(2.5.dp)
                            ) {
                                digits.forEach { d ->
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(keyBg),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(text = d, color = palette.keyLabel, fontSize = 8.sp, maxLines = 1)
                                    }
                                }
                            }
                        }

                        if (isT9) {
                            // Authentic 1:1 NeximeT9Layer Layout:
                            // Left+Center Column (5.00f): Upper Row (0.762f: Left Rail 0.95f + 3x3 Pad 4.05f) + Bottom Row (0.238f: !?# | 123 | 中/En | 九键 | 26键)
                            // Right Action Rail (1.05f): ⌫ (0.254f) | 重输/， (0.254f) | ↵ (0.492f)
                            val t9CellHeight = (rowHeight * 0.98f).coerceAtLeast(14.dp)
                            val t9TotalHeight = t9CellHeight * 4 + 7.5.dp
                            val t9RailSlots = if (showComposingPreview) {
                                listOf("ni", "mi", "li", "")
                            } else {
                                t9IdlePuncts.take(4)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(t9TotalHeight),
                                horizontalArrangement = Arrangement.spacedBy(2.5.dp)
                            ) {
                                // Left + Center Column (5.00f)
                                Column(
                                    modifier = Modifier
                                        .weight(5.00f)
                                        .fillMaxHeight(),
                                    verticalArrangement = Arrangement.spacedBy(2.5.dp)
                                ) {
                                    // Upper Row (0.762f): Left Syllable/Punctuation Rail (0.95f) + 3x3 T9 Pad (4.05f)
                                    Row(
                                        modifier = Modifier
                                            .weight(0.762f)
                                            .fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(2.5.dp)
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .weight(0.95f)
                                                .fillMaxHeight()
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(
                                                    if (palette.showKeyBorders) palette.modifierKeyBg
                                                    else palette.modifierKeyBg.copy(alpha = 0.55f)
                                                )
                                        ) {
                                            t9RailSlots.forEachIndexed { idx, item ->
                                                val isActiveSyllable = showComposingPreview && idx == 0
                                                Box(
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .fillMaxWidth()
                                                        .background(
                                                            if (isActiveSyllable) {
                                                                palette.modifierActiveBg.copy(alpha = 0.22f)
                                                            } else {
                                                                Color.Transparent
                                                            }
                                                        ),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    if (item.isNotEmpty()) {
                                                        Text(
                                                            text = item,
                                                            color = if (isActiveSyllable) {
                                                                palette.candidateHighlightText
                                                            } else {
                                                                palette.keyLabel
                                                            },
                                                            fontSize = if (showComposingPreview) 6.8.sp else 7.6.sp,
                                                            fontWeight = if (isActiveSyllable) {
                                                                FontWeight.SemiBold
                                                            } else {
                                                                FontWeight.Normal
                                                            },
                                                            maxLines = 1
                                                        )
                                                        if (idx < t9RailSlots.lastIndex && t9RailSlots[idx + 1].isNotEmpty()) {
                                                            Box(
                                                                modifier = Modifier
                                                                    .align(Alignment.BottomCenter)
                                                                    .fillMaxWidth(0.7f)
                                                                    .height(0.5.dp)
                                                                    .background(palette.divider.copy(alpha = 0.5f))
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }

                                        Column(
                                            modifier = Modifier
                                                .weight(4.05f)
                                                .fillMaxHeight(),
                                            verticalArrangement = Arrangement.spacedBy(2.5.dp)
                                        ) {
                                            t9Grid.forEach { r ->
                                                Row(
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.spacedBy(2.5.dp)
                                                ) {
                                                    r.forEach { (num, sub) ->
                                                        Box(
                                                            modifier = Modifier
                                                                .weight(1f)
                                                                .fillMaxHeight()
                                                                .clip(RoundedCornerShape(4.dp))
                                                                .background(keyBg),
                                                            contentAlignment = Alignment.Center
                                                        ) {
                                                            Text(
                                                                text = num,
                                                                color = palette.keyHintLabel,
                                                                fontSize = 4.8.sp,
                                                                maxLines = 1,
                                                                modifier = Modifier
                                                                    .align(Alignment.TopEnd)
                                                                    .padding(end = 2.dp, top = 0.5.dp)
                                                            )
                                                            Text(
                                                                text = sub,
                                                                color = palette.keyLabel,
                                                                fontSize = 6.9.sp,
                                                                fontWeight = FontWeight.Medium,
                                                                maxLines = 1,
                                                                softWrap = false,
                                                                modifier = Modifier
                                                                    .align(Alignment.BottomCenter)
                                                                    .padding(bottom = 1.dp)
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    // Bottom Row (0.238f): !?# | 123 | 中/En | Spacebar | 26键
                                    Row(
                                        modifier = Modifier
                                            .weight(0.238f)
                                            .fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(2.5.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .weight(0.95f)
                                                .fillMaxHeight()
                                                .clip(RoundedCornerShape(50))
                                                .background(palette.pillKeyBg),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "!?#",
                                                color = palette.pillKeyContent,
                                                fontSize = 6.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .weight(0.90f)
                                                .fillMaxHeight()
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(modBg),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "123",
                                                color = palette.keyLabel,
                                                fontSize = 6.5.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .weight(0.90f)
                                                .fillMaxHeight()
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(modBg),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = if (englishDirectLetterMode && previewEnglishMode) "En" else "中/En",
                                                color = palette.keyLabel,
                                                fontSize = 6.3.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                        val spaceLabel = if (showComposingPreview) "" else "九键"
                                        Box(
                                            modifier = Modifier
                                                .weight(1.45f)
                                                .fillMaxHeight()
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(
                                                    if (palette.showKeyBorders) palette.letterKeyBg
                                                    else palette.modifierKeyBg.copy(alpha = 0.55f)
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (spaceLabel.isNotEmpty()) {
                                                Text(
                                                    text = spaceLabel,
                                                    color = palette.keyHintLabel,
                                                    fontSize = 6.8.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            }
                                        }
                                        Box(
                                            modifier = Modifier
                                                .weight(0.80f)
                                                .fillMaxHeight()
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(modBg),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "26键",
                                                color = palette.keyLabel,
                                                fontSize = 6.3.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }

                                // Right Action Rail (1.05f): ⌫ (0.254f) | 重输/， (0.254f) | ↵ (0.492f)
                                Column(
                                    modifier = Modifier
                                        .weight(1.05f)
                                        .fillMaxHeight(),
                                    verticalArrangement = Arrangement.spacedBy(2.5.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .weight(0.254f)
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(modBg),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = NeximeIcons.Backspace,
                                            contentDescription = null,
                                            tint = palette.keyLabel,
                                            modifier = Modifier.size(9.dp)
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(0.254f)
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(modBg),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = if (showComposingPreview) "重输" else "，",
                                            color = palette.keyLabel,
                                            fontSize = if (showComposingPreview) 6.8.sp else 8.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(0.492f)
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(palette.actionKeyBg),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = NeximeIcons.KeyboardReturn,
                                            contentDescription = null,
                                            tint = palette.actionKeyContent,
                                            modifier = Modifier.size(10.dp)
                                        )
                                    }
                                }
                            }
                        } else {
                            // Row 1 (10 keys Q..P; honors showShuangpinHints for both Shuangpin & Wubi 86)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(rowHeight),
                                horizontalArrangement = Arrangement.spacedBy(2.5.dp)
                            ) {
                                row1.forEachIndexed { idx, ch ->
                                    val spHint = (if (showShuangpinHints) {
                                        ShuangpinDecoder.keycapHint(ch, selectedSchema)
                                    } else {
                                        null
                                    }) ?: if (flickUpEnabled && !showNumberRow) digits[idx] else null
                                    PreviewKeyCap(ch.toString(), spHint, keyBg, palette)
                                }
                            }

                            // Row 2 (ALWAYS 9 letter keys A..L matching NeximePrimeLayer!)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(rowHeight)
                                    .padding(horizontal = 7.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.5.dp)
                            ) {
                                row2.forEachIndexed { idx, ch ->
                                    val spHint = (if (showShuangpinHints) {
                                        ShuangpinDecoder.keycapHint(ch, selectedSchema)
                                    } else {
                                        null
                                    }) ?: if (flickUpEnabled) row2SecZh[idx] else null
                                    PreviewKeyCap(ch.toString(), spHint, keyBg, palette)
                                }
                            }

                            // Row 3 (Left Shift or `;`/`ing` key + 7 keys Z..M + Backspace)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(rowHeight),
                                horizontalArrangement = Arrangement.spacedBy(2.5.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1.35f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(modBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (!showIdleToolbarPreview && schema.usesSemicolon) {
                                        if (showShuangpinHints) {
                                            Text(
                                                text = "ing",
                                                color = palette.keyHintLabel,
                                                fontSize = 4.8.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .padding(end = 2.dp)
                                            )
                                        }
                                        Text(
                                            text = ";",
                                            color = palette.keyLabel,
                                            fontSize = 8.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1
                                        )
                                    } else if (!showIdleToolbarPreview && schema.type != SchemaType.WUBI) {
                                        Text(
                                            text = "'",
                                            color = palette.keyLabel,
                                            fontSize = 8.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1
                                        )
                                    } else {
                                        if (schema.usesSemicolon && showShuangpinHints) {
                                            Text(
                                                text = ";ing",
                                                color = palette.keyHintLabel,
                                                fontSize = 4.5.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .padding(end = 1.5.dp)
                                            )
                                        }
                                        Icon(
                                            imageVector = NeximeIcons.ShiftOutline,
                                            contentDescription = null,
                                            tint = palette.keyLabel,
                                            modifier = Modifier.size(9.5.dp)
                                        )
                                    }
                                }
                                row3.forEachIndexed { idx, ch ->
                                    val spHint = (if (showShuangpinHints) {
                                        ShuangpinDecoder.keycapHint(ch, selectedSchema)
                                    } else {
                                        null
                                    }) ?: if (flickUpEnabled) row3SecZh[idx] else null
                                    PreviewKeyCap(ch.toString(), spHint, keyBg, palette)
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1.35f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(modBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.Backspace,
                                        contentDescription = null,
                                        tint = palette.keyLabel,
                                        modifier = Modifier.size(9.5.dp)
                                    )
                                }
                            }

                            // Row 4 (26-Key Space + Action key)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(rowHeight),
                                horizontalArrangement = Arrangement.spacedBy(2.5.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1.35f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(50))
                                        .background(palette.pillKeyBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "123",
                                        color = palette.pillKeyContent,
                                        fontSize = 7.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(4.5f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(
                                            if (palette.showKeyBorders) palette.letterKeyBg
                                            else palette.modifierKeyBg.copy(alpha = 0.55f)
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "${schema.name} · Nexime",
                                        color = palette.keyHintLabel,
                                        fontSize = 7.5.sp,
                                        maxLines = 1
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1.55f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(50))
                                        .background(palette.actionKeyBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.EnterReturn,
                                        contentDescription = null,
                                        tint = palette.actionKeyContent,
                                        modifier = Modifier.size(10.5.dp)
                                    )
                                }
                            }
                        }

                        // Live bottom chin padding preview
                        if (!floatingMode && chinPreviewDp > 0.5.dp) {
                            Spacer(modifier = Modifier.height(chinPreviewDp))
                        }

                        // Subtle bottom gesture navigation bar indicator when respectNavBarInset is ON
                        if (!floatingMode && respectNavBarInset) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(44.dp)
                                        .height(2.2.dp)
                                        .clip(CircleShape)
                                        .background(palette.headerIcon.copy(alpha = 0.42f))
                                )
                            }
                        }

                        if (floatingMode) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 1.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(26.dp)
                                        .height(3.dp)
                                        .clip(CircleShape)
                                        .background(palette.headerIcon.copy(alpha = 0.5f))
                                )
                            }
                        }
                    }
                }

                if (!floatingMode && oneHandedMode == "left") {
                    Box(
                        modifier = Modifier
                            .weight(0.18f)
                            .height(48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = NeximeIcons.ExpandFull,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun androidx.compose.foundation.layout.RowScope.PreviewKeyCap(
    label: String,
    hint: String?,
    keyBg: Color,
    palette: NeximeColorPalette
) {
    val compactHint = remember(hint) {
        hint?.takeIf { it.isNotEmpty() }?.let(::formatCompactKeycapHint)
    }
    val isWideHint = compactHint != null && compactHint.length > 5
    Box(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .clip(RoundedCornerShape(4.dp))
            .background(keyBg),
        contentAlignment = Alignment.Center
    ) {
        if (!compactHint.isNullOrEmpty()) {
            Text(
                text = compactHint,
                color = palette.keyHintLabel,
                fontSize = when {
                    compactHint.length > 7 -> 4.2.sp
                    compactHint.length > 4 -> 4.7.sp
                    else -> 5.3.sp
                },
                letterSpacing = if (isWideHint) (-0.2).sp else 0.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
                modifier = if (isWideHint) {
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 0.5.dp)
                } else {
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(end = 1.2.dp, top = 0.5.dp)
                }
            )
        }
        Text(
            text = label,
            color = palette.keyLabel,
            fontSize = if (isWideHint) 7.8.sp else 8.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = if (!compactHint.isNullOrEmpty()) {
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 0.5.dp)
            } else {
                Modifier
            }
        )
    }
}
