package app.televault.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Simple classy theme (reference app): light grey background,
 * near-black and white only, big light-weight titles, white
 * grouped cards with 28dp corners, black hero card and black
 * pill navigation. Applied app-wide through MaterialTheme.
 */
val Ink = Color(0xFF14181D)

/** Solid near-black used where the old gradient hero was. */
val TeleVaultGradient = Brush.horizontalGradient(listOf(Ink, Ink))

/** Full-screen background gradient behind every screen. */
val TeleVaultBackgroundGradient = Brush.verticalGradient(
    listOf(Color(0xFFF2F3F5), Color(0xFFE7E9ED)),
)

private val TeleVaultColors = lightColorScheme(
    primary = Ink,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE8EAED),
    onPrimaryContainer = Ink,
    secondary = Ink,
    onSecondary = Color.White,
    // Selected filter chips are solid black, like the reference.
    secondaryContainer = Ink,
    onSecondaryContainer = Color.White,
    tertiary = Color(0xFF3F4650),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE8EAED),
    onTertiaryContainer = Ink,
    background = Color(0xFFECEEF1),
    onBackground = Ink,
    surface = Color.White,
    onSurface = Ink,
    surfaceVariant = Color(0xFFF1F2F4),
    onSurfaceVariant = Color(0xFF565E68),
    surfaceContainerLowest = Color.White,
    // Cards are plain white on the light grey background;
    // menus/dialogs stay solid white so text always reads.
    surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFF1F2F4),
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color(0xFFE8EAED),
    outline = Color(0xFF9AA1AB),
    outlineVariant = Color(0xFFE3E6EA),
    error = Color(0xFFB42318),
    onError = Color.White,
    errorContainer = Color(0xFFFDECEA),
    onErrorContainer = Color(0xFF7A1F16),
    inverseSurface = Ink,
    inverseOnSurface = Color.White,
    inversePrimary = Color.White,
    scrim = Color.Black,
)

private val TeleVaultShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(36.dp),
)

private val TeleVaultTypography = Typography(
    headlineMedium = TextStyle(
        fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.Light,
    ),
    headlineSmall = TextStyle(
        fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Light,
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.Medium,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium,
    ),
    titleSmall = TextStyle(
        fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
    ),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontSize = 14.5.sp, lineHeight = 21.sp),
    bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 18.sp),
    labelLarge = TextStyle(
        fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold,
    ),
    labelMedium = TextStyle(
        fontSize = 12.5.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold,
    ),
)

@Composable
fun TeleVaultTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TeleVaultColors,
        shapes = TeleVaultShapes,
        typography = TeleVaultTypography,
        content = content,
    )
}

/** Gradient hero surface used by the storage dashboard. */
@Composable
fun GradientHero(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier
            .clip(RoundedCornerShape(28.dp))
            .background(TeleVaultGradient)
            .border(
                1.dp, Ink,
                RoundedCornerShape(28.dp),
            ),
    ) { content() }
}

/** Small uppercase section label above grouped setting cards. */
@Composable
fun SectionLabel(text: String) {
    androidx.compose.material3.Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelMedium.copy(
            letterSpacing = 1.2.sp,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 6.dp, top = 8.dp),
    )
}
