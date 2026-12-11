package dev.nexime.ime

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.lerp
import java.util.Locale
import androidx.annotation.StringRes

/**
 * Curated Material 3 theme presets for NexIME.
 */
enum class NeximeColorPreset(val id: String, @StringRes val labelRes: Int) {
    DYNAMIC("dynamic", R.string.settings_dynamic_color),
    DEFAULT_BLUE("default_blue", R.string.settings_default_blue),
    AMOLED_BLACK("amoled_black", R.string.settings_amoled_black),
    SAGE("sage", R.string.settings_sage_green),
    ROSE("rose", R.string.settings_twilight_rose),
    SAND("sand", R.string.settings_warm_sand),
    SLATE("slate", R.string.settings_slate_gray);

    companion object {
        fun fromId(id: String?): NeximeColorPreset {
            val normalized = id?.trim()?.lowercase(Locale.ROOT)
            return entries.firstOrNull { it.id == normalized } ?: DYNAMIC
        }
    }
}

/**
 * NexIME Material 3 color token palette (`theme_package_metadata_material3_{light,dark}_base`
 * + Android 12+ Dynamic Monet `dynamicDarkColorScheme` / `dynamicLightColorScheme` + curated M3 presets).
 */
@Immutable
data class NeximeColorPalette(
    val isDark: Boolean,
    val keyboardBg: Color,
    val headerBg: Color,
    val composingPopupBg: Color,
    val letterKeyBg: Color,
    val letterKeyPressedBg: Color,
    val keyShadow: Color,
    val modifierKeyBg: Color,
    val modifierKeyPressedBg: Color,
    val modifierActiveBg: Color,
    val modifierActiveContent: Color,
    val pillKeyBg: Color,
    val pillKeyPressedBg: Color,
    val pillKeyContent: Color,
    val actionKeyBg: Color,
    val actionKeyPressedBg: Color,
    val actionKeyContent: Color,
    val keyLabel: Color,
    val keyHintLabel: Color,
    val headerIcon: Color,
    val candidateText: Color,
    val candidateHighlightText: Color,
    val candidatePressedBg: Color,
    val divider: Color,
    val popupBg: Color,
    val popupText: Color,
    val popupSelectedBg: Color,
    val popupSelectedText: Color,
    val showKeyBorders: Boolean = true,
    val isIncognito: Boolean = false,
    val incognitoBannerBg: Color = Color(0xFF262C38),
    val incognitoBannerContent: Color = Color(0xFFDCE3F0)
) {
    val readableKeyHint: Color
        get() = if (isDark) lerp(keyHintLabel, keyLabel, 0.50f) else keyHintLabel
}

typealias NeximePalette = NeximeColorPalette

val StaticNeximeDarkPalette = NeximeColorPalette(
    isDark = true,
    keyboardBg = Color(0xFF1E1F20),
    headerBg = Color(0xFF1E1F20),
    composingPopupBg = Color(0xFF282A2C),
    letterKeyBg = Color(0xFF37393B),
    letterKeyPressedBg = Color(0xFF4B4E51),
    keyShadow = Color(0x52000000),
    modifierKeyBg = Color(0xFF2B2D30),
    modifierKeyPressedBg = Color(0xFF575A59),
    modifierActiveBg = Color(0xFFA8C7FA),
    modifierActiveContent = Color(0xFF062E6F),
    pillKeyBg = Color(0xFF444746),
    pillKeyPressedBg = Color(0xFF575A59),
    pillKeyContent = Color(0xFFE3E3E3),
    actionKeyBg = Color(0xFFA8C7FA),
    actionKeyPressedBg = Color(0xFFD3E3FD),
    actionKeyContent = Color(0xFF062E6F),
    keyLabel = Color(0xFFE3E3E3),
    keyHintLabel = Color(0xFF8E918F),
    headerIcon = Color(0xFFC4C7C5),
    candidateText = Color(0xFFE3E3E3),
    candidateHighlightText = Color(0xFFA8C7FA),
    candidatePressedBg = Color(0x14E3E3E3),
    divider = Color(0xFF444746),
    popupBg = Color(0xFF37393B),
    popupText = Color(0xFFE3E3E3),
    popupSelectedBg = Color(0xFFA8C7FA),
    popupSelectedText = Color(0xFF062E6F),
    incognitoBannerBg = Color(0xFF262C38),
    incognitoBannerContent = Color(0xFFDCE3F0)
)

val StaticNeximeLightPalette = NeximeColorPalette(
    isDark = false,
    keyboardBg = Color(0xFFF0F4F9),
    headerBg = Color(0xFFF0F4F9),
    composingPopupBg = Color(0xFFFFFFFF),
    letterKeyBg = Color(0xFFFFFFFF),
    letterKeyPressedBg = Color(0xFFDDE3EA),
    keyShadow = Color(0x24000000),
    modifierKeyBg = Color(0xFFE1E3E1),
    modifierKeyPressedBg = Color(0xFFC7C9C7),
    modifierActiveBg = Color(0xFF0B57D0),
    modifierActiveContent = Color(0xFFFFFFFF),
    pillKeyBg = Color(0xFFE1E3E1),
    pillKeyPressedBg = Color(0xFFC7C9C7),
    pillKeyContent = Color(0xFF1F1F1F),
    actionKeyBg = Color(0xFF0B57D0),
    actionKeyPressedBg = Color(0xFF0842A0),
    actionKeyContent = Color(0xFFFFFFFF),
    keyLabel = Color(0xFF1F1F1F),
    keyHintLabel = Color(0xFF747775),
    headerIcon = Color(0xFF444746),
    candidateText = Color(0xFF1F1F1F),
    candidateHighlightText = Color(0xFF0B57D0),
    candidatePressedBg = Color(0x141F1F1F),
    divider = Color(0xFFC4C7C5),
    popupBg = Color(0xFFFFFFFF),
    popupText = Color(0xFF1F1F1F),
    popupSelectedBg = Color(0xFF0B57D0),
    popupSelectedText = Color(0xFFFFFFFF),
    incognitoBannerBg = Color(0xFF262C38),
    incognitoBannerContent = Color(0xFFDCE3F0)
)

val StaticNeximeAmoledDarkPalette = NeximeColorPalette(
    isDark = true,
    keyboardBg = Color(0xFF000000),
    headerBg = Color(0xFF000000),
    composingPopupBg = Color(0xFF121316),
    letterKeyBg = Color(0xFF1C1E22),
    letterKeyPressedBg = Color(0xFF30333A),
    keyShadow = Color(0x66000000),
    modifierKeyBg = Color(0xFF121417),
    modifierKeyPressedBg = Color(0xFF282B31),
    modifierActiveBg = Color(0xFFA8C7FA),
    modifierActiveContent = Color(0xFF062E6F),
    pillKeyBg = Color(0xFF24272D),
    pillKeyPressedBg = Color(0xFF353942),
    pillKeyContent = Color(0xFFE8EAED),
    actionKeyBg = Color(0xFFA8C7FA),
    actionKeyPressedBg = Color(0xFFD3E3FD),
    actionKeyContent = Color(0xFF062E6F),
    keyLabel = Color(0xFFE8EAED),
    keyHintLabel = Color(0xFF8E9299),
    headerIcon = Color(0xFFC4C7CE),
    candidateText = Color(0xFFE8EAED),
    candidateHighlightText = Color(0xFFA8C7FA),
    candidatePressedBg = Color(0x18FFFFFF),
    divider = Color(0xFF2A2D33),
    popupBg = Color(0xFF1E2025),
    popupText = Color(0xFFE8EAED),
    popupSelectedBg = Color(0xFFA8C7FA),
    popupSelectedText = Color(0xFF062E6F)
)

val StaticNeximeAmoledLightPalette = NeximeColorPalette(
    isDark = false,
    keyboardBg = Color(0xFFF3F4F6),
    headerBg = Color(0xFFF3F4F6),
    composingPopupBg = Color(0xFFFFFFFF),
    letterKeyBg = Color(0xFFFFFFFF),
    letterKeyPressedBg = Color(0xFFDFE2E7),
    keyShadow = Color(0x26000000),
    modifierKeyBg = Color(0xFFE2E4E8),
    modifierKeyPressedBg = Color(0xFFCBD0D6),
    modifierActiveBg = Color(0xFF1A1C1E),
    modifierActiveContent = Color(0xFFFFFFFF),
    pillKeyBg = Color(0xFFE2E4E8),
    pillKeyPressedBg = Color(0xFFCBD0D6),
    pillKeyContent = Color(0xFF1A1C1E),
    actionKeyBg = Color(0xFF1A1C1E),
    actionKeyPressedBg = Color(0xFF34383D),
    actionKeyContent = Color(0xFFFFFFFF),
    keyLabel = Color(0xFF111315),
    keyHintLabel = Color(0xFF6B7077),
    headerIcon = Color(0xFF3E4248),
    candidateText = Color(0xFF111315),
    candidateHighlightText = Color(0xFF1A1C1E),
    candidatePressedBg = Color(0x14000000),
    divider = Color(0xFFC8CCD2),
    popupBg = Color(0xFFFFFFFF),
    popupText = Color(0xFF111315),
    popupSelectedBg = Color(0xFF1A1C1E),
    popupSelectedText = Color(0xFFFFFFFF)
)

val StaticNeximeSageDarkPalette = NeximeColorPalette(
    isDark = true,
    keyboardBg = Color(0xFF19201D),
    headerBg = Color(0xFF19201D),
    composingPopupBg = Color(0xFF222B27),
    letterKeyBg = Color(0xFF2E3A35),
    letterKeyPressedBg = Color(0xFF41514A),
    keyShadow = Color(0x52000000),
    modifierKeyBg = Color(0xFF232E29),
    modifierKeyPressedBg = Color(0xFF3B4B44),
    modifierActiveBg = Color(0xFF8CD6B5),
    modifierActiveContent = Color(0xFF003826),
    pillKeyBg = Color(0xFF36453E),
    pillKeyPressedBg = Color(0xFF485B52),
    pillKeyContent = Color(0xFFDFE8E3),
    actionKeyBg = Color(0xFF8CD6B5),
    actionKeyPressedBg = Color(0xFFB3E8CF),
    actionKeyContent = Color(0xFF003826),
    keyLabel = Color(0xFFE1EBE5),
    keyHintLabel = Color(0xFF8B9C94),
    headerIcon = Color(0xFFB9C9C1),
    candidateText = Color(0xFFE1EBE5),
    candidateHighlightText = Color(0xFF8CD6B5),
    candidatePressedBg = Color(0x14E1EBE5),
    divider = Color(0xFF3D4B44),
    popupBg = Color(0xFF2E3A35),
    popupText = Color(0xFFE1EBE5),
    popupSelectedBg = Color(0xFF8CD6B5),
    popupSelectedText = Color(0xFF003826)
)

val StaticNeximeSageLightPalette = NeximeColorPalette(
    isDark = false,
    keyboardBg = Color(0xFFEDF4F0),
    headerBg = Color(0xFFEDF4F0),
    composingPopupBg = Color(0xFFFFFFFF),
    letterKeyBg = Color(0xFFFFFFFF),
    letterKeyPressedBg = Color(0xFFD7E6DF),
    keyShadow = Color(0x22000000),
    modifierKeyBg = Color(0xFFD9E5DF),
    modifierKeyPressedBg = Color(0xFFC1D3CA),
    modifierActiveBg = Color(0xFF1C6B50),
    modifierActiveContent = Color(0xFFFFFFFF),
    pillKeyBg = Color(0xFFD2E5DC),
    pillKeyPressedBg = Color(0xFFB9D4C8),
    pillKeyContent = Color(0xFF123628),
    actionKeyBg = Color(0xFF1C6B50),
    actionKeyPressedBg = Color(0xFF14523D),
    actionKeyContent = Color(0xFFFFFFFF),
    keyLabel = Color(0xFF18221D),
    keyHintLabel = Color(0xFF667870),
    headerIcon = Color(0xFF3D4F47),
    candidateText = Color(0xFF18221D),
    candidateHighlightText = Color(0xFF1C6B50),
    candidatePressedBg = Color(0x1418221D),
    divider = Color(0xFFBCCBC3),
    popupBg = Color(0xFFFFFFFF),
    popupText = Color(0xFF18221D),
    popupSelectedBg = Color(0xFF1C6B50),
    popupSelectedText = Color(0xFFFFFFFF)
)

val StaticNeximeRoseDarkPalette = NeximeColorPalette(
    isDark = true,
    keyboardBg = Color(0xFF231B1E),
    headerBg = Color(0xFF231B1E),
    composingPopupBg = Color(0xFF2E2327),
    letterKeyBg = Color(0xFF3E3035),
    letterKeyPressedBg = Color(0xFF534148),
    keyShadow = Color(0x52000000),
    modifierKeyBg = Color(0xFF31252A),
    modifierKeyPressedBg = Color(0xFF4B3A40),
    modifierActiveBg = Color(0xFFFFB1C8),
    modifierActiveContent = Color(0xFF5E1133),
    pillKeyBg = Color(0xFF4C3940),
    pillKeyPressedBg = Color(0xFF614A52),
    pillKeyContent = Color(0xFFF3E2E7),
    actionKeyBg = Color(0xFFFFB1C8),
    actionKeyPressedBg = Color(0xFFFFD0DF),
    actionKeyContent = Color(0xFF5E1133),
    keyLabel = Color(0xFFF3E4E9),
    keyHintLabel = Color(0xFFA68E96),
    headerIcon = Color(0xFFD5BEC6),
    candidateText = Color(0xFFF3E4E9),
    candidateHighlightText = Color(0xFFFFB1C8),
    candidatePressedBg = Color(0x14F3E4E9),
    divider = Color(0xFF524046),
    popupBg = Color(0xFF3E3035),
    popupText = Color(0xFFF3E4E9),
    popupSelectedBg = Color(0xFFFFB1C8),
    popupSelectedText = Color(0xFF5E1133)
)

val StaticNeximeRoseLightPalette = NeximeColorPalette(
    isDark = false,
    keyboardBg = Color(0xFFF9EFF2),
    headerBg = Color(0xFFF9EFF2),
    composingPopupBg = Color(0xFFFFFFFF),
    letterKeyBg = Color(0xFFFFFFFF),
    letterKeyPressedBg = Color(0xFFEDD8DF),
    keyShadow = Color(0x22000000),
    modifierKeyBg = Color(0xFFEEDBE1),
    modifierKeyPressedBg = Color(0xFFDDC1CA),
    modifierActiveBg = Color(0xFF9C3B5C),
    modifierActiveContent = Color(0xFFFFFFFF),
    pillKeyBg = Color(0xFFF2D7E0),
    pillKeyPressedBg = Color(0xFFE2BCC8),
    pillKeyContent = Color(0xFF3F1323),
    actionKeyBg = Color(0xFF9C3B5C),
    actionKeyPressedBg = Color(0xFF7D2B48),
    actionKeyContent = Color(0xFFFFFFFF),
    keyLabel = Color(0xFF26181D),
    keyHintLabel = Color(0xFF816A72),
    headerIcon = Color(0xFF553F47),
    candidateText = Color(0xFF26181D),
    candidateHighlightText = Color(0xFF9C3B5C),
    candidatePressedBg = Color(0x1426181D),
    divider = Color(0xFFD4BEC5),
    popupBg = Color(0xFFFFFFFF),
    popupText = Color(0xFF26181D),
    popupSelectedBg = Color(0xFF9C3B5C),
    popupSelectedText = Color(0xFFFFFFFF)
)

val StaticNeximeSandDarkPalette = NeximeColorPalette(
    isDark = true,
    keyboardBg = Color(0xFF211E18),
    headerBg = Color(0xFF211E18),
    composingPopupBg = Color(0xFF2C271F),
    letterKeyBg = Color(0xFF3B352B),
    letterKeyPressedBg = Color(0xFF50483A),
    keyShadow = Color(0x52000000),
    modifierKeyBg = Color(0xFF2F2921),
    modifierKeyPressedBg = Color(0xFF473F33),
    modifierActiveBg = Color(0xFFE9C37E),
    modifierActiveContent = Color(0xFF412D00),
    pillKeyBg = Color(0xFF484033),
    pillKeyPressedBg = Color(0xFF5C5242),
    pillKeyContent = Color(0xFFEEE6D8),
    actionKeyBg = Color(0xFFE9C37E),
    actionKeyPressedBg = Color(0xFFF5DBAA),
    actionKeyContent = Color(0xFF412D00),
    keyLabel = Color(0xFFF0E8DA),
    keyHintLabel = Color(0xFFA09582),
    headerIcon = Color(0xFFD0C5B4),
    candidateText = Color(0xFFF0E8DA),
    candidateHighlightText = Color(0xFFE9C37E),
    candidatePressedBg = Color(0x14F0E8DA),
    divider = Color(0xFF4E4638),
    popupBg = Color(0xFF3B352B),
    popupText = Color(0xFFF0E8DA),
    popupSelectedBg = Color(0xFFE9C37E),
    popupSelectedText = Color(0xFF412D00)
)

val StaticNeximeSandLightPalette = NeximeColorPalette(
    isDark = false,
    keyboardBg = Color(0xFFF7F2E9),
    headerBg = Color(0xFFF7F2E9),
    composingPopupBg = Color(0xFFFFFFFF),
    letterKeyBg = Color(0xFFFFFFFF),
    letterKeyPressedBg = Color(0xFFE9DFCE),
    keyShadow = Color(0x22000000),
    modifierKeyBg = Color(0xFFEAE1D2),
    modifierKeyPressedBg = Color(0xFFD8CCB8),
    modifierActiveBg = Color(0xFF835B1A),
    modifierActiveContent = Color(0xFFFFFFFF),
    pillKeyBg = Color(0xFFECE0C9),
    pillKeyPressedBg = Color(0xFFDCCBA9),
    pillKeyContent = Color(0xFF332308),
    actionKeyBg = Color(0xFF835B1A),
    actionKeyPressedBg = Color(0xFF67450E),
    actionKeyContent = Color(0xFFFFFFFF),
    keyLabel = Color(0xFF231D14),
    keyHintLabel = Color(0xFF7B7060),
    headerIcon = Color(0xFF4E4537),
    candidateText = Color(0xFF231D14),
    candidateHighlightText = Color(0xFF835B1A),
    candidatePressedBg = Color(0x14231D14),
    divider = Color(0xFFD0C5B2),
    popupBg = Color(0xFFFFFFFF),
    popupText = Color(0xFF231D14),
    popupSelectedBg = Color(0xFF835B1A),
    popupSelectedText = Color(0xFFFFFFFF)
)

val LocalNeximeColors = staticCompositionLocalOf { StaticNeximeDarkPalette }

/**
 * Pure helper applying key-border visibility and clean dark-slate Incognito tinting.
 */
fun applyThemePaletteModifiers(
    base: NeximeColorPalette,
    showKeyBorders: Boolean = true,
    isIncognito: Boolean = false
): NeximeColorPalette {
    val incognitoAdjusted = if (isIncognito) {
        val slateBg = Color(0xFF191C22)
        val slateHeader = Color(0xFF14171D)
        val slateKey = Color(0xFF272B34)
        val slateKeyPressed = Color(0xFF393F4C)
        val slateModifier = Color(0xFF20242D)
        val slateModifierPressed = Color(0xFF333946)
        val slatePill = Color(0xFF2E3440)
        val slateAccent = Color(0xFF8AB4F8)
        val slateOnAccent = Color(0xFF0A244D)
        val slateLabel = Color(0xFFE4E8F0)
        base.copy(
            isDark = true,
            keyboardBg = slateBg,
            headerBg = slateHeader,
            composingPopupBg = Color(0xFF21252E),
            letterKeyBg = slateKey,
            letterKeyPressedBg = slateKeyPressed,
            keyShadow = Color(0x5A000000),
            modifierKeyBg = slateModifier,
            modifierKeyPressedBg = slateModifierPressed,
            modifierActiveBg = slateAccent,
            modifierActiveContent = slateOnAccent,
            pillKeyBg = slatePill,
            pillKeyPressedBg = slateKeyPressed,
            pillKeyContent = slateLabel,
            actionKeyBg = slateAccent,
            actionKeyPressedBg = Color(0xFFB3CEFB),
            actionKeyContent = slateOnAccent,
            keyLabel = slateLabel,
            keyHintLabel = Color(0xFF8F97A8),
            headerIcon = Color(0xFFC2C9D6),
            candidateText = slateLabel,
            candidateHighlightText = slateAccent,
            candidatePressedBg = Color(0x16E4E8F0),
            divider = Color(0xFF343B48),
            popupBg = slateKey,
            popupText = slateLabel,
            popupSelectedBg = slateAccent,
            popupSelectedText = slateOnAccent,
            isIncognito = true,
            incognitoBannerBg = Color(0xFF252B36),
            incognitoBannerContent = Color(0xFFD8E0EE)
        )
    } else {
        base.copy(isIncognito = false)
    }

    return if (showKeyBorders) {
        incognitoAdjusted.copy(showKeyBorders = true)
    } else {
        incognitoAdjusted.copy(
            showKeyBorders = false,
            keyShadow = Color.Transparent
        )
    }
}

/**
 * Pure static-palette resolver (used on API < 31, non-dynamic presets, and JVM unit tests).
 * `AMOLED_BLACK` resolves to pure `#000000` AMOLED dark palette in `DARK` and `SYSTEM` modes,
 * using `StaticNeximeAmoledLightPalette` only when `forceLightOverride` is explicitly enabled.
 */
fun resolveStaticThemePalette(
    useDark: Boolean,
    colorPreset: String = NeximeColorPreset.DEFAULT_BLUE.id,
    showKeyBorders: Boolean = true,
    isIncognito: Boolean = false,
    forceLightOverride: Boolean = false
): NeximeColorPalette {
    val preset = NeximeColorPreset.fromId(colorPreset)
    val base = when (preset) {
        NeximeColorPreset.AMOLED_BLACK ->
            if (useDark || !forceLightOverride) StaticNeximeAmoledDarkPalette else StaticNeximeAmoledLightPalette
        NeximeColorPreset.SLATE ->
            if (useDark) StaticNeximeAmoledDarkPalette.copy(
                keyboardBg = Color(0xFF252629),
                headerBg = Color(0xFF252629),
                modifierActiveBg = Color(0xFFD5D7DB),
                modifierActiveContent = Color(0xFF242528),
                actionKeyBg = Color(0xFFD5D7DB),
                actionKeyPressedBg = Color(0xFFF0F1F3),
                actionKeyContent = Color(0xFF242528),
                candidateHighlightText = Color(0xFFF0F1F3),
                popupSelectedBg = Color(0xFFD5D7DB),
                popupSelectedText = Color(0xFF242528)
            ) else StaticNeximeAmoledLightPalette
        NeximeColorPreset.SAGE ->
            if (useDark) StaticNeximeSageDarkPalette else StaticNeximeSageLightPalette
        NeximeColorPreset.ROSE ->
            if (useDark) StaticNeximeRoseDarkPalette else StaticNeximeRoseLightPalette
        NeximeColorPreset.SAND ->
            if (useDark) StaticNeximeSandDarkPalette else StaticNeximeSandLightPalette
        NeximeColorPreset.DYNAMIC, NeximeColorPreset.DEFAULT_BLUE ->
            if (useDark) StaticNeximeDarkPalette else StaticNeximeLightPalette
    }
    return applyThemePaletteModifiers(
        base = base,
        showKeyBorders = showKeyBorders,
        isIncognito = isIncognito
    )
}

@Composable
fun rememberNeximeColorPalette(
    themeMode: String = "system",
    colorPreset: String = NeximeColorPreset.DYNAMIC.id,
    showKeyBorders: Boolean = true,
    isIncognito: Boolean = false
): NeximeColorPalette {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val systemDark = isSystemInDarkTheme()
    val normalizedMode = themeMode.trim().lowercase(Locale.ROOT)
    val preset = NeximeColorPreset.fromId(colorPreset)
    val forceLightOverride = normalizedMode == "light"
    val useDark = when (normalizedMode) {
        "dark" -> true
        "light" -> false
        else -> preset == NeximeColorPreset.AMOLED_BLACK || systemDark
    }

    return remember(
        context,
        configuration,
        normalizedMode,
        preset,
        useDark,
        forceLightOverride,
        showKeyBorders,
        isIncognito
    ) {
        val base = if (preset == NeximeColorPreset.DYNAMIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (useDark) {
                val scheme = dynamicDarkColorScheme(context)
                NeximeColorPalette(
                    isDark = true,
                    keyboardBg = scheme.surfaceContainer,
                    headerBg = scheme.surfaceContainer,
                    composingPopupBg = scheme.surfaceContainerHigh,
                    letterKeyBg = scheme.surfaceBright,
                    letterKeyPressedBg = scheme.onSurface.copy(alpha = 0.12f)
                        .compositeOver(scheme.surfaceBright),
                    keyShadow = Color(0x52000000),
                    modifierKeyBg = scheme.surfaceContainerHighest,
                    modifierKeyPressedBg = scheme.onSurface.copy(alpha = 0.14f)
                        .compositeOver(scheme.surfaceContainerHighest),
                    modifierActiveBg = scheme.primary,
                    modifierActiveContent = scheme.onPrimary,
                    pillKeyBg = scheme.secondaryContainer,
                    pillKeyPressedBg = scheme.onSecondaryContainer.copy(alpha = 0.14f)
                        .compositeOver(scheme.secondaryContainer),
                    pillKeyContent = scheme.onSecondaryContainer,
                    actionKeyBg = scheme.primary,
                    actionKeyPressedBg = Color.White.copy(alpha = 0.22f)
                        .compositeOver(scheme.primary),
                    actionKeyContent = scheme.onPrimary,
                    keyLabel = scheme.onSurface,
                    keyHintLabel = scheme.outline,
                    headerIcon = scheme.onSurfaceVariant,
                    candidateText = scheme.onSurface,
                    candidateHighlightText = scheme.primary,
                    candidatePressedBg = scheme.onSurface.copy(alpha = 0.08f),
                    divider = scheme.outlineVariant,
                    popupBg = scheme.surfaceBright,
                    popupText = scheme.onSurface,
                    popupSelectedBg = scheme.primary,
                    popupSelectedText = scheme.onPrimary
                )
            } else {
                val scheme = dynamicLightColorScheme(context)
                NeximeColorPalette(
                    isDark = false,
                    keyboardBg = scheme.surfaceContainer,
                    headerBg = scheme.surfaceContainer,
                    composingPopupBg = scheme.surfaceContainerLowest,
                    letterKeyBg = scheme.surfaceContainerLowest,
                    letterKeyPressedBg = scheme.surfaceContainerHighest,
                    keyShadow = Color(0x22000000),
                    modifierKeyBg = scheme.surfaceVariant,
                    modifierKeyPressedBg = scheme.onSurface.copy(alpha = 0.12f)
                        .compositeOver(scheme.surfaceVariant),
                    modifierActiveBg = scheme.primary,
                    modifierActiveContent = scheme.onPrimary,
                    pillKeyBg = scheme.secondaryContainer,
                    pillKeyPressedBg = scheme.onSecondaryContainer.copy(alpha = 0.12f)
                        .compositeOver(scheme.secondaryContainer),
                    pillKeyContent = scheme.onSecondaryContainer,
                    actionKeyBg = scheme.primary,
                    actionKeyPressedBg = Color.Black.copy(alpha = 0.16f)
                        .compositeOver(scheme.primary),
                    actionKeyContent = scheme.onPrimary,
                    keyLabel = scheme.onSurface,
                    keyHintLabel = scheme.outline,
                    headerIcon = scheme.onSurfaceVariant,
                    candidateText = scheme.onSurface,
                    candidateHighlightText = scheme.primary,
                    candidatePressedBg = scheme.onSurface.copy(alpha = 0.08f),
                    divider = scheme.outlineVariant,
                    popupBg = scheme.surfaceContainerLowest,
                    popupText = scheme.onSurface,
                    popupSelectedBg = scheme.primary,
                    popupSelectedText = scheme.onPrimary
                )
            }
        } else {
            resolveStaticThemePalette(
                useDark = useDark,
                colorPreset = preset.id,
                showKeyBorders = true,
                isIncognito = false,
                forceLightOverride = forceLightOverride
            )
        }
        applyThemePaletteModifiers(
            base = base,
            showKeyBorders = showKeyBorders,
            isIncognito = isIncognito
        )
    }
}

@Composable
fun rememberNeximePalette(
    themeMode: String = "system",
    colorPreset: String = NeximeColorPreset.DYNAMIC.id,
    showKeyBorders: Boolean = true,
    isIncognito: Boolean = false
): NeximeColorPalette = rememberNeximeColorPalette(
    themeMode = themeMode,
    colorPreset = colorPreset,
    showKeyBorders = showKeyBorders,
    isIncognito = isIncognito
)
