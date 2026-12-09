package com.pico.ps5stream.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.icons.PicoIcons
import com.pico.spatial.ui.design.icons.filled.Controller
import com.pico.spatial.ui.design.icons.filled.Game
import com.pico.spatial.ui.design.icons.filled.Settings
import com.pico.spatial.ui.design.icons.outlined.ArrowEllipse
import com.pico.spatial.ui.design.icons.outlined.ArrowLeft
import com.pico.spatial.ui.design.icons.outlined.ArrowOutsideRight
import com.pico.spatial.ui.design.icons.outlined.Cloud
import com.pico.spatial.ui.design.icons.outlined.Delete
import com.pico.spatial.ui.design.icons.outlined.Info
import com.pico.spatial.ui.design.icons.outlined.Panoramic
import com.pico.spatial.ui.design.icons.outlined.Parameter
import com.pico.spatial.ui.design.icons.outlined.PlayerPlay
import com.pico.spatial.ui.design.icons.outlined.Plus
import com.pico.spatial.ui.design.icons.outlined.Tv
import com.pico.spatial.ui.design.icons.outlined.Wifi

/**
 * Unified UI iconography backed primarily by official PICO OS 6 SpatialUI [PicoIcons]
 * with crisp minimal fallbacks only for glyphs absent from the platform set.
 */
internal object SpatialIcons {
    private val strokeBrush = SolidColor(Color.White)

    private fun icon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply(block).build()

    private fun ImageVector.Builder.strokePath(
        width: Float = 1.9f,
        block: PathBuilder.() -> Unit
    ) {
        path(
            stroke = strokeBrush,
            strokeLineWidth = width,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = block
        )
    }

    val Console: ImageVector get() = PicoIcons.Outlined.Tv
    val Cinema: ImageVector get() = PicoIcons.Outlined.Panoramic
    val Sliders: ImageVector get() = PicoIcons.Outlined.Parameter
    val Gamepad: ImageVector get() = PicoIcons.Filled.Controller
    val PlusPair: ImageVector get() = PicoIcons.Outlined.Plus
    val Cloud: ImageVector get() = PicoIcons.Outlined.Cloud
    val Refresh: ImageVector get() = PicoIcons.Outlined.ArrowEllipse
    val Play: ImageVector get() = PicoIcons.Outlined.PlayerPlay
    val Exit: ImageVector get() = PicoIcons.Outlined.ArrowOutsideRight
    val Trash: ImageVector get() = PicoIcons.Outlined.Delete
    val Info: ImageVector get() = PicoIcons.Outlined.Info
    val Wifi: ImageVector get() = PicoIcons.Outlined.Wifi
    val Settings: ImageVector get() = PicoIcons.Filled.Settings
    val Back: ImageVector get() = PicoIcons.Outlined.ArrowLeft
    val Dpad: ImageVector get() = PicoIcons.Filled.Game

    val Power: ImageVector by lazy {
        icon("Power") {
            strokePath {
                moveTo(12f, 3.2f); lineTo(12f, 11.2f)
                moveTo(16.8f, 6.4f)
                arcTo(7.4f, 7.4f, 0f, true, true, 7.2f, 6.4f)
            }
        }
    }

    val Close: ImageVector by lazy {
        icon("Close") {
            strokePath {
                moveTo(6.5f, 6.5f); lineTo(17.5f, 17.5f)
                moveTo(17.5f, 6.5f); lineTo(6.5f, 17.5f)
            }
        }
    }

    val Sparkles: ImageVector by lazy {
        icon("Sparkles") {
            strokePath {
                moveTo(12f, 3.5f); lineTo(13.8f, 9.2f); lineTo(19.5f, 11f)
                lineTo(13.8f, 12.8f); lineTo(12f, 18.5f); lineTo(10.2f, 12.8f)
                lineTo(4.5f, 11f); lineTo(10.2f, 9.2f); close()
            }
        }
    }
}
