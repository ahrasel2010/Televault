package app.televault.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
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
 * Premium light theme (reference: lavender background, white
 * large-radius cards, blue→violet gradient hero, pill navigation).
 * Applied app-wide through MaterialTheme so every screen, card,
 * chip, button and dialog picks it up without behaviour changes.
 */
val TeleVaultGradient = Brush.horizontalGradient(
    listOf(Color(0xFF1599DC), Color(0xFF5B5BD6), Color(0xFF7B3FD4)),
)

private val TeleVaultColors = lightColorScheme(
    primary = Color(0xFF6A45D6),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE5DEFC),
    onPrimaryContainer = Color(0xFF2C1A66),
    secondary = Color(0xFF1599DC),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD9F0FD),
    onSecondaryContainer = Color(0xFF063A57),
    tertiary = Color(0xFF00A6A6),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD2F2F0),
    onTertiaryContainer = Color(0xFF003D3D),
    background = Color(0xFFF2F0FA),
    onBackground = Color(0xFF191430),
    surface = Color.White,
    onSurface = Color(0xFF191430),
    surfaceVariant = Color(0xFFEAe7F8),
    onSurfaceVariant = Color(0xFF57517A),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFFAF9FE),
    surfaceContainer = Color(0xFFF4F2FC),
    surfaceContainerHigh = Color(0xFFECE8F8),
    surfaceContainerHighest = Color(0xFFE4DEF6),
    outline = Color(0xFFC9C2E8),
    outlineVariant = Color(0xFFDDD8F2),
    error = Color(0xFFC62828),
    onError = Color.White,
    errorContainer = Color(0xFFFDE7E7),
    onErrorContainer = Color(0xFF5F0E0E),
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
            .background(TeleVaultGradient),
    ) { content() }
}
