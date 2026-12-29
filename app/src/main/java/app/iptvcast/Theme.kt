package app.iptvcast

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/** The colours of the design. Amber means "on the TV" and is used for nothing else. */
object Ink {
    val ground = Color(0xFF101714)
    val surface = Color(0xFF1A2420)
    val raised = Color(0xFF25322C)
    val passed = Color(0xFF3A4B43)
    val line = Color(0xFF33423B)
    val text = Color(0xFFF1F5F2)
    val muted = Color(0xFFA9B7B0)
    val error = Color(0xFFFFB4A6)
    val amber = Color(0xFFFFB938)
    val onAmber = Color(0xFF1F1500)
    val overVideo = Color(0xCC101714)
}

@OptIn(ExperimentalTextApi::class)
private val Schibsted = FontFamily(
    listOf(400, 500, 600, 700, 800).map {
        Font(R.font.schibsted_grotesk, FontWeight(it), variationSettings = FontVariation.Settings(FontVariation.weight(it)))
    },
)

object Type {
    private fun style(size: Int, weight: Int, tracking: Double = 0.0, line: Double = 1.35) =
        TextStyle(fontFamily = Schibsted, fontSize = size.sp, fontWeight = FontWeight(weight), letterSpacing = tracking.em, lineHeight = (size * line).sp)

    val screen = style(30, 800, -0.02, 1.15)
    val title = style(20, 800, line = 1.2)
    val section = style(18, 700)
    val strong = style(16, 700)
    val body = style(16, 400, line = 1.5)
    val name = style(15, 700)
    val label = style(14, 600)
    val small = style(13, 400)
    val smallStrong = style(13, 600)
    val tiny = style(12, 500)
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val colors = darkColorScheme(
        primary = Ink.text, onPrimary = Ink.ground, secondaryContainer = Ink.raised, onSecondaryContainer = Ink.text,
        background = Ink.ground, onBackground = Ink.text, surface = Ink.ground, onSurface = Ink.text, onSurfaceVariant = Ink.muted,
        surfaceVariant = Ink.raised, surfaceContainer = Ink.raised, surfaceContainerHigh = Ink.raised, surfaceContainerHighest = Ink.raised,
        outline = Color(0xFF6F8279), outlineVariant = Ink.line, error = Ink.error,
    )
    val type = Typography(
        bodyLarge = Type.body, bodyMedium = Type.body, bodySmall = Type.small,
        titleLarge = Type.title, titleMedium = Type.strong, headlineSmall = Type.title,
        labelLarge = Type.label, labelMedium = Type.tiny, labelSmall = Type.tiny,
    )
    MaterialTheme(colors, typography = type) { Surface(color = Ink.ground, contentColor = Ink.text, content = content) }
}
