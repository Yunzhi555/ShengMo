package com.shengmo.audioscribe.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** 声墨配色：深蓝灰底 + 青绿主色。 */
object SmColors {
    val Bg = Color(0xFF0D141D)
    val Surface = Color(0xFF141E2A)
    val SurfaceHigh = Color(0xFF1B2836)
    val SurfaceHighest = Color(0xFF223242)
    val Border = Color(0xFF2A3B4D)
    val Primary = Color(0xFF2ED3B7)
    val OnPrimary = Color(0xFF04211C)
    val PrimaryDim = Color(0xFF1E8F7C)
    val Secondary = Color(0xFF8AB4D8)
    val TextPrimary = Color(0xFFE7EEF5)
    val TextSecondary = Color(0xFF97A9BC)
    val TextFaint = Color(0xFF6B7F93)
    val Warning = Color(0xFFFFC55C)
    val Error = Color(0xFFFF7A7A)
    val Success = Color(0xFF4ADE9B)
}

private val SmDarkScheme = darkColorScheme(
    primary = SmColors.Primary,
    onPrimary = SmColors.OnPrimary,
    primaryContainer = Color(0xFF12413A),
    onPrimaryContainer = Color(0xFFA9F3E4),
    secondary = SmColors.Secondary,
    onSecondary = Color(0xFF0B1A28),
    secondaryContainer = Color(0xFF24384C),
    onSecondaryContainer = Color(0xFFD7E5F2),
    tertiary = SmColors.Warning,
    onTertiary = Color(0xFF2B1D00),
    background = SmColors.Bg,
    onBackground = SmColors.TextPrimary,
    surface = SmColors.Surface,
    onSurface = SmColors.TextPrimary,
    surfaceVariant = SmColors.SurfaceHigh,
    onSurfaceVariant = SmColors.TextSecondary,
    outline = SmColors.Border,
    outlineVariant = Color(0xFF1F2E3E),
    error = SmColors.Error,
    onError = Color(0xFF3A0A0A),
    surfaceContainer = SmColors.Surface,
    surfaceContainerHigh = SmColors.SurfaceHigh,
    surfaceContainerHighest = SmColors.SurfaceHighest,
    surfaceContainerLow = Color(0xFF101923),
    surfaceContainerLowest = SmColors.Bg,
)

private val SmTypography = Typography(
    headlineMedium = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.2.sp),
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 13.5.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium),
)

val MonoStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 16.sp)

@Composable
fun ShengMoTheme(content: @Composable () -> Unit) {
    // 需求为“深蓝灰底 + 青绿主色”，不跟随系统浅色切换，保证观感一致
    MaterialTheme(
        colorScheme = SmDarkScheme,
        typography = SmTypography,
        content = content,
    )
}
