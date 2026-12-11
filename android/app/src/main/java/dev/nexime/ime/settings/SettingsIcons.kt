package dev.nexime.ime

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path

internal object SettingsIcons {
    val Palette by lazy {
        outline("SettingsPalette") {
            moveTo(12f, 21f)
            curveTo(7f, 21f, 3f, 17f, 3f, 12f)
            curveTo(3f, 7f, 7f, 3f, 12f, 3f)
            curveTo(17f, 3f, 21f, 6.5f, 21f, 11f)
            curveTo(21f, 13.5f, 19.5f, 15f, 17f, 15f)
            horizontalLineTo(15f)
            curveTo(13.5f, 15f, 13f, 16.5f, 14f, 18f)
            curveTo(15f, 19.5f, 14f, 21f, 12f, 21f)
            close()
            addCirclePath(7f, 12f, 0.35f)
            addCirclePath(9.5f, 7.8f, 0.35f)
            addCirclePath(14.3f, 7f, 0.35f)
            addCirclePath(18f, 10.2f, 0.35f)
        }
    }

    val Microphone by lazy {
        outline("SettingsMicrophone") {
            addRoundedSquare(9f, 3f, 15f, 14f, 3f)
            moveTo(5.5f, 11f)
            curveTo(5.5f, 14.8f, 8.3f, 17.5f, 12f, 17.5f)
            curveTo(15.7f, 17.5f, 18.5f, 14.8f, 18.5f, 11f)
            moveTo(12f, 17.5f)
            verticalLineTo(21f)
            moveTo(8.5f, 21f)
            horizontalLineTo(15.5f)
        }
    }

    val Layout by lazy {
        outline("SettingsLayout") {
            addRoundedSquare(2.5f, 5f, 21.5f, 19f, 2f)
            for (x in listOf(6.5f, 12f, 17.5f)) {
                moveTo(x, 9.5f)
                horizontalLineTo(x + 0.5f)
            }
            moveTo(7f, 14.5f)
            horizontalLineTo(17f)
        }
    }

    val Keypad by lazy {
        outline("SettingsKeypad") {
            addRoundedSquare(3f, 3f, 21f, 21f, 2f)
            for (line in listOf(9f, 15f)) {
                moveTo(3f, line)
                horizontalLineTo(21f)
                moveTo(line, 3f)
                verticalLineTo(21f)
            }
        }
    }

    val Sound by lazy {
        outline("SettingsSound") {
            moveTo(3f, 9f)
            horizontalLineTo(7f)
            lineTo(12f, 5f)
            verticalLineTo(19f)
            lineTo(7f, 15f)
            horizontalLineTo(3f)
            close()
            moveTo(16f, 9f)
            quadTo(19f, 12f, 16f, 15f)
            moveTo(19f, 6.5f)
            quadTo(24f, 12f, 19f, 17.5f)
        }
    }

    val Sparkle by lazy {
        outline("SettingsSparkle") {
            moveTo(12f, 3f)
            lineTo(14.5f, 9.5f)
            lineTo(21f, 12f)
            lineTo(14.5f, 14.5f)
            lineTo(12f, 21f)
            lineTo(9.5f, 14.5f)
            lineTo(3f, 12f)
            lineTo(9.5f, 9.5f)
            close()
        }
    }

    private fun outline(name: String, draw: PathBuilder.() -> Unit): ImageVector =
        buildKeyboardVectorIcon(name) {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = draw
            )
        }
}
