package app.televault.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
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
 * Dark premium theme (user-approved concept): deep navy-black
 * gradient background, cyan→indigo→violet gradient hero/primary,
 * glass cards (white 8% + hairline border look via translucent
 * containers over the gradient), white text, pill navigation.
 * Applied app-wide through MaterialTheme so every screen, card,
 * chip, button and dialog picks it up without behaviour changes.
 */
val TeleVaultGradient = Brush.horizontalGradient(
    listOf(Color(0xFF0284C7), Color(0xFF6366F1), Color(0xFFA855F7)),
)

/** Full-screen background gradient behind every screen. */
val TeleVaultBackgroundGradient = Brush.verticalGradient(
    listOf(Color(0xFF0B1026), Color(0xFF141B3D), Color(0xFF1D1140)),
)

private val TeleVaultColors = darkColorScheme(
    primary = Color(0xFF818CF8),
    onPrimary = Color(0xFF111430),
    primaryContainer = Color(0xFF2E3480),
    onPrimaryContainer = Color(0xFFDBEAFE),
    secondary = Color(0xFF22D3EE),
    onSecondary = Color(0xFF04202B),
    // Selected filter chips are solid white, like the concept.
    secondaryContainer = Color.White,
    onSecondaryContainer = Color(0xFF111430),
    tertiary = Color(0xFFC084FC),
    onTertiary = Color(0xFF2A0A45),
    tertiaryContainer = Color(0xFF4A2570),
    onTertiaryContainer = Color(0xFFF3E8FF),
    background = Color(0xFF0B1026),
    onBackground = Color.White,
    surface = Color(0xFF161D3F),
    onSurface = Color.White,
    surfaceVariant = Color(0xFF232A52),
    onSurfaceVariant = Color(0xFFB9C1EA),
    surfaceContainerLowest = Color(0xFF0E1430),
    // Glass: Card defaults to surfaceContainerLow (translucent
    // white over the gradient). surfaceContainer (DropdownMenu)
    // and surfaceContainerHigh (dialogs) stay solid so white
    // text never floats over the list behind them.
    surfaceContainerLow = Color.White.copy(alpha = 0.08f),
    surfaceContainer = Color(0xFF1B2249),
    surfaceContainerHigh = Color(0xFF1E2650),
    surfaceContainerHighest = Color(0xFF283166),
    outline = Color(0xFF5B67A8),
    outlineVariant = Color.White.copy(alpha = 0.28f),
    error = Color(0xFFFCA5A5),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF5B1A24),
    onErrorContainer = Color(0xFFFECDD3),
    inverseSurface = Color.White,
    inverseOnSurface = Color(0xFF111430),
    inversePrimary = Color(0xFF4338CA),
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
        fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold,
    ),
    headlineSmall = TextStyle(
        fontSize = 23.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold,
    ),
    titleLarge = TextStyle(
        fontSize = 21.sp, lineHeight = 27.sp, fontWeight = FontWeight.SemiBold,
    ),
    titleMedium = TextStyle(
        fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold,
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
                1.dp, Color.White.copy(alpha = 0.25f),
                RoundedCornerShape(28.dp),
            ),
    ) { content() }
}
