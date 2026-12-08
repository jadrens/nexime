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

internal val keyboardIconPasteAction: ImageVector by lazy {
    buildKeyboardVectorIcon("PasteAction") {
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

internal val keyboardIconSwapHoriz: ImageVector by lazy {
    buildKeyboardVectorIcon("SwapHoriz") {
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

internal val keyboardIconDpadUp: ImageVector by lazy {
    buildKeyboardVectorIcon("DpadUp") {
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

internal val keyboardIconDpadDown: ImageVector by lazy {
    buildKeyboardVectorIcon("DpadDown") {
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

internal val keyboardIconDpadLeft: ImageVector by lazy {
    buildKeyboardVectorIcon("DpadLeft") {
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

internal val keyboardIconDpadRight: ImageVector by lazy {
    buildKeyboardVectorIcon("DpadRight") {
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

internal val keyboardIconCloseX: ImageVector by lazy {
    buildKeyboardVectorIcon("CloseX") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2.0f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(6.5f, 6.5f)
            lineTo(17.5f, 17.5f)
            moveTo(17.5f, 6.5f)
            lineTo(6.5f, 17.5f)
        }
    }
}

internal val keyboardIconArrowBack: ImageVector by lazy {
    buildKeyboardVectorIcon("ArrowBack", autoMirror = true) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2.0f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(19.0f, 12.0f)
            lineTo(5.4f, 12.0f)
            moveTo(11.0f, 6.4f)
            lineTo(5.4f, 12.0f)
            lineTo(11.0f, 17.6f)
        }
    }
}

internal val keyboardIconKeyboardHide: ImageVector by lazy {
    buildKeyboardVectorIcon("KeyboardHide") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addRoundedSquare(3.2f, 3.8f, 20.8f, 14.6f, 2.0f)
            moveTo(6.8f, 7.6f)
            lineTo(8.4f, 7.6f)
            moveTo(11.2f, 7.6f)
            lineTo(12.8f, 7.6f)
            moveTo(15.6f, 7.6f)
            lineTo(17.2f, 7.6f)
            moveTo(8.2f, 11.2f)
            lineTo(15.8f, 11.2f)
            // Downward hide chevron
            moveTo(9.0f, 17.6f)
            lineTo(12.0f, 20.6f)
            lineTo(15.0f, 17.6f)
        }
    }
}

internal val keyboardIconKeyboardReturn: ImageVector by lazy {
    buildKeyboardVectorIcon("KeyboardReturn") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addRoundedSquare(3.0f, 5.4f, 21.0f, 18.6f, 2.2f)
            moveTo(6.6f, 9.6f)
            lineTo(8.0f, 9.6f)
            moveTo(11.3f, 9.6f)
            lineTo(12.7f, 9.6f)
            moveTo(16.0f, 9.6f)
            lineTo(17.4f, 9.6f)
            moveTo(6.6f, 12.6f)
            lineTo(8.0f, 12.6f)
            moveTo(11.3f, 12.6f)
            lineTo(12.7f, 12.6f)
            moveTo(16.0f, 12.6f)
            lineTo(17.4f, 12.6f)
            moveTo(8.4f, 15.6f)
            lineTo(15.6f, 15.6f)
        }
    }
}

internal val keyboardIconResetUndo: ImageVector by lazy {
    buildKeyboardVectorIcon("ResetUndo") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Counter-clockwise arc arrow
            moveTo(5.5f, 8.6f)
            lineTo(5.5f, 4.4f)
            moveTo(5.5f, 8.6f)
            lineTo(9.7f, 8.6f)
            moveTo(5.8f, 8.4f)
            curveTo(7.3f, 5.6f, 10.6f, 4.2f, 13.8f, 5.0f)
            curveTo(17.4f, 5.9f, 19.6f, 9.4f, 18.8f, 13.0f)
            curveTo(18.0f, 16.6f, 14.5f, 19.0f, 10.9f, 18.5f)
            curveTo(8.2f, 18.1f, 6.0f, 16.2f, 5.3f, 13.6f)
        }
    }
}

internal val keyboardIconPlusAdd: ImageVector by lazy {
    buildKeyboardVectorIcon("PlusAdd") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2.0f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(12.0f, 5.2f)
            lineTo(12.0f, 18.8f)
            moveTo(5.2f, 12.0f)
            lineTo(18.8f, 12.0f)
        }
    }
}

internal val keyboardIconMinusIcon: ImageVector by lazy {
    buildKeyboardVectorIcon("MinusIcon") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2.0f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(5.6f, 12.0f)
            lineTo(18.4f, 12.0f)
        }
    }
}

internal val keyboardIconCopyIcon: ImageVector by lazy {
    buildKeyboardVectorIcon("CopyIcon") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addRoundedSquare(8.4f, 7.6f, 19.2f, 20.2f, 2.0f)
            moveTo(15.4f, 7.4f)
            lineTo(15.4f, 5.6f)
            quadTo(15.4f, 3.8f, 13.6f, 3.8f)
            lineTo(6.6f, 3.8f)
            quadTo(4.8f, 3.8f, 4.8f, 5.6f)
            lineTo(4.8f, 14.6f)
            quadTo(4.8f, 16.4f, 6.6f, 16.4f)
            lineTo(8.2f, 16.4f)
        }
    }
}

internal val keyboardIconCutIcon: ImageVector by lazy {
    buildKeyboardVectorIcon("CutIcon") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addCirclePath(6.8f, 7.2f, 2.6f)
            addCirclePath(6.8f, 16.8f, 2.6f)
            moveTo(9.0f, 8.6f)
            lineTo(19.4f, 17.6f)
            moveTo(9.0f, 15.4f)
            lineTo(19.4f, 6.4f)
        }
    }
}

internal val keyboardIconSelectAllIcon: ImageVector by lazy {
    buildKeyboardVectorIcon("SelectAllIcon") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Top-left corner
            moveTo(4.2f, 7.4f)
            lineTo(4.2f, 4.2f)
            lineTo(7.4f, 4.2f)
            // Top-right corner
            moveTo(16.6f, 4.2f)
            lineTo(19.8f, 4.2f)
            lineTo(19.8f, 7.4f)
            // Bottom-right corner
            moveTo(19.8f, 16.6f)
            lineTo(19.8f, 19.8f)
            lineTo(16.6f, 19.8f)
            // Bottom-left corner
            moveTo(7.4f, 19.8f)
            lineTo(4.2f, 19.8f)
            lineTo(4.2f, 16.6f)
            // Edge dashes
            moveTo(10.6f, 4.2f)
            lineTo(13.4f, 4.2f)
            moveTo(10.6f, 19.8f)
            lineTo(13.4f, 19.8f)
            moveTo(4.2f, 10.6f)
            lineTo(4.2f, 13.4f)
            moveTo(19.8f, 10.6f)
            lineTo(19.8f, 13.4f)
        }
        path(fill = SolidColor(Color.Black)) {
            addRoundedSquare(8.4f, 8.4f, 15.6f, 15.6f, 1.4f)
        }
    }
}

internal val keyboardIconTextSelectHandle: ImageVector by lazy {
    buildKeyboardVectorIcon("TextSelectHandle") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            // Selection range vertical bars with bottom anchor droplets
            moveTo(7.5f, 5.0f)
            lineTo(7.5f, 14.5f)
            moveTo(16.5f, 5.0f)
            lineTo(16.5f, 14.5f)
            moveTo(7.5f, 9.6f)
            lineTo(16.5f, 9.6f)
        }
        path(fill = SolidColor(Color.Black)) {
            addCirclePath(7.5f, 17.5f, 2.2f)
            addCirclePath(16.5f, 17.5f, 2.2f)
        }
    }
}

internal val keyboardIconLineStart: ImageVector by lazy {
    buildKeyboardVectorIcon("LineStart", autoMirror = true) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(5.6f, 5.6f)
            lineTo(5.6f, 18.4f)
            moveTo(18.6f, 12.0f)
            lineTo(9.4f, 12.0f)
            moveTo(13.4f, 8.0f)
            lineTo(9.4f, 12.0f)
            lineTo(13.4f, 16.0f)
        }
    }
}

internal val keyboardIconLineEnd: ImageVector by lazy {
    buildKeyboardVectorIcon("LineEnd", autoMirror = true) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(18.4f, 5.6f)
            lineTo(18.4f, 18.4f)
            moveTo(5.4f, 12.0f)
            lineTo(14.6f, 12.0f)
            moveTo(10.6f, 8.0f)
            lineTo(14.6f, 12.0f)
            lineTo(10.6f, 16.0f)
        }
    }
}

internal val keyboardIconImagePhoto: ImageVector by lazy {
    buildKeyboardVectorIcon("ImagePhoto") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addRoundedSquare(3.8f, 4.4f, 20.2f, 19.6f, 2.4f)
            moveTo(4.4f, 16.4f)
            lineTo(9.2f, 11.6f)
            lineTo(13.0f, 15.2f)
            lineTo(15.8f, 12.6f)
            lineTo(19.6f, 16.4f)
        }
        path(fill = SolidColor(Color.Black)) {
            addCirclePath(9.0f, 8.6f, 1.3f)
        }
    }
}

internal val keyboardIconCameraCapture: ImageVector by lazy {
    buildKeyboardVectorIcon("CameraCapture") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(4.0f, 8.2f)
            quadTo(4.0f, 6.6f, 5.6f, 6.6f)
            lineTo(8.0f, 6.6f)
            lineTo(9.4f, 4.6f)
            lineTo(14.6f, 4.6f)
            lineTo(16.0f, 6.6f)
            lineTo(18.4f, 6.6f)
            quadTo(20.0f, 6.6f, 20.0f, 8.2f)
            lineTo(20.0f, 17.6f)
            quadTo(20.0f, 19.2f, 18.4f, 19.2f)
            lineTo(5.6f, 19.2f)
            quadTo(4.0f, 19.2f, 4.0f, 17.6f)
            close()
            addCirclePath(12.0f, 12.8f, 3.2f)
        }
    }
}

internal val keyboardIconResizeWidth: ImageVector by lazy {
    buildKeyboardVectorIcon("ResizeWidth") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(3.8f, 5.0f)
            lineTo(3.8f, 19.0f)
            moveTo(20.2f, 5.0f)
            lineTo(20.2f, 19.0f)
            moveTo(6.8f, 12.0f)
            lineTo(17.2f, 12.0f)
            moveTo(9.6f, 9.2f)
            lineTo(6.8f, 12.0f)
            lineTo(9.6f, 14.8f)
            moveTo(14.4f, 9.2f)
            lineTo(17.2f, 12.0f)
            lineTo(14.4f, 14.8f)
        }
    }
}

internal val keyboardIconBottomPadding: ImageVector by lazy {
    buildKeyboardVectorIcon("BottomPadding") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addRoundedSquare(4.2f, 4.2f, 19.8f, 12.6f, 2.0f)
            moveTo(4.2f, 20.0f)
            lineTo(19.8f, 20.0f)
            moveTo(12.0f, 17.4f)
            lineTo(12.0f, 14.4f)
            moveTo(9.6f, 16.4f)
            lineTo(12.0f, 14.2f)
            lineTo(14.4f, 16.4f)
        }
    }
}

internal val keyboardIconNavBarInset: ImageVector by lazy {
    buildKeyboardVectorIcon("NavBarInset") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addRoundedSquare(4.4f, 3.6f, 19.6f, 20.4f, 2.4f)
            moveTo(8.5f, 17.6f)
            lineTo(15.5f, 17.6f)
            moveTo(12.0f, 14.0f)
            lineTo(12.0f, 8.2f)
            moveTo(9.4f, 10.8f)
            lineTo(12.0f, 8.2f)
            lineTo(14.6f, 10.8f)
        }
    }
}

internal val keyboardIconSunLight: ImageVector by lazy {
    buildKeyboardVectorIcon("SunLight") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addCirclePath(12.0f, 12.0f, 4.0f)
            moveTo(12.0f, 3.2f)
            lineTo(12.0f, 5.2f)
            moveTo(12.0f, 18.8f)
            lineTo(12.0f, 20.8f)
            moveTo(3.2f, 12.0f)
            lineTo(5.2f, 12.0f)
            moveTo(18.8f, 12.0f)
            lineTo(20.8f, 12.0f)
            moveTo(5.8f, 5.8f)
            lineTo(7.2f, 7.2f)
            moveTo(16.8f, 16.8f)
            lineTo(18.2f, 18.2f)
            moveTo(18.2f, 5.8f)
            lineTo(16.8f, 7.2f)
            moveTo(7.2f, 16.8f)
            lineTo(5.8f, 18.2f)
        }
    }
}

internal val keyboardIconMoonDark: ImageVector by lazy {
    buildKeyboardVectorIcon("MoonDark") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(19.2f, 14.8f)
            curveTo(17.9f, 17.8f, 14.9f, 19.8f, 11.4f, 19.6f)
            curveTo(7.2f, 19.3f, 4.0f, 15.8f, 4.2f, 11.6f)
            curveTo(4.4f, 7.8f, 7.2f, 4.8f, 10.9f, 4.2f)
            curveTo(9.4f, 6.4f, 9.6f, 9.5f, 11.5f, 11.5f)
            curveTo(13.5f, 13.6f, 16.7f, 14.9f, 19.2f, 14.8f)
            close()
        }
    }
}

internal val keyboardIconAutoTheme: ImageVector by lazy {
    buildKeyboardVectorIcon("AutoTheme") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addCirclePath(12.0f, 12.0f, 8.2f)
        }
        path(fill = SolidColor(Color.Black)) {
            moveTo(12.0f, 4.0f)
            arcTo(8.0f, 8.0f, 0f, isMoreThanHalf = false, isPositiveArc = true, 12.0f, 20.0f)
            close()
        }
    }
}

internal val keyboardIconSparkleAi: ImageVector by lazy {
    buildKeyboardVectorIcon("SparkleAi") {
        path(fill = SolidColor(Color.Black)) {
            moveTo(12.0f, 3.0f)
            quadTo(13.2f, 10.8f, 21.0f, 12.0f)
            quadTo(13.2f, 13.2f, 12.0f, 21.0f)
            quadTo(10.8f, 13.2f, 3.0f, 12.0f)
            quadTo(10.8f, 10.8f, 12.0f, 3.0f)
            close()
        }
    }
}

internal val keyboardIconDictBook: ImageVector by lazy {
    buildKeyboardVectorIcon("DictBook") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(6.2f, 4.0f)
            lineTo(18.6f, 4.0f)
            quadTo(19.6f, 4.0f, 19.6f, 5.0f)
            lineTo(19.6f, 19.0f)
            quadTo(19.6f, 20.0f, 18.6f, 20.0f)
            lineTo(6.8f, 20.0f)
            quadTo(4.6f, 20.0f, 4.6f, 17.8f)
            lineTo(4.6f, 5.8f)
            quadTo(4.6f, 4.0f, 6.2f, 4.0f)
            close()
            moveTo(8.6f, 4.0f)
            lineTo(8.6f, 20.0f)
            moveTo(11.6f, 8.8f)
            lineTo(16.6f, 8.8f)
            moveTo(11.6f, 12.4f)
            lineTo(15.4f, 12.4f)
        }
    }
}

internal val keyboardIconUploadImport: ImageVector by lazy {
    buildKeyboardVectorIcon("UploadImport") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(12.0f, 15.2f)
            lineTo(12.0f, 4.6f)
            moveTo(8.0f, 8.6f)
            lineTo(12.0f, 4.6f)
            lineTo(16.0f, 8.6f)
            moveTo(4.6f, 14.8f)
            lineTo(4.6f, 18.0f)
            quadTo(4.6f, 19.6f, 6.2f, 19.6f)
            lineTo(17.8f, 19.6f)
            quadTo(19.4f, 19.6f, 19.4f, 18.0f)
            lineTo(19.4f, 14.8f)
        }
    }
}

internal val keyboardIconVibrateHaptic: ImageVector by lazy {
    buildKeyboardVectorIcon("VibrateHaptic") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addRoundedSquare(8.0f, 4.2f, 16.0f, 19.8f, 1.8f)
            moveTo(4.8f, 8.2f)
            lineTo(4.8f, 15.8f)
            moveTo(2.4f, 10.2f)
            lineTo(2.4f, 13.8f)
            moveTo(19.2f, 8.2f)
            lineTo(19.2f, 15.8f)
            moveTo(21.6f, 10.2f)
            lineTo(21.6f, 13.8f)
        }
    }
}

internal val keyboardIconNumberRowIcon: ImageVector by lazy {
    buildKeyboardVectorIcon("NumberRowIcon") {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            addRoundedSquare(3.4f, 5.2f, 20.6f, 18.8f, 2.2f)
            moveTo(3.4f, 10.6f)
            lineTo(20.6f, 10.6f)
            moveTo(7.4f, 7.9f)
            lineTo(7.4f, 7.95f)
            moveTo(12.0f, 7.9f)
            lineTo(12.0f, 7.95f)
            moveTo(16.6f, 7.9f)
            lineTo(16.6f, 7.95f)
            moveTo(8.0f, 15.0f)
            lineTo(16.0f, 15.0f)
        }
    }
}
