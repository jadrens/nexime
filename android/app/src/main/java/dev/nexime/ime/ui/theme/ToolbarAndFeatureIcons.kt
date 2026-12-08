package dev.nexime.ime

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal val keyboardIconTuneSliders: ImageVector by lazy {
    buildKeyboardVectorIcon("TuneSliders") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(4.0f, 7.5f)
            lineTo(11.0f, 7.5f)
            moveTo(16.0f, 7.5f)
            lineTo(20.0f, 7.5f)
            addCirclePath(13.5f, 7.5f, 2.3f)

            moveTo(4.0f, 16.5f)
            lineTo(8.0f, 16.5f)
            moveTo(13.0f, 16.5f)
            lineTo(20.0f, 16.5f)
            addCirclePath(10.5f, 16.5f, 2.3f)
        }
    }
}

internal val keyboardIconSpellCheck: ImageVector by lazy {
    buildKeyboardVectorIcon("SpellCheck") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(4.6f, 14.6f)
            lineTo(8.8f, 4.6f)
            lineTo(13.0f, 14.6f)
            moveTo(6.1f, 11.4f)
            lineTo(11.5f, 11.4f)

            moveTo(11.8f, 17.6f)
            lineTo(14.5f, 20.0f)
            lineTo(20.2f, 13.6f)
        }
    }
}

internal val keyboardIconInlineText: ImageVector by lazy {
    buildKeyboardVectorIcon("InlineText") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(5.0f, 18.6f)
            lineTo(19.0f, 18.6f)
            moveTo(6.6f, 14.2f)
            lineTo(10.2f, 5.4f)
            lineTo(13.8f, 14.2f)
            moveTo(7.9f, 11.4f)
            lineTo(12.5f, 11.4f)
            moveTo(17.4f, 5.4f)
            lineTo(17.4f, 14.6f)
        }
    }
}

internal val keyboardIconSingleCharFilter: ImageVector by lazy {
    buildKeyboardVectorIcon("SingleCharFilter") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addRoundedSquare(4.2f, 4.2f, 19.8f, 19.8f, 3.0f)
            // Minimalist "一/字" single-grid center cross
            moveTo(8.2f, 9.2f)
            lineTo(15.8f, 9.2f)
            moveTo(12.0f, 9.2f)
            lineTo(12.0f, 16.4f)
            moveTo(8.8f, 13.0f)
            lineTo(15.2f, 13.0f)
        }
    }
}

internal val keyboardIconStarCommon: ImageVector by lazy {
    buildKeyboardVectorIcon("StarCommon") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(12.0f, 3.8f)
            lineTo(14.5f, 9.0f)
            lineTo(20.2f, 9.8f)
            lineTo(16.0f, 13.8f)
            lineTo(17.0f, 19.5f)
            lineTo(12.0f, 16.8f)
            lineTo(7.0f, 19.5f)
            lineTo(8.0f, 13.8f)
            lineTo(3.8f, 9.8f)
            lineTo(9.5f, 9.0f)
            close()
        }
    }
}

internal val keyboardIconKaomojiFace: ImageVector by lazy {
    buildKeyboardVectorIcon("KaomojiFace") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Left bracket (
            moveTo(5.6f, 6.2f)
            curveTo(3.4f, 9.2f, 3.4f, 14.8f, 5.6f, 17.8f)
            // Right bracket )
            moveTo(18.4f, 6.2f)
            curveTo(20.6f, 9.2f, 20.6f, 14.8f, 18.4f, 17.8f)
            // Happy ^ ^ eyes
            moveTo(7.6f, 11.4f)
            lineTo(9.2f, 9.2f)
            lineTo(10.8f, 11.4f)
            moveTo(13.2f, 11.4f)
            lineTo(14.8f, 9.2f)
            lineTo(16.4f, 11.4f)
            // Small smile
            moveTo(10.6f, 15.0f)
            curveTo(11.3f, 16.0f, 12.7f, 16.0f, 13.4f, 15.0f)
        }
    }
}

internal val keyboardIconCheckCircle: ImageVector by lazy {
    buildKeyboardVectorIcon("CheckCircle") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addCirclePath(12.0f, 12.0f, 8.6f)
            moveTo(8.2f, 12.2f)
            lineTo(10.8f, 14.8f)
            lineTo(16.0f, 9.4f)
        }
    }
}

internal val keyboardIconMic: ImageVector by lazy {
    buildKeyboardVectorIcon("Mic") {
        // Pill microphone capsule
        path(fill = SolidColor(Color.Black)) {
            addRoundedSquare(8.8f, 3.0f, 15.2f, 14.0f, 3.2f)
        }
        // U-cradle, stem, and horizontal base
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(5.6f, 11.4f)
            arcTo(
                horizontalEllipseRadius = 6.4f,
                verticalEllipseRadius = 6.2f,
                theta = 0f,
                isMoreThanHalf = false,
                isPositiveArc = false,
                x1 = 18.4f,
                y1 = 11.4f
            )
            moveTo(12.0f, 17.6f)
            lineTo(12.0f, 20.6f)
            moveTo(8.6f, 20.6f)
            lineTo(15.4f, 20.6f)
        }
    }
}

internal val keyboardIconMicOff: ImageVector by lazy {
    buildKeyboardVectorIcon("MicOff") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Upper capsule silhouette
            moveTo(9.0f, 6.2f)
            arcTo(3.0f, 3.0f, 0f, isMoreThanHalf = false, isPositiveArc = true, 15.0f, 6.2f)
            lineTo(15.0f, 10.6f)
            // Lower left cradle arc
            moveTo(5.8f, 11.4f)
            arcTo(6.2f, 6.0f, 0f, isMoreThanHalf = false, isPositiveArc = false, 15.8f, 16.0f)
            // Stem & base
            moveTo(12.0f, 17.4f)
            lineTo(12.0f, 20.5f)
            moveTo(8.8f, 20.5f)
            lineTo(15.2f, 20.5f)
            // Clean diagonal slash
            moveTo(4.2f, 4.2f)
            lineTo(19.8f, 19.8f)
        }
    }
}

internal val keyboardIconStopSquare: ImageVector by lazy {
    buildKeyboardVectorIcon("StopSquare") {
        path(fill = SolidColor(Color.Black)) {
            addRoundedSquare(6.2f, 6.2f, 17.8f, 17.8f, 2.8f)
        }
    }
}

/** Classic Material 3 Incognito hat + brim + round glasses icon. */
internal val keyboardIconIncognito: ImageVector by lazy {
    buildKeyboardVectorIcon("Incognito") {
        // Hat crown
        path(fill = SolidColor(Color.Black)) {
            moveTo(7.4f, 10.6f)
            lineTo(9.0f, 5.2f)
            quadTo(9.35f, 4.1f, 10.5f, 4.4f)
            lineTo(12.0f, 4.85f)
            lineTo(13.5f, 4.4f)
            quadTo(14.65f, 4.1f, 15.0f, 5.2f)
            lineTo(16.6f, 10.6f)
            close()
        }
        // Hat brim + glasses lenses + nose bridge
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(3.2f, 11.4f)
            lineTo(20.8f, 11.4f)
            addCirclePath(8.1f, 16.4f, 2.65f)
            addCirclePath(15.9f, 16.4f, 2.65f)
            moveTo(10.75f, 16.0f)
            quadTo(12.0f, 15.1f, 13.25f, 16.0f)
        }
    }
}

/** Curved left arrow for Undo actions. */
internal val keyboardIconUndo: ImageVector by lazy {
    buildKeyboardVectorIcon("Undo", autoMirror = true) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.95f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(9.0f, 6.2f)
            lineTo(4.6f, 10.6f)
            lineTo(9.0f, 15.0f)
            moveTo(5.0f, 10.6f)
            lineTo(14.2f, 10.6f)
            curveTo(17.5f, 10.6f, 19.6f, 12.6f, 19.6f, 15.4f)
            curveTo(19.6f, 17.6f, 18.0f, 19.2f, 15.6f, 19.2f)
            lineTo(12.8f, 19.2f)
        }
    }
}

/** Curved right arrow for Redo actions. */
internal val keyboardIconRedo: ImageVector by lazy {
    buildKeyboardVectorIcon("Redo", autoMirror = true) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.95f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(15.0f, 6.2f)
            lineTo(19.4f, 10.6f)
            lineTo(15.0f, 15.0f)
            moveTo(19.0f, 10.6f)
            lineTo(9.8f, 10.6f)
            curveTo(6.5f, 10.6f, 4.4f, 12.6f, 4.4f, 15.4f)
            curveTo(4.4f, 17.6f, 6.0f, 19.2f, 8.4f, 19.2f)
            lineTo(11.2f, 19.2f)
        }
    }
}

/** Left-bar arrow (`|<-`) for `IME_ACTION_PREVIOUS`. */
internal val keyboardIconActionPrevious: ImageVector by lazy {
    buildKeyboardVectorIcon("ActionPrevious", autoMirror = true) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2.0f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(5.2f, 6.0f)
            lineTo(5.2f, 18.0f)
            moveTo(19.0f, 12.0f)
            lineTo(9.2f, 12.0f)
            moveTo(13.4f, 7.8f)
            lineTo(9.2f, 12.0f)
            lineTo(13.4f, 16.2f)
        }
    }
}

/** Right-bar arrow (`->|`) for `IME_ACTION_NEXT`, distinct from `ArrowForward` (`->`) for GO. */
internal val keyboardIconActionNext: ImageVector by lazy {
    buildKeyboardVectorIcon("ActionNext", autoMirror = true) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2.0f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(18.8f, 6.0f)
            lineTo(18.8f, 18.0f)
            moveTo(5.0f, 12.0f)
            lineTo(14.8f, 12.0f)
            moveTo(10.6f, 7.8f)
            lineTo(14.8f, 12.0f)
            lineTo(10.6f, 16.2f)
        }
    }
}

/** Floating / PiP keyboard window icon. */
internal val keyboardIconFloatingMode: ImageVector by lazy {
    buildKeyboardVectorIcon("FloatingMode") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addRoundedSquare(3.2f, 4.4f, 20.8f, 19.6f, 2.2f)
            moveTo(6.4f, 7.6f)
            lineTo(9.4f, 10.6f)
            moveTo(7.0f, 10.6f)
            lineTo(9.4f, 10.6f)
            lineTo(9.4f, 8.2f)
        }
        path(fill = SolidColor(Color.Black)) {
            addRoundedSquare(10.8f, 11.4f, 18.4f, 17.4f, 1.5f)
        }
    }
}

/** Restore / rewind icon for Undo/Restore suggestion chips. */
internal val keyboardIconRestore: ImageVector by lazy {
    buildKeyboardVectorIcon("Restore") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(4.6f, 9.2f)
            lineTo(4.6f, 4.8f)
            moveTo(4.6f, 9.2f)
            lineTo(9.0f, 9.2f)
            moveTo(5.1f, 8.8f)
            curveTo(6.6f, 5.7f, 10.1f, 4.0f, 13.7f, 4.8f)
            curveTo(17.6f, 5.7f, 20.1f, 9.5f, 19.2f, 13.4f)
            curveTo(18.3f, 17.3f, 14.5f, 19.8f, 10.6f, 19.0f)
            curveTo(7.8f, 18.4f, 5.7f, 16.4f, 4.9f, 13.8f)
        }
        path(fill = SolidColor(Color.Black)) {
            addCirclePath(12.2f, 12.0f, 1.8f)
        }
    }
}

/** Clock history icon for Restore / History chips. */
internal val keyboardIconHistory: ImageVector by lazy {
    buildKeyboardVectorIcon("History") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(4.6f, 9.2f)
            lineTo(4.6f, 4.8f)
            moveTo(4.6f, 9.2f)
            lineTo(9.0f, 9.2f)
            moveTo(5.1f, 8.8f)
            curveTo(6.6f, 5.7f, 10.1f, 4.0f, 13.7f, 4.8f)
            curveTo(17.6f, 5.7f, 20.1f, 9.5f, 19.2f, 13.4f)
            curveTo(18.3f, 17.3f, 14.5f, 19.8f, 10.6f, 19.0f)
            curveTo(7.8f, 18.4f, 5.7f, 16.4f, 4.9f, 13.8f)
            // Clock hands
            moveTo(12.2f, 8.0f)
            lineTo(12.2f, 12.2f)
            lineTo(15.2f, 14.0f)
        }
    }
}

/** Multi-select checklist icon for clipboard batch selection mode. */
internal val keyboardIconSelectMultiple: ImageVector by lazy {
    buildKeyboardVectorIcon("SelectMultiple") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Top checkbox + line
            moveTo(4.2f, 7.6f)
            lineTo(6.0f, 9.4f)
            lineTo(9.2f, 6.0f)
            moveTo(11.6f, 7.8f)
            lineTo(19.8f, 7.8f)

            // Middle checkbox + line
            moveTo(4.2f, 13.2f)
            lineTo(6.0f, 15.0f)
            lineTo(9.2f, 11.6f)
            moveTo(11.6f, 13.4f)
            lineTo(19.8f, 13.4f)

            // Bottom checkbox + line
            addCirclePath(6.5f, 18.4f, 1.3f)
            moveTo(11.6f, 18.4f)
            lineTo(19.8f, 18.4f)
        }
    }
}

/** 3x3 rounded grid icon for T9 9-key mode. */
internal val keyboardIconGrid9: ImageVector by lazy {
    buildKeyboardVectorIcon("Grid9") {
        path(fill = SolidColor(Color.Black)) {
            val centers = listOf(6.2f, 12.0f, 17.8f)
            val half = 1.85f
            for (cy in centers) {
                for (cx in centers) {
                    addRoundedSquare(cx - half, cy - half, cx + half, cy + half, 0.9f)
                }
            }
        }
    }
}

/** Prohibition circle-slash icon for forget-word / block actions. */
internal val keyboardIconBlock: ImageVector by lazy {
    buildKeyboardVectorIcon("Block") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addCirclePath(12.0f, 12.0f, 8.4f)
            moveTo(6.1f, 6.1f)
            lineTo(17.9f, 17.9f)
        }
    }
}

/** Trash can with X inside for forget-word confirmation bar. */
internal val keyboardIconDeleteForever: ImageVector by lazy {
    buildKeyboardVectorIcon("DeleteForever") {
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

            // X mark inside the bin
            moveTo(9.8f, 10.8f)
            lineTo(14.2f, 15.2f)
            moveTo(14.2f, 10.8f)
            lineTo(9.8f, 15.2f)
        }
    }
}

/** Clean Material 3 `文 / A` translation icon for inline translator. */
internal val keyboardIconTranslate: ImageVector by lazy {
    buildKeyboardVectorIcon("Translate") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Stylized "文" on top-left
            moveTo(7.6f, 4.0f)
            lineTo(7.6f, 6.4f)
            moveTo(3.6f, 6.6f)
            lineTo(11.6f, 6.6f)
            moveTo(10.0f, 6.6f)
            quadTo(8.8f, 10.8f, 4.2f, 13.6f)
            moveTo(5.6f, 8.4f)
            quadTo(7.4f, 11.0f, 10.6f, 13.0f)

            // Crisp "A" on bottom-right
            moveTo(12.6f, 19.8f)
            lineTo(16.0f, 10.4f)
            lineTo(19.4f, 19.8f)
            moveTo(13.8f, 16.8f)
            lineTo(18.2f, 16.8f)
        }
    }
}

/** Pen / stylus drawing a flowing ink stroke for handwriting input. */
internal val keyboardIconHandwriting: ImageVector by lazy {
    buildKeyboardVectorIcon("Handwriting") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Angled stylus body
            moveTo(8.4f, 14.8f)
            lineTo(9.6f, 11.6f)
            lineTo(16.6f, 4.6f)
            quadTo(17.6f, 3.6f, 18.6f, 4.6f)
            lineTo(19.4f, 5.4f)
            quadTo(20.4f, 6.4f, 19.4f, 7.4f)
            lineTo(12.4f, 14.4f)
            close()
            // Stylus collar line
            moveTo(15.0f, 6.2f)
            lineTo(17.8f, 9.0f)
            // Flowing ink stroke underneath
            moveTo(3.8f, 19.0f)
            curveTo(6.0f, 16.4f, 8.4f, 16.4f, 10.6f, 18.4f)
            curveTo(12.8f, 20.4f, 15.8f, 19.8f, 20.0f, 18.6f)
        }
    }
}

/** Sparkle-A icon for Unicode fancy text / flower font mode. */
internal val keyboardIconFancyText: ImageVector by lazy {
    buildKeyboardVectorIcon("FancyText") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Stylized "A"
            moveTo(4.6f, 19.4f)
            lineTo(9.6f, 6.2f)
            lineTo(14.6f, 19.4f)
            moveTo(6.4f, 15.2f)
            lineTo(12.8f, 15.2f)
        }
        // Magic 4-point sparkle stars
        path(fill = SolidColor(Color.Black)) {
            moveTo(17.6f, 3.6f)
            quadTo(17.95f, 6.85f, 21.2f, 7.2f)
            quadTo(17.95f, 7.55f, 17.6f, 10.8f)
            quadTo(17.25f, 7.55f, 14.0f, 7.2f)
            quadTo(17.25f, 6.85f, 17.6f, 3.6f)
            close()

            moveTo(19.2f, 11.4f)
            quadTo(19.38f, 12.82f, 20.8f, 13.0f)
            quadTo(19.38f, 13.18f, 19.2f, 14.6f)
            quadTo(19.02f, 13.18f, 17.6f, 13.0f)
            quadTo(19.02f, 12.82f, 19.2f, 11.4f)
            close()
        }
    }
}

/** Speech bubble with text lines for Quick Phrases / canned replies panel. */
internal val keyboardIconQuickPhrases: ImageVector by lazy {
    buildKeyboardVectorIcon("QuickPhrases") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Speech bubble outline with bottom-left tail
            moveTo(4.0f, 19.8f)
            lineTo(4.0f, 6.4f)
            quadTo(4.0f, 4.4f, 6.0f, 4.4f)
            lineTo(18.0f, 4.4f)
            quadTo(20.0f, 4.4f, 20.0f, 6.4f)
            lineTo(20.0f, 14.4f)
            quadTo(20.0f, 16.4f, 18.0f, 16.4f)
            lineTo(7.8f, 16.4f)
            close()
            // Two phrase lines inside
            moveTo(7.6f, 8.8f)
            lineTo(16.4f, 8.8f)
            moveTo(7.6f, 12.4f)
            lineTo(13.6f, 12.4f)
        }
    }
}

/** Split-blocks burst icon for clipboard text-split / word segmentation. */
internal val keyboardIconBigBang: ImageVector by lazy {
    buildKeyboardVectorIcon("BigBang") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Left and right separated word chips
            addRoundedSquare(3.2f, 8.0f, 9.6f, 16.2f, 1.9f)
            addRoundedSquare(14.4f, 8.0f, 20.8f, 16.2f, 1.9f)
            // Center split line & top/bottom burst sparks
            moveTo(12.0f, 3.6f)
            lineTo(12.0f, 6.2f)
            moveTo(9.4f, 4.4f)
            lineTo(10.6f, 6.0f)
            moveTo(14.6f, 4.4f)
            lineTo(13.4f, 6.0f)
            moveTo(12.0f, 8.6f)
            lineTo(12.0f, 15.6f)
            moveTo(12.0f, 17.8f)
            lineTo(12.0f, 20.4f)
        }
    }
}

/** Calligraphy fountain-pen nib icon for 5-stroke Chinese input. */
internal val keyboardIconStrokePen: ImageVector by lazy {
    buildKeyboardVectorIcon("StrokePen") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Fountain nib body
            moveTo(12.0f, 3.4f)
            lineTo(17.4f, 10.6f)
            lineTo(15.2f, 16.8f)
            lineTo(8.8f, 16.8f)
            lineTo(6.6f, 10.6f)
            close()
            // Center slit & breather hole
            moveTo(12.0f, 3.8f)
            lineTo(12.0f, 10.6f)
            addCirclePath(12.0f, 12.1f, 1.35f)
            // Nib base collar
            addRoundedSquare(7.8f, 16.8f, 16.2f, 20.2f, 1.2f)
        }
    }
}

/** Diagonal outward arrows (`open_in_full`) for expanding long clipboard previews. */
internal val keyboardIconExpandOpen: ImageVector by lazy {
    buildKeyboardVectorIcon("ExpandOpen") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Top-right outward arrow
            moveTo(14.2f, 4.6f)
            lineTo(19.4f, 4.6f)
            lineTo(19.4f, 9.8f)
            moveTo(19.4f, 4.6f)
            lineTo(13.6f, 10.4f)

            // Bottom-left outward arrow
            moveTo(9.8f, 19.4f)
            lineTo(4.6f, 19.4f)
            lineTo(4.6f, 14.2f)
            moveTo(4.6f, 19.4f)
            lineTo(10.4f, 13.6f)
        }
    }
}

/** Crisp mathematical summation (∑) glyph for the LaTeX math formula keyboard. */
internal val keyboardIconLatexMath: ImageVector by lazy {
    buildKeyboardVectorIcon("LatexMath") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Classic serifed ∑ centered cleanly in 24x24 viewport
            moveTo(18.6f, 6.4f)
            lineTo(18.6f, 4.6f)
            lineTo(5.6f, 4.6f)
            lineTo(12.8f, 12.0f)
            lineTo(5.6f, 19.4f)
            lineTo(18.6f, 19.4f)
            lineTo(18.6f, 17.6f)
        }
    }
}

/** Two stacked horizontal candidate bars representing two-row async candidate mode. */
internal val keyboardIconTwoRowSplit: ImageVector by lazy {
    buildKeyboardVectorIcon("TwoRowSplit") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Top row bar (local candidates)
            addRoundedSquare(3.4f, 4.8f, 20.6f, 10.5f, 2.0f)
            moveTo(11.4f, 5.2f)
            lineTo(11.4f, 10.1f)
            // Bottom row bar (async cloud / AI candidates)
            addRoundedSquare(3.4f, 13.5f, 20.6f, 19.2f, 2.0f)
            moveTo(14.2f, 13.9f)
            lineTo(14.2f, 18.8f)
        }
    }
}

/** Distinct crisp "Abc" badge vector icon for English predictive/letter input mode (`en_input_mode`). */
internal val keyboardIconEnglishModeAbc: ImageVector by lazy {
    buildKeyboardVectorIcon("EnglishModeAbc") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Capital "A"
            moveTo(2.6f, 17.4f)
            lineTo(6.0f, 6.6f)
            lineTo(9.4f, 17.4f)
            moveTo(3.8f, 13.9f)
            lineTo(8.2f, 13.9f)

            // Lowercase "b"
            moveTo(11.4f, 6.4f)
            lineTo(11.4f, 17.4f)
            moveTo(11.4f, 12.2f)
            curveTo(11.4f, 10.3f, 15.8f, 10.3f, 15.8f, 13.9f)
            curveTo(15.8f, 17.5f, 11.4f, 17.5f, 11.4f, 15.6f)

            // Lowercase "c"
            moveTo(21.3f, 12.1f)
            curveTo(20.4f, 10.6f, 17.6f, 10.9f, 17.6f, 14.1f)
            curveTo(17.6f, 17.3f, 20.4f, 17.6f, 21.3f, 16.1f)
        }
    }
}

/** Crisp right-arrow-to-vertical-bar (`⇥`) vector icon for smart placeholder / LaTeX tab jump. */
internal val keyboardIconTabJump: ImageVector by lazy {
    buildKeyboardVectorIcon("TabJump", autoMirror = true) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.95f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(3.6f, 12.0f)
            lineTo(16.2f, 12.0f)
            moveTo(11.6f, 7.2f)
            lineTo(16.4f, 12.0f)
            lineTo(11.6f, 16.8f)
            moveTo(19.8f, 6.2f)
            lineTo(19.8f, 17.8f)
        }
    }
}
