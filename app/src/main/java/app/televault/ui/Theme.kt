package app.televault.ui

import android.app.Activity
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/**
 * Theme options (0.4.8). The user asked for a few themes; these
 * are the looks TeleVault already had, kept side by side:
 * Simple Classy (0.4.6, default), Dark Premium (0.4.5),
 * Lavender Light (0.4.4), Pure Black AMOLED, and System
 * (Classy in light mode, Dark Premium in dark mode).
 *
 * Every screen reads colours from MaterialTheme.colorScheme or
 * from [LocalTeleVaultPalette] for the few surfaces Material has
 * no token for (hero gradient, hero buttons). No screen may
 * hardcode a light-only colour: that is what made dark themes
 * unreadable in earlier builds.
 */
enum class ThemeChoice(val label: String, val description: String) {
    CLASSY("Simple Classy", "Light grey, black and white"),
    DARK_PREMIUM("Dark Premium", "Deep navy with cyan and violet"),
    LAVENDER("Lavender Light", "Soft lavender, blue and violet"),
    AMOLED("Pure Black", "True black, easy on AMOLED screens"),
    SYSTEM("System", "Follows your phone's light/dark setting"),
}

/** Persists the theme choice across restarts (not per account). */
object ThemeStore {
    private const val PREFS = "televault_ui_prefs"
    private const val KEY_THEME = "theme_choice"

    fun load(context: Context): ThemeChoice {
        val name = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_THEME, null)
        return ThemeChoice.entries.firstOrNull { it.name == name }
            ?: ThemeChoice.CLASSY
    }

    fun save(context: Context, choice: ThemeChoice) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_THEME, choice.name).apply()
    }
}

/** Extra tokens Material has no slot for. */
data class TeleVaultPalette(
    val isDark: Boolean,
    val backgroundBrush: Brush,
    val heroBrush: Brush,
    val heroOn: Color,
    val heroButton: Color,
    val heroButtonOn: Color,
    val heroAltButton: Color,
    val heroAltButtonOn: Color,
)

val LocalTeleVaultPalette = compositionLocalOf<TeleVaultPalette> {
    error("TeleVaultPalette not provided")
}

private val Ink = Color(0xFF14181D)

private fun classyColors() = lightColorScheme(
    primary = Ink,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE8EAED),
    onPrimaryContainer = Ink,
    secondary = Ink,
    onSecondary = Color.White,
    // Selected filter chips / nav pill are solid black.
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
    surfaceTint = Color.White,
    surfaceVariant = Color(0xFFF1F2F4),
    onSurfaceVariant = Color(0xFF565E68),
    surfaceContainerLowest = Color.White,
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

private fun darkPremiumColors() = darkColorScheme(
    primary = Color(0xFF22D3EE),
    onPrimary = Color(0xFF04222B),
    primaryContainer = Color(0xFF164E63),
    onPrimaryContainer = Color(0xFFCFFAFE),
    secondary = Color(0xFFA78BFA),
    onSecondary = Color(0xFF2E1065),
    // Selected chips / nav pill: violet with white text.
    secondaryContainer = Color(0xFF6D28D9),
    onSecondaryContainer = Color.White,
    tertiary = Color(0xFF818CF8),
    onTertiary = Color(0xFF1E1B4B),
    tertiaryContainer = Color(0xFF312E81),
    onTertiaryContainer = Color(0xFFE0E7FF),
    background = Color(0xFF070B1A),
    onBackground = Color(0xFFF2F5FF),
    surface = Color(0xFF121A33),
    surfaceTint = Color(0xFF121A33),
    onSurface = Color(0xFFF2F5FF),
    surfaceVariant = Color(0xFF1B2748),
    onSurfaceVariant = Color(0xFFA9B6D8),
    surfaceContainerLowest = Color(0xFF0A1024),
    surfaceContainerLow = Color(0xFF101830),
    surfaceContainer = Color(0xFF141E3D),
    surfaceContainerHigh = Color(0xFF1A2650),
    surfaceContainerHighest = Color(0xFF22315F),
    outline = Color(0xFF5B6B96),
    outlineVariant = Color(0xFF2A3866),
    error = Color(0xFFFCA5A5),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF7F1D1D),
    onErrorContainer = Color(0xFFFEE2E2),
    inverseSurface = Color(0xFFF2F5FF),
    inverseOnSurface = Color(0xFF0B1226),
    inversePrimary = Color(0xFF0E7490),
    scrim = Color.Black,
)

private fun lavenderColors() = lightColorScheme(
    primary = Color(0xFF5B4BD6),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE2DEFF),
    onPrimaryContainer = Color(0xFF2A1E7A),
    secondary = Color(0xFF3B5BFF),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF5B4BD6),
    onSecondaryContainer = Color.White,
    tertiary = Color(0xFF9333EA),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF3E8FF),
    onTertiaryContainer = Color(0xFF581C87),
    background = Color(0xFFECE9FF),
    onBackground = Color(0xFF1E1B33),
    surface = Color.White,
    onSurface = Color(0xFF1E1B33),
    surfaceTint = Color.White,
    surfaceVariant = Color(0xFFE4E0FF),
    onSurfaceVariant = Color(0xFF57517A),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF6F4FF),
    surfaceContainer = Color(0xFFEFEBFF),
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color(0xFFE2DEFF),
    outline = Color(0xFF9B94C7),
    outlineVariant = Color(0xFFD9D3F5),
    error = Color(0xFFB42318),
    onError = Color.White,
    errorContainer = Color(0xFFFDECEA),
    onErrorContainer = Color(0xFF7A1F16),
    inverseSurface = Color(0xFF2A2450),
    inverseOnSurface = Color.White,
    inversePrimary = Color(0xFFC7C2FF),
    scrim = Color.Black,
)

private fun amoledColors() = darkColorScheme(
    primary = Color.White,
    onPrimary = Color.Black,
    primaryContainer = Color(0xFF262626),
    onPrimaryContainer = Color.White,
    secondary = Color.White,
    onSecondary = Color.Black,
    secondaryContainer = Color.White,
    onSecondaryContainer = Color.Black,
    tertiary = Color(0xFFD4D4D4),
    onTertiary = Color.Black,
    tertiaryContainer = Color(0xFF262626),
    onTertiaryContainer = Color.White,
    background = Color.Black,
    onBackground = Color.White,
    surface = Color(0xFF121212),
    surfaceTint = Color(0xFF121212),
    onSurface = Color.White,
    surfaceVariant = Color(0xFF1F1F1F),
    onSurfaceVariant = Color(0xFFB8B8B8),
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0D0D0D),
    surfaceContainer = Color(0xFF161616),
    surfaceContainerHigh = Color(0xFF1C1C1C),
    surfaceContainerHighest = Color(0xFF262626),
    outline = Color(0xFF737373),
    outlineVariant = Color(0xFF2E2E2E),
    error = Color(0xFFFCA5A5),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF7F1D1D),
    onErrorContainer = Color(0xFFFEE2E2),
    inverseSurface = Color.White,
    inverseOnSurface = Color.Black,
    inversePrimary = Color.Black,
    scrim = Color.Black,
)

private class ResolvedTheme(
    val colors: ColorScheme,
    val palette: TeleVaultPalette,
)

/** Palette for a concrete (non-System) choice; also used by previews. */
fun paletteFor(choice: ThemeChoice): Pair<ColorScheme, TeleVaultPalette> =
    when (choice) {
        ThemeChoice.CLASSY, ThemeChoice.SYSTEM -> classyColors() to
            TeleVaultPalette(
                isDark = false,
                backgroundBrush = Brush.verticalGradient(
                    listOf(Color(0xFFF2F3F5), Color(0xFFE7E9ED)),
                ),
                heroBrush = Brush.horizontalGradient(listOf(Ink, Ink)),
                heroOn = Color.White,
                heroButton = Color.White,
                heroButtonOn = Ink,
                heroAltButton = Color(0xFF2A3038),
                heroAltButtonOn = Color.White,
            )
        ThemeChoice.DARK_PREMIUM -> darkPremiumColors() to
            TeleVaultPalette(
                isDark = true,
                backgroundBrush = Brush.verticalGradient(
                    listOf(Color(0xFF070B1A), Color(0xFF101736)),
                ),
                // Dark enough at both ends for white hero text.
                heroBrush = Brush.horizontalGradient(
                    listOf(Color(0xFF0E7490), Color(0xFF6D28D9)),
                ),
                heroOn = Color.White,
                heroButton = Color.White,
                heroButtonOn = Color(0xFF312E81),
                heroAltButton = Color(0xFF1E2A52),
                heroAltButtonOn = Color.White,
            )
        ThemeChoice.LAVENDER -> lavenderColors() to
            TeleVaultPalette(
                isDark = false,
                backgroundBrush = Brush.verticalGradient(
                    listOf(Color(0xFFF1EFFF), Color(0xFFE2DEFF)),
                ),
                heroBrush = Brush.horizontalGradient(
                    listOf(Color(0xFF3B5BFF), Color(0xFF7C3AED)),
                ),
                heroOn = Color.White,
                heroButton = Color.White,
                heroButtonOn = Color(0xFF3B2E9E),
                heroAltButton = Color(0xFF2A2450),
                heroAltButtonOn = Color.White,
            )
        ThemeChoice.AMOLED -> amoledColors() to
            TeleVaultPalette(
                isDark = true,
                backgroundBrush = Brush.verticalGradient(
                    listOf(Color.Black, Color.Black),
                ),
                heroBrush = Brush.horizontalGradient(
                    listOf(Color(0xFF161616), Color(0xFF161616)),
                ),
                heroOn = Color.White,
                heroButton = Color.White,
                heroButtonOn = Color.Black,
                heroAltButton = Color(0xFF262626),
                heroAltButtonOn = Color.White,
            )
    }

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
fun TeleVaultTheme(
    choice: ThemeChoice = ThemeChoice.CLASSY,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val resolved = if (choice == ThemeChoice.SYSTEM && systemDark) {
        ThemeChoice.DARK_PREMIUM
    } else {
        choice
    }
    val (colors, palette) = paletteFor(resolved)

    // Status / navigation bars follow the theme so dark themes
    // do not keep a light bar (and unreadable icons) on top.
    val view = LocalView.current
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        @Suppress("DEPRECATION")
        window.statusBarColor = colors.background.toArgb()
        @Suppress("DEPRECATION")
        window.navigationBarColor = colors.background.toArgb()
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !palette.isDark
        controller.isAppearanceLightNavigationBars = !palette.isDark
    }

    CompositionLocalProvider(LocalTeleVaultPalette provides palette) {
        MaterialTheme(
            colorScheme = colors,
            shapes = TeleVaultShapes,
            typography = TeleVaultTypography,
            content = content,
        )
    }
}

/** Gradient hero surface used by the storage dashboard / Vault. */
@Composable
fun GradientHero(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val palette = LocalTeleVaultPalette.current
    Box(
        modifier
            .clip(RoundedCornerShape(28.dp))
            .background(palette.heroBrush)
            .border(
                1.dp, MaterialTheme.colorScheme.outlineVariant,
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
