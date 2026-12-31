package work.maister.polka

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

@Immutable
class Tones(val dark: Boolean, val ground: Color, val card: Color, val raised: Color, val ink: Color, val soft: Color, val accent: Color, val onAccent: Color, val bad: Color)

private val night = Tones(true, Color(0xFF0F1113), Color(0xFF1A1D21), Color(0xFF262A30), Color(0xFFECEAE6), Color(0xFF9DA1A8), Color(0xFFF0B45B), Color(0xFF241703), Color(0xFFFF9080))
private val day = Tones(false, Color(0xFFF7F5F1), Color(0xFFFFFFFF), Color(0xFFE9E5DD), Color(0xFF1B1C1E), Color(0xFF63666C), Color(0xFF8F5600), Color(0xFFFFFFFF), Color(0xFFB3261E))
val LocalTones = staticCompositionLocalOf { night }

@Composable
fun Look(content: @Composable () -> Unit) {
    val t = if (isSystemInDarkTheme()) night else day
    val base = if (t.dark) darkColorScheme() else lightColorScheme()
    MaterialTheme(base.copy(primary = t.accent, onPrimary = t.onAccent, background = t.ground, onBackground = t.ink, surface = t.ground, onSurface = t.ink,
        surfaceContainer = t.raised, surfaceContainerHigh = t.raised, surfaceContainerLow = t.card, onSurfaceVariant = t.soft, surfaceVariant = t.raised, error = t.bad)) {
        CompositionLocalProvider(LocalTones provides t, LocalContentColor provides t.ink,
            LocalTextSelectionColors provides TextSelectionColors(t.accent, t.accent.copy(.35f)), content = content)
    }
}

/** Цвет рода файла: узнаётся раньше, чем прочитано расширение. */
fun tint(kind: Int, dark: Boolean): Color = when (kind) {
    Kind.SHEET -> if (dark) Color(0xFF7CC796) else Color(0xFF1F7A3F)
    Kind.DOCUMENT -> if (dark) Color(0xFF86B4EA) else Color(0xFF24599B)
    Kind.PDF -> if (dark) Color(0xFFF09A8C) else Color(0xFFB03A2A)
    Kind.ARCHIVE -> if (dark) Color(0xFFD9B77E) else Color(0xFF80591A)
    Kind.TEXT -> if (dark) Color(0xFFB9BDC4) else Color(0xFF50545B)
    Kind.AUDIO -> if (dark) Color(0xFFD79BE0) else Color(0xFF7D3A88)
    Kind.VIDEO, Kind.IMAGE -> if (dark) Color(0xFF7CC5CC) else Color(0xFF1C6B73)
    Kind.APP -> if (dark) Color(0xFFA9A2EC) else Color(0xFF4F45A8)
    Kind.WEB -> if (dark) Color(0xFFF0A974) else Color(0xFF9A4C10)
    else -> if (dark) Color(0xFF9DA1A8) else Color(0xFF63666C)
}

/** Значки одной рукой: сетка 24, линия 1,8, скруглённые концы. */
object Icons {
    private fun line(d: String, fill: Boolean = false) = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(addPathNodes(d), fill = if (fill) SolidColor(Color.Black) else null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round).build()
    val metrics = line("M3,18h18M4,13h4l3,-7l4,10l2,-5h3")
    val cpu = line("M7,7h10v10H7zM10,10h4v4h-4zM4,8h3M4,12h3M4,16h3M17,8h3M17,12h3M17,16h3M8,4v3M12,4v3M16,4v3M8,17v3M12,17v3M16,17v3")
    val temperature = line("M10,5a2,2 0,0 1,4 0v9a4,4 0,1 1,-4 0zM12,8v8M17,6h3M17,10h2")
    val memory = line("M3,8h18v8H3zM6,10v4M10,10v4M14,10v4M18,10v4M6,16v2M10,16v2M14,16v2M18,16v2")
    val swap = line("M4,8h16M16,4l4,4l-4,4M20,16H4M8,12l-4,4l4,4")
    val cache = line("M4,6l8,-3l8,3l-8,3zM4,11l8,3l8,-3M4,16l8,3l8,-3")
    val phone = line("M8,3h8a2,2 0,0 1,2 2v14a2,2 0,0 1,-2 2H8a2,2 0,0 1,-2,-2V5a2,2 0,0 1,2,-2zM11,17h2")
    val settings = line("M4,6h16M4,12h16M4,18h16M8,4v4M16,10v4M10,16v4")
    val clock = line("M12,3a9,9 0,1 1,0 18a9,9 0,1 1,0 -18M12,7v5l3,2")
    val search = line("M18,11a7,7 0,1 1,-14 0a7,7 0,1 1,14 0M20.5,20.5l-4.4,-4.4")
    val plus = line("M12,5v14M5,12h14")
    val sort = line("M4,7h16M7,12h10M10,17h4")
    val grid = line("M4.5,4.5h6v6h-6zM13.5,4.5h6v6h-6zM4.5,13.5h6v6h-6zM13.5,13.5h6v6h-6z")
    val rows = line("M9,6h11M9,12h11M9,18h11M4.5,6h0.01M4.5,12h0.01M4.5,18h0.01")
    val down = line("M12,4v11M7,10.5l5,5l5,-5M5,20h14")
    val up = line("M12,20V9M7,13.5l5,-5l5,5M5,4h14")
    val share = line("M12,15V4M8,7.5l4,-4l4,4M7,11H5v9h14v-9h-2")
    val trash = line("M4,7h16M9,7V4h6v3M6.5,7l1,13h9l1,-13")
    val move = line("M3,6h6l2,2.5h10V19H3zM8.5,13.7h6.5M12.5,11.2l2.5,2.5l-2.5,2.5")
    val pencil = line("M4,20l1,-4.2L16.3,4.5l3.2,3.2L8.2,19z")
    val close = line("M6,6l12,12M18,6L6,18")
    val back = line("M15,5l-7,7l7,7")
    val check = line("M5,12.5l4.5,4.5L19,7.5")
    val all = line("M3,12.5l4,4L15,8M12,15.5l1.2,1L21.5,8")
    val outside = line("M13,4h7v7M20,4l-9,9M17,14v6H4V7h6")
    val laptop = line("M5,5h14v10H5zM2.5,19h19")
    val play = line("M8,5.5v13l10.5,-6.5z", true)
    val pause = line("M8.5,6v12M15.5,6v12")
    val folder = line("M3,6.5h6l2,2.5h10V19H3z", true)
    val home = line("M4,11l8,-7l8,7M6,9.5V20h12V9.5M10,20v-5.5h4V20")
    val doc = line("M6,3.5h8l4,4V20.5H6zM13.5,3.5v4.5H18M9,12.5h6M9,16h6")
    val music = line("M9,17.5V5.5l10,-2v12M9,17.5a2.6,2.3 0,1 1,-5.2 0a2.6,2.3 0,1 1,5.2 0M19,15.5a2.6,2.3 0,1 1,-5.2 0a2.6,2.3 0,1 1,5.2 0")
    val picture = line("M4,5h16v14H4zM4,16l4.5,-4.5l4,4l2.5,-2.5l5,4.5M16.5,9h0.01")
    val film = line("M4,5h16v14H4zM10,9v6l5,-3z")
    val disk = line("M4,6h16v12H4zM4,13.5h16M16.5,16h0.01")
    val eye = line("M2.5,12c2.5,-4.5 5.8,-6.5 9.5,-6.5s7,2 9.5,6.5c-2.5,4.5 -5.8,6.5 -9.5,6.5s-7,-2 -9.5,-6.5zM15,12a3,3 0,1 1,-6 0a3,3 0,1 1,6 0")
    val finger = line("M4.5,7.2a9.2,9.2 0 0 1 15,0M6.2,16.5c.3,-1.2 .4,-2.5 .4,-4v-1.6a5.4,5.4 0 0 1 10.8,0v1.6c0,1.6 .1,2.9 .5,4.2M9.1,20c.8,-2.2 1,-4.6 1,-7.4v-1.5a1.9,1.9 0 0 1 3.8,0v1.5c0,2.9 .3,5.3 1.1,7.6")
    val scan = line("M4,8.5V4h4.5M15.5,4H20v4.5M20,15.5V20h-4.5M8.5,20H4v-4.5M8,8h3v3H8zM13,13h3v3h-3zM15.5,8.5h0.01M8.5,15.5h0.01")
    val newFolder = line("M3,6h6l2,2.5h10V19H3zM12,11.2v5M9.5,13.7h5")
}
