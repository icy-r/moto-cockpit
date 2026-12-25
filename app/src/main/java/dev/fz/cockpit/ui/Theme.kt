package dev.fz.cockpit.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import dev.fz.cockpit.R

val Night = Color(0xFF0B1026)
val Dusk = Color(0xFF18214A)
val Kerb = Color(0xFF2C3768)
val Headlight = Color(0xFFF2F5FF)
val Haze = Color(0xFF9DA7D0)
val Ice = Color(0xFF8FD3FF)
val Sodium = Color(0xFFFFB03A)
val Tail = Color(0xFFFF4F61)

/** The light trail. Colour only ever means intensity: 0 cool and slow, 1 hot and fast. */
fun heat(f: Float): Color = if (f < .55f) lerp(Ice, Sodium, f.coerceAtLeast(0f) / .55f) else lerp(Sodium, Tail, ((f - .55f) / .45f).coerceAtMost(1f))

// One file per weight: some phones ignore the settings of a variable font and show its thinnest style everywhere.
val Text = FontFamily(Font(R.font.saira_regular, FontWeight.Normal), Font(R.font.saira_medium, FontWeight.Medium))
val Wide = FontFamily(Font(R.font.saira_wide, FontWeight.Medium))

fun numeral(size: TextUnit, weight: FontWeight = FontWeight.Medium) =
    TextStyle(fontFamily = Wide, fontWeight = weight, fontSize = size, lineHeight = size, fontFeatureSettings = "tnum", color = Headlight)

@Composable
fun CockpitTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = Ice, onPrimary = Night, primaryContainer = Kerb, onPrimaryContainer = Headlight,
        secondary = Ice, onSecondary = Night, secondaryContainer = Kerb, onSecondaryContainer = Headlight,
        background = Night, onBackground = Headlight, surface = Night, onSurface = Headlight,
        surfaceVariant = Dusk, onSurfaceVariant = Haze, surfaceContainerHighest = Kerb, surfaceContainerHigh = Dusk, surfaceContainer = Dusk,
        outline = Haze, outlineVariant = Kerb, error = Tail, onError = Night,
    ),
    typography = Typography().let { t ->
        fun TextStyle.s(size: Int, w: FontWeight = FontWeight.Normal, line: Int = (size * 1.4).toInt()) =
            copy(fontFamily = Text, fontSize = size.sp, fontWeight = w, lineHeight = line.sp, letterSpacing = 0.sp)
        t.copy(
            headlineLarge = t.headlineLarge.s(32, FontWeight.Medium, 38), headlineMedium = t.headlineMedium.s(26, FontWeight.Medium, 32),
            headlineSmall = t.headlineSmall.s(22, FontWeight.Medium, 28), titleLarge = t.titleLarge.s(20, FontWeight.Medium),
            titleMedium = t.titleMedium.s(17, FontWeight.Medium), titleSmall = t.titleSmall.s(15, FontWeight.Medium),
            bodyLarge = t.bodyLarge.s(17), bodyMedium = t.bodyMedium.s(15), bodySmall = t.bodySmall.s(13),
            labelLarge = t.labelLarge.s(15, FontWeight.Medium), labelMedium = t.labelMedium.s(13, FontWeight.Medium), labelSmall = t.labelSmall.s(12),
        )
    },
    content = content,
)
