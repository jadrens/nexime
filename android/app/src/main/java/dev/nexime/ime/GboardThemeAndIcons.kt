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
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Gboard 18.6 Material 3 color token palette (`theme_package_metadata_material3_{light,dark}_base`
 * + Android 12+ Dynamic Monet `dynamicDarkColorScheme` / `dynamicLightColorScheme`).
 */
@Immutable
data class GboardColorPalette(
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
    val popupSelectedText: Color
)

val StaticGboardDarkPalette = GboardColorPalette(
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
    popupSelectedText = Color(0xFF062E6F)
)

val StaticGboardLightPalette = GboardColorPalette(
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
    popupSelectedText = Color(0xFFFFFFFF)
)

val LocalGboardColors = staticCompositionLocalOf { StaticGboardDarkPalette }

@Composable
fun rememberGboardColorPalette(themeMode: String): GboardColorPalette {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val systemDark = isSystemInDarkTheme()
    val normalizedMode = themeMode.trim().lowercase(Locale.ROOT)
    val useDark = when (normalizedMode) {
        "dark" -> true
        "light" -> false
        else -> systemDark
    }

    return remember(context, configuration, normalizedMode, useDark) {
        if (normalizedMode == "system" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (useDark) {
                val scheme = dynamicDarkColorScheme(context)
                GboardColorPalette(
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
                GboardColorPalette(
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
        } else if (useDark) {
            StaticGboardDarkPalette
        } else {
            StaticGboardLightPalette
        }
    }
}

/**
 * Crisp Material 3 24dp vector icons for Gboard 18.6 UI (zero `material-icons-extended` dependency,
 * zero emoji characters).
 */
object GboardIcons {

    private fun buildIcon(
        name: String,
        autoMirror: Boolean = false,
        block: ImageVector.Builder.() -> Unit
    ): ImageVector {
        return ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
            autoMirror = autoMirror
        ).apply(block).build()
    }

    private fun PathBuilder.addOvalPath(cx: Float, cy: Float, rx: Float, ry: Float) {
        val kx = rx * 0.5522848f
        val ky = ry * 0.5522848f
        moveTo(cx, cy - ry)
        curveTo(cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy)
        curveTo(cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry)
        curveTo(cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy)
        curveTo(cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry)
        close()
    }

    private fun PathBuilder.addCirclePath(cx: Float, cy: Float, r: Float) {
        addOvalPath(cx, cy, r, r)
    }

    private fun PathBuilder.addRoundedSquare(left: Float, top: Float, right: Float, bottom: Float, r: Float) {
        val cr = r.coerceIn(0f, minOf(right - left, bottom - top) / 2f)
        moveTo(left + cr, top)
        lineTo(right - cr, top)
        quadTo(right, top, right, top + cr)
        lineTo(right, bottom - cr)
        quadTo(right, bottom, right - cr, bottom)
        lineTo(left + cr, bottom)
        quadTo(left, bottom, left, bottom - cr)
        lineTo(left, top + cr)
        quadTo(left, top, left + cr, top)
        close()
    }

    val ShiftOutline: ImageVector by lazy {
        buildIcon("ShiftOutline") {
            path(
                fill = SolidColor(Color.Black),
                pathFillType = PathFillType.EvenOdd
            ) {
                moveTo(12f, 4f)
                lineTo(20f, 12.6f)
                lineTo(15.4f, 12.6f)
                lineTo(15.4f, 19.5f)
                lineTo(8.6f, 19.5f)
                lineTo(8.6f, 12.6f)
                lineTo(4f, 12.6f)
                close()

                moveTo(12f, 6.75f)
                lineTo(7.95f, 11.0f)
                lineTo(10.45f, 11.0f)
                lineTo(10.45f, 17.75f)
                lineTo(13.55f, 17.75f)
                lineTo(13.55f, 11.0f)
                lineTo(16.05f, 11.0f)
                close()
            }
        }
    }

    val ShiftFilled: ImageVector by lazy {
        buildIcon("ShiftFilled") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 4f)
                lineTo(20f, 12.6f)
                lineTo(15.4f, 12.6f)
                lineTo(15.4f, 19.5f)
                lineTo(8.6f, 19.5f)
                lineTo(8.6f, 12.6f)
                lineTo(4f, 12.6f)
                close()
            }
        }
    }

    val CapsLock: ImageVector by lazy {
        buildIcon("CapsLock") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 3.2f)
                lineTo(19.6f, 11.2f)
                lineTo(15.2f, 11.2f)
                lineTo(15.2f, 16.2f)
                lineTo(8.8f, 16.2f)
                lineTo(8.8f, 11.2f)
                lineTo(4.4f, 11.2f)
                close()

                moveTo(8.8f, 18.2f)
                lineTo(15.2f, 18.2f)
                lineTo(15.2f, 20.4f)
                lineTo(8.8f, 20.4f)
                close()
            }
        }
    }

    val Backspace: ImageVector by lazy {
        buildIcon("Backspace", autoMirror = true) {
            path(
                fill = SolidColor(Color.Black),
                pathFillType = PathFillType.EvenOdd
            ) {
                moveTo(20.6f, 5.2f)
                quadTo(22f, 5.2f, 22f, 6.6f)
                lineTo(22f, 17.4f)
                quadTo(22f, 18.8f, 20.6f, 18.8f)
                lineTo(8.3f, 18.8f)
                quadTo(7.45f, 18.8f, 6.85f, 18.0f)
                lineTo(2.3f, 12.0f)
                lineTo(6.85f, 6.0f)
                quadTo(7.45f, 5.2f, 8.3f, 5.2f)
                close()

                moveTo(20.15f, 7.0f)
                lineTo(8.7f, 7.0f)
                lineTo(4.65f, 12.0f)
                lineTo(8.7f, 17.0f)
                lineTo(20.15f, 17.0f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(11.8f, 8.85f)
                lineTo(10.55f, 10.1f)
                lineTo(12.45f, 12.0f)
                lineTo(10.55f, 13.9f)
                lineTo(11.8f, 15.15f)
                lineTo(13.7f, 13.25f)
                lineTo(15.6f, 15.15f)
                lineTo(16.85f, 13.9f)
                lineTo(14.95f, 12.0f)
                lineTo(16.85f, 10.1f)
                lineTo(15.6f, 8.85f)
                lineTo(13.7f, 10.75f)
                close()
            }
        }
    }

    val Globe: ImageVector by lazy {
        buildIcon("Globe") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                addCirclePath(12f, 12f, 8.8f)
                addOvalPath(12f, 12f, 4.1f, 8.8f)
                moveTo(3.75f, 9.2f)
                lineTo(20.25f, 9.2f)
                moveTo(3.75f, 14.8f)
                lineTo(20.25f, 14.8f)
            }
        }
    }

    val EnterReturn: ImageVector by lazy {
        buildIcon("EnterReturn", autoMirror = true) {
            path(fill = SolidColor(Color.Black)) {
                moveTo(19f, 6.5f)
                lineTo(19f, 11.2f)
                quadTo(19f, 13.2f, 17f, 13.2f)
                lineTo(7.85f, 13.2f)
                lineTo(11.35f, 16.7f)
                lineTo(9.95f, 18.1f)
                lineTo(4.0f, 12.15f)
                lineTo(9.95f, 6.2f)
                lineTo(11.35f, 7.6f)
                lineTo(7.85f, 11.1f)
                lineTo(16.9f, 11.1f)
                lineTo(16.9f, 6.5f)
                close()
            }
        }
    }

    val Search: ImageVector by lazy {
        buildIcon("Search") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.15f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                addCirclePath(10.6f, 10.6f, 5.7f)
                moveTo(14.8f, 14.8f)
                lineTo(19.6f, 19.6f)
            }
        }
    }

    val Send: ImageVector by lazy {
        buildIcon("Send", autoMirror = true) {
            path(fill = SolidColor(Color.Black)) {
                moveTo(3.2f, 19.8f)
                lineTo(3.2f, 13.8f)
                lineTo(11.4f, 12.0f)
                lineTo(3.2f, 10.2f)
                lineTo(3.2f, 4.2f)
                lineTo(21.4f, 12.0f)
                close()
            }
        }
    }

    val ArrowForward: ImageVector by lazy {
        buildIcon("ArrowForward", autoMirror = true) {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12.0f, 4.2f)
                lineTo(10.58f, 5.62f)
                lineTo(16.15f, 11.0f)
                lineTo(4.2f, 11.0f)
                lineTo(4.2f, 13.0f)
                lineTo(16.15f, 13.0f)
                lineTo(10.58f, 18.38f)
                lineTo(12.0f, 19.8f)
                lineTo(19.8f, 12.0f)
                close()
            }
        }
    }

    val CheckDone: ImageVector by lazy {
        buildIcon("CheckDone") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(9.1f, 16.2f)
                lineTo(4.85f, 11.95f)
                lineTo(3.4f, 13.4f)
                lineTo(9.1f, 19.1f)
                lineTo(20.6f, 7.6f)
                lineTo(19.15f, 6.15f)
                close()
            }
        }
    }

    val SettingsGear: ImageVector by lazy {
        buildIcon("SettingsGear") {
            path(
                fill = SolidColor(Color.Black),
                pathFillType = PathFillType.EvenOdd
            ) {
                val teeth = 8
                val outerR = 9.2f
                val rootR = 7.25f
                val tipHalf = 0.135
                val rootHalf = 0.215
                val step = (2.0 * PI) / teeth

                for (i in 0 until teeth) {
                    val c = i * step - PI / 2.0
                    val a0 = c - rootHalf
                    val a1 = c - tipHalf
                    val a2 = c + tipHalf
                    val a3 = c + rootHalf
                    val x0 = (12.0 + rootR * cos(a0)).toFloat()
                    val y0 = (12.0 + rootR * sin(a0)).toFloat()
                    val x1 = (12.0 + outerR * cos(a1)).toFloat()
                    val y1 = (12.0 + outerR * sin(a1)).toFloat()
                    val x2 = (12.0 + outerR * cos(a2)).toFloat()
                    val y2 = (12.0 + outerR * sin(a2)).toFloat()
                    val x3 = (12.0 + rootR * cos(a3)).toFloat()
                    val y3 = (12.0 + rootR * sin(a3)).toFloat()
                    if (i == 0) moveTo(x0, y0) else lineTo(x0, y0)
                    lineTo(x1, y1)
                    lineTo(x2, y2)
                    lineTo(x3, y3)
                }
                close()

                addCirclePath(12f, 12f, 3.25f)
            }
        }
    }

    val ChevronDown: ImageVector by lazy {
        buildIcon("ChevronDown") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(7.41f, 8.59f)
                lineTo(12f, 13.17f)
                lineTo(16.59f, 8.59f)
                lineTo(18f, 10f)
                lineTo(12f, 16f)
                lineTo(6f, 10f)
                close()
            }
        }
    }

    val ChevronUp: ImageVector by lazy {
        buildIcon("ChevronUp") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(7.41f, 15.41f)
                lineTo(12f, 10.83f)
                lineTo(16.59f, 15.41f)
                lineTo(18f, 14f)
                lineTo(12f, 8f)
                lineTo(6f, 14f)
                close()
            }
        }
    }

    val CaretUp: ImageVector by lazy {
        buildIcon("CaretUp") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(7f, 14.5f)
                lineTo(12f, 9.5f)
                lineTo(17f, 14.5f)
                close()
            }
        }
    }

    val CaretDown: ImageVector by lazy {
        buildIcon("CaretDown") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(7f, 9.5f)
                lineTo(12f, 14.5f)
                lineTo(17f, 9.5f)
                close()
            }
        }
    }

    val NumpadGrid: ImageVector by lazy {
        buildIcon("NumpadGrid") {
            path(fill = SolidColor(Color.Black)) {
                addRoundedSquare(4.6f, 4.6f, 10.8f, 10.8f, 1.35f)
                addRoundedSquare(13.2f, 4.6f, 19.4f, 10.8f, 1.35f)
                addRoundedSquare(4.6f, 13.2f, 10.8f, 19.4f, 1.35f)
                addRoundedSquare(13.2f, 13.2f, 19.4f, 19.4f, 1.35f)
            }
        }
    }

    val SpaceBar: ImageVector by lazy {
        buildIcon("SpaceBar") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(18f, 9f)
                lineTo(18f, 13f)
                lineTo(6f, 13f)
                lineTo(6f, 9f)
                lineTo(4f, 9f)
                lineTo(4f, 15f)
                lineTo(20f, 15f)
                lineTo(20f, 9f)
                close()
            }
        }
    }

    val ThemePalette: ImageVector by lazy {
        buildIcon("ThemePalette") {
            path(
                fill = SolidColor(Color.Black),
                pathFillType = PathFillType.EvenOdd
            ) {
                moveTo(12f, 3f)
                arcTo(9f, 9f, 0f, isMoreThanHalf = false, isPositiveArc = false, 3f, 12f)
                arcTo(9f, 9f, 0f, isMoreThanHalf = false, isPositiveArc = false, 12f, 21f)
                curveTo(13.38f, 21f, 14.5f, 19.88f, 14.5f, 18.5f)
                curveTo(14.5f, 17.85f, 14.25f, 17.27f, 13.85f, 16.83f)
                curveTo(13.46f, 16.4f, 13.23f, 15.84f, 13.23f, 15.2f)
                curveTo(13.23f, 13.82f, 14.35f, 12.7f, 15.73f, 12.7f)
                lineTo(17.5f, 12.7f)
                curveTo(19.98f, 12.7f, 21.5f, 10.68f, 21.5f, 8.2f)
                curveTo(21.5f, 5.16f, 17.25f, 3f, 12f, 3f)
                close()

                addCirclePath(6.8f, 11.6f, 1.35f)
                addCirclePath(9.6f, 7.6f, 1.35f)
                addCirclePath(14.4f, 7.6f, 1.35f)
                addCirclePath(17.2f, 10.2f, 1.35f)
            }
        }
    }

    val Clipboard: ImageVector by lazy {
        buildIcon("Clipboard") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // Board body with top gap for clip
                moveTo(9.0f, 5.0f)
                lineTo(7.0f, 5.0f)
                quadTo(5.5f, 5.0f, 5.5f, 6.5f)
                lineTo(5.5f, 19.0f)
                quadTo(5.5f, 20.5f, 7.0f, 20.5f)
                lineTo(17.0f, 20.5f)
                quadTo(18.5f, 20.5f, 18.5f, 19.0f)
                lineTo(18.5f, 6.5f)
                quadTo(18.5f, 5.0f, 17.0f, 5.0f)
                lineTo(15.0f, 5.0f)

                // Top clip tab
                addRoundedSquare(9.0f, 3.2f, 15.0f, 6.6f, 1.2f)

                // Inner content lines
                moveTo(8.8f, 11.2f)
                lineTo(15.2f, 11.2f)
                moveTo(8.8f, 15.0f)
                lineTo(13.4f, 15.0f)
            }
        }
    }

    val ResizeHeight: ImageVector by lazy {
        buildIcon("ResizeHeight") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(5.0f, 3.8f)
                lineTo(19.0f, 3.8f)
                moveTo(5.0f, 20.2f)
                lineTo(19.0f, 20.2f)

                moveTo(12.0f, 6.8f)
                lineTo(12.0f, 17.2f)

                moveTo(9.2f, 9.6f)
                lineTo(12.0f, 6.8f)
                lineTo(14.8f, 9.6f)

                moveTo(9.2f, 14.4f)
                lineTo(12.0f, 17.2f)
                lineTo(14.8f, 14.4f)
            }
        }
    }

    val OneHanded: ImageVector by lazy {
        buildIcon("OneHanded") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                addRoundedSquare(3.8f, 4.5f, 20.2f, 19.5f, 2.2f)
                moveTo(6.4f, 6.8f)
                lineTo(9.3f, 9.7f)
                moveTo(7.1f, 9.7f)
                lineTo(9.3f, 9.7f)
                lineTo(9.3f, 7.5f)
            }
            path(fill = SolidColor(Color.Black)) {
                addRoundedSquare(10.2f, 10.4f, 18.2f, 17.6f, 1.3f)
            }
        }
    }

    val EmojiSmile: ImageVector by lazy {
        buildIcon("EmojiSmile") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                addCirclePath(12f, 12f, 8.8f)
                moveTo(8.4f, 13.8f)
                curveTo(9.3f, 16.3f, 14.7f, 16.3f, 15.6f, 13.8f)
            }
            path(fill = SolidColor(Color.Black)) {
                addCirclePath(9.0f, 9.8f, 1.2f)
                addCirclePath(15.0f, 9.8f, 1.2f)
            }
        }
    }

    val Pin: ImageVector by lazy {
        buildIcon("Pin") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.85f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(8.5f, 4.2f)
                lineTo(15.5f, 4.2f)
                moveTo(9.5f, 4.2f)
                lineTo(9.5f, 9.5f)
                lineTo(6.8f, 12.6f)
                lineTo(17.2f, 12.6f)
                lineTo(14.5f, 9.5f)
                lineTo(14.5f, 4.2f)
                moveTo(12.0f, 12.6f)
                lineTo(12.0f, 20.2f)
            }
        }
    }

    val DeleteTrash: ImageVector by lazy {
        buildIcon("DeleteTrash") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4.8f, 6.6f)
                lineTo(19.2f, 6.6f)
                moveTo(9.5f, 6.6f)
                lineTo(9.5f, 4.4f)
                quadTo(9.5f, 3.6f, 10.3f, 3.6f)
                lineTo(13.7f, 3.6f)
                quadTo(14.5f, 3.6f, 14.5f, 4.4f)
                lineTo(14.5f, 6.6f)

                moveTo(6.8f, 6.6f)
                lineTo(7.6f, 19.0f)
                quadTo(7.7f, 20.2f, 8.9f, 20.2f)
                lineTo(15.1f, 20.2f)
                quadTo(16.3f, 20.2f, 16.4f, 19.0f)
                lineTo(17.2f, 6.6f)

                moveTo(10.3f, 10.2f)
                lineTo(10.3f, 16.6f)
                moveTo(13.7f, 10.2f)
                lineTo(13.7f, 16.6f)
            }
        }
    }

    val ExpandFull: ImageVector by lazy {
        buildIcon("ExpandFull") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // Top-left outward arrow
                moveTo(9.2f, 4.6f)
                lineTo(4.6f, 4.6f)
                lineTo(4.6f, 9.2f)
                moveTo(4.6f, 4.6f)
                lineTo(9.6f, 9.6f)

                // Top-right outward arrow
                moveTo(14.8f, 4.6f)
                lineTo(19.4f, 4.6f)
                lineTo(19.4f, 9.2f)
                moveTo(19.4f, 4.6f)
                lineTo(14.4f, 9.6f)

                // Bottom-left outward arrow
                moveTo(4.6f, 14.8f)
                lineTo(4.6f, 19.4f)
                lineTo(9.2f, 19.4f)
                moveTo(4.6f, 19.4f)
                lineTo(9.6f, 14.4f)

                // Bottom-right outward arrow
                moveTo(19.4f, 14.8f)
                lineTo(19.4f, 19.4f)
                lineTo(14.8f, 19.4f)
                moveTo(19.4f, 19.4f)
                lineTo(14.4f, 14.4f)
            }
        }
    }

    val ChevronLeft: ImageVector by lazy {
        buildIcon("ChevronLeft") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(15.41f, 7.41f)
                lineTo(10.83f, 12f)
                lineTo(15.41f, 16.59f)
                lineTo(14f, 18f)
                lineTo(8f, 12f)
                lineTo(14f, 6f)
                close()
            }
        }
    }

    val ChevronRight: ImageVector by lazy {
        buildIcon("ChevronRight") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(8.59f, 16.59f)
                lineTo(13.17f, 12f)
                lineTo(8.59f, 7.41f)
                lineTo(10f, 6f)
                lineTo(16f, 12f)
                lineTo(10f, 18f)
                close()
            }
        }
    }

    val AppsGrid: ImageVector by lazy {
        buildIcon("AppsGrid") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.85f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                addRoundedSquare(4.0f, 4.0f, 10.4f, 10.4f, 1.8f)
                addRoundedSquare(13.6f, 4.0f, 20.0f, 10.4f, 1.8f)
                addRoundedSquare(4.0f, 13.6f, 10.4f, 20.0f, 1.8f)
                addRoundedSquare(13.6f, 13.6f, 20.0f, 20.0f, 1.8f)
            }
        }
    }

    val CursorEdit: ImageVector by lazy {
        buildIcon("CursorEdit") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.85f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // Center I-beam cursor
                moveTo(9.8f, 4.2f)
                lineTo(14.2f, 4.2f)
                moveTo(12.0f, 4.2f)
                lineTo(12.0f, 19.8f)
                moveTo(9.8f, 19.8f)
                lineTo(14.2f, 19.8f)

                // Left chevron <
                moveTo(7.4f, 8.6f)
                lineTo(4.0f, 12.0f)
                lineTo(7.4f, 15.4f)

                // Right chevron >
                moveTo(16.6f, 8.6f)
                lineTo(20.0f, 12.0f)
                lineTo(16.6f, 15.4f)
            }
        }
    }

    val SymbolsOmega: ImageVector by lazy {
        buildIcon("SymbolsOmega") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4.5f, 19.2f)
                lineTo(9.3f, 19.2f)
                lineTo(9.3f, 16.5f)
                curveTo(6.2f, 14.8f, 5.4f, 11.2f, 6.2f, 8.2f)
                curveTo(7.0f, 5.5f, 9.3f, 4.3f, 12.0f, 4.3f)
                curveTo(14.7f, 4.3f, 17.0f, 5.5f, 17.8f, 8.2f)
                curveTo(18.6f, 11.2f, 17.8f, 14.8f, 14.7f, 16.5f)
                lineTo(14.7f, 19.2f)
                lineTo(19.5f, 19.2f)
            }
        }
    }

    val MoveFourWay: ImageVector by lazy {
        buildIcon("MoveFourWay") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.85f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // Crosshair axes
                moveTo(12.0f, 3.6f)
                lineTo(12.0f, 20.4f)
                moveTo(3.6f, 12.0f)
                lineTo(20.4f, 12.0f)

                // Top arrow
                moveTo(9.3f, 6.3f)
                lineTo(12.0f, 3.6f)
                lineTo(14.7f, 6.3f)

                // Bottom arrow
                moveTo(9.3f, 17.7f)
                lineTo(12.0f, 20.4f)
                lineTo(14.7f, 17.7f)

                // Left arrow
                moveTo(6.3f, 9.3f)
                lineTo(3.6f, 12.0f)
                lineTo(6.3f, 14.7f)

                // Right arrow
                moveTo(17.7f, 9.3f)
                lineTo(20.4f, 12.0f)
                lineTo(17.7f, 14.7f)
            }
        }
    }

    val LockClosed: ImageVector by lazy {
        buildIcon("LockClosed") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                addRoundedSquare(6.0f, 10.8f, 18.0f, 20.2f, 2.0f)
                moveTo(8.5f, 10.8f)
                lineTo(8.5f, 7.6f)
                curveTo(8.5f, 5.3f, 10.0f, 3.8f, 12.0f, 3.8f)
                curveTo(14.0f, 3.8f, 15.5f, 5.3f, 15.5f, 7.6f)
                lineTo(15.5f, 10.8f)
            }
            path(fill = SolidColor(Color.Black)) {
                addCirclePath(12.0f, 15.4f, 1.35f)
            }
        }
    }

    val LockOpen: ImageVector by lazy {
        buildIcon("LockOpen") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                addRoundedSquare(6.0f, 10.8f, 18.0f, 20.2f, 2.0f)
                moveTo(8.5f, 10.8f)
                lineTo(8.5f, 7.4f)
                curveTo(8.5f, 5.1f, 10.0f, 3.6f, 12.0f, 3.6f)
                curveTo(14.0f, 3.6f, 15.5f, 4.9f, 15.8f, 6.9f)
            }
            path(fill = SolidColor(Color.Black)) {
                addCirclePath(12.0f, 15.4f, 1.35f)
            }
        }
    }

    val PasteAction: ImageVector by lazy {
        buildIcon("PasteAction") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(9.0f, 5.0f)
                lineTo(6.8f, 5.0f)
                quadTo(5.4f, 5.0f, 5.4f, 6.4f)
                lineTo(5.4f, 19.0f)
                quadTo(5.4f, 20.4f, 6.8f, 20.4f)
                lineTo(17.2f, 20.4f)
                quadTo(18.6f, 20.4f, 18.6f, 19.0f)
                lineTo(18.6f, 6.4f)
                quadTo(18.6f, 5.0f, 17.2f, 5.0f)
                lineTo(15.0f, 5.0f)

                addRoundedSquare(9.0f, 3.2f, 15.0f, 6.4f, 1.2f)

                // Downward paste arrow inside board
                moveTo(12.0f, 9.2f)
                lineTo(12.0f, 16.4f)
                moveTo(9.2f, 13.6f)
                lineTo(12.0f, 16.4f)
                lineTo(14.8f, 13.6f)
            }
        }
    }

    val SwapHoriz: ImageVector by lazy {
        buildIcon("SwapHoriz") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.85f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // Top left-pointing arrow
                moveTo(19.5f, 8.5f)
                lineTo(4.5f, 8.5f)
                moveTo(8.2f, 5.0f)
                lineTo(4.5f, 8.5f)
                lineTo(8.2f, 12.0f)

                // Bottom right-pointing arrow
                moveTo(4.5f, 15.5f)
                lineTo(19.5f, 15.5f)
                moveTo(15.8f, 12.0f)
                lineTo(19.5f, 15.5f)
                lineTo(15.8f, 19.0f)
            }
        }
    }

    val DpadUp: ImageVector by lazy {
        buildIcon("DpadUp") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.0f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12.0f, 18.8f)
                lineTo(12.0f, 5.4f)
                moveTo(7.2f, 10.2f)
                lineTo(12.0f, 5.4f)
                lineTo(16.8f, 10.2f)
            }
        }
    }

    val DpadDown: ImageVector by lazy {
        buildIcon("DpadDown") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.0f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12.0f, 5.2f)
                lineTo(12.0f, 18.6f)
                moveTo(7.2f, 13.8f)
                lineTo(12.0f, 18.6f)
                lineTo(16.8f, 13.8f)
            }
        }
    }

    val DpadLeft: ImageVector by lazy {
        buildIcon("DpadLeft") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.0f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(18.8f, 12.0f)
                lineTo(5.4f, 12.0f)
                moveTo(10.2f, 7.2f)
                lineTo(5.4f, 12.0f)
                lineTo(10.2f, 16.8f)
            }
        }
    }

    val DpadRight: ImageVector by lazy {
        buildIcon("DpadRight") {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.0f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(5.2f, 12.0f)
                lineTo(18.6f, 12.0f)
                moveTo(13.8f, 7.2f)
                lineTo(18.6f, 12.0f)
                lineTo(13.8f, 16.8f)
            }
        }
    }
}
