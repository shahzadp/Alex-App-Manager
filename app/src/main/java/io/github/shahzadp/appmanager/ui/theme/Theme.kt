package io.github.shahzadp.appmanager.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.shahzadp.appmanager.data.ThemeMode

private val LightScheme = lightColorScheme(
    primary = Color(0xFF4B45C6),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE8E3FF),
    onPrimaryContainer = Color(0xFF160075),
    secondary = Color(0xFF5E5A74),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE6E1F7),
    onSecondaryContainer = Color(0xFF1A1830),
    tertiary = Color(0xFF007A78),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFB9F2EF),
    onTertiaryContainer = Color(0xFF00201F),
    background = Color(0xFFFBFAFF),
    onBackground = Color(0xFF1A1921),
    surface = Color(0xFFFBFAFF),
    onSurface = Color(0xFF1A1921),
    surfaceVariant = Color(0xFFE6E1ED),
    onSurfaceVariant = Color(0xFF45434E),
    outline = Color(0xFF75727D),
    outlineVariant = Color(0xFFCAC6D2),
    surfaceDim = Color(0xFFDDD8E4),
    surfaceBright = Color(0xFFFBFAFF),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F4FB),
    surfaceContainer = Color(0xFFF1EDF6),
    surfaceContainerHigh = Color(0xFFEBE6F0),
    surfaceContainerHighest = Color(0xFFE4DFEA),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFFC9C4FF),
    onPrimary = Color(0xFF1D0A88),
    primaryContainer = Color(0xFF3630AA),
    onPrimaryContainer = Color(0xFFE8E3FF),
    secondary = Color(0xFFC9C5DE),
    onSecondary = Color(0xFF2E2C41),
    secondaryContainer = Color(0xFF454359),
    onSecondaryContainer = Color(0xFFE6E1F7),
    tertiary = Color(0xFF82DEDA),
    onTertiary = Color(0xFF003735),
    tertiaryContainer = Color(0xFF00504E),
    onTertiaryContainer = Color(0xFFB9F2EF),
    background = Color(0xFF101018),
    onBackground = Color(0xFFE7E3EB),
    surface = Color(0xFF101018),
    onSurface = Color(0xFFE7E3EB),
    surfaceVariant = Color(0xFF46444F),
    onSurfaceVariant = Color(0xFFCBC7D5),
    outline = Color(0xFF96929D),
    outlineVariant = Color(0xFF46444F),
    surfaceDim = Color(0xFF101018),
    surfaceBright = Color(0xFF39373F),
    surfaceContainerLowest = Color(0xFF0A0A10),
    surfaceContainerLow = Color(0xFF191820),
    surfaceContainer = Color(0xFF1E1D25),
    surfaceContainerHigh = Color(0xFF29272F),
    surfaceContainerHighest = Color(0xFF34323B),
)

private val BaseTypography = Typography()

private val AlexTypography = Typography(
    displayLarge = BaseTypography.displayLarge.copy(
        fontWeight = FontWeight.Bold,
        letterSpacing = (-1.5).sp,
    ),
    displayMedium = BaseTypography.displayMedium.copy(
        fontWeight = FontWeight.Bold,
        letterSpacing = (-1).sp,
    ),
    displaySmall = BaseTypography.displaySmall.copy(fontWeight = FontWeight.Bold),
    headlineLarge = BaseTypography.headlineLarge.copy(
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.4).sp,
    ),
    headlineMedium = BaseTypography.headlineMedium.copy(
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.5).sp,
    ),
    headlineSmall = BaseTypography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
    titleLarge = BaseTypography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = BaseTypography.titleMedium.copy(
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.1.sp,
    ),
    bodyMedium = BaseTypography.bodyMedium.copy(letterSpacing = 0.05.sp),
    labelLarge = BaseTypography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
)

private val AlexShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(36.dp),
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AlexAppsTheme(
    mode: ThemeMode,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val dark = when (mode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)

        dark -> DarkScheme
        else -> LightScheme
    }

    MaterialExpressiveTheme(
        colorScheme = scheme,
        motionScheme = MotionScheme.expressive(),
        shapes = AlexShapes,
        typography = AlexTypography,
        content = content,
    )
}
