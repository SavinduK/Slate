package com.savindu.slate.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.example.R

val OutfitFontFamily = FontFamily(
    Font(R.font.outfit, FontWeight.Light),
    Font(R.font.outfit, FontWeight.Normal),
    Font(R.font.outfit, FontWeight.Medium),
    Font(R.font.outfit, FontWeight.SemiBold)
)

@Immutable
data class SlatePalette(
    val isDark: Boolean,
    val canvasBackground: Color,
    val homeBackgroundTop: Color,
    val homeBackgroundBottom: Color,
    val glassSurface: Color,
    val glassSurfaceFallback: Color,
    val glassBubbleActive: Color,
    val glassBorderHighlight: Color,
    val glassBorderShadow: Color,
    val glassInnerGlow: Color,
    val glassDropShadow: Color,
    val iconTint: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accentGlow: Color
)

// Near-white calm solid canvas in light mode, with smokey-frosted Liquid Glass capsules
// holding crisp 90% white thin-stroke icons and 12-18% luminous white specular frost.
val LightSlatePalette = SlatePalette(
    isDark = false,
    canvasBackground = Color(0xFFF7F8FA),
    homeBackgroundTop = Color(0xFFEDF1F7),
    homeBackgroundBottom = Color(0xFFE2E8F2),
    glassSurface = Color(0xAE202838), // Translucent smoked sapphire glass so 90% white icons pop cleanly over near-white canvas
    glassSurfaceFallback = Color(0xCC1E2636),
    glassBubbleActive = Color(0x47FFFFFF), // Brighter liquid glass bubble (28% white)
    glassBorderHighlight = Color(0xB8FFFFFF), // Bright top-left specular highlight
    glassBorderShadow = Color(0x24FFFFFF), // Fades toward bottom-right
    glassInnerGlow = Color(0x29FFFFFF), // 16% white tint inner sheen
    glassDropShadow = Color(0x280B1324),
    iconTint = Color(0xE6FFFFFF), // White at 90% opacity as requested
    textPrimary = Color(0xFF141923),
    textSecondary = Color(0xFF5A6578),
    accentGlow = Color(0xFF5DA9FF)
)

val DarkSlatePalette = SlatePalette(
    isDark = true,
    canvasBackground = Color(0xFF12151C),
    homeBackgroundTop = Color(0xFF0E121A),
    homeBackgroundBottom = Color(0xFF171D2B),
    glassSurface = Color(0x29FFFFFF), // 16% white tint over dark canvas
    glassSurfaceFallback = Color(0xD91D2432),
    glassBubbleActive = Color(0x45FFFFFF),
    glassBorderHighlight = Color(0x99FFFFFF),
    glassBorderShadow = Color(0x18FFFFFF),
    glassInnerGlow = Color(0x24FFFFFF),
    glassDropShadow = Color(0x66000000),
    iconTint = Color(0xE6FFFFFF), // White at 90% opacity
    textPrimary = Color(0xFFF3F6FC),
    textSecondary = Color(0xFF9AA5B8),
    accentGlow = Color(0xFF70B5FF)
)

val LocalSlatePalette = staticCompositionLocalOf { LightSlatePalette }

private val LightColors = lightColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color.White,
    background = Color(0xFFF7F8FA),
    onBackground = Color(0xFF141923),
    surface = Color(0xFFF7F8FA),
    onSurface = Color(0xFF141923),
    surfaceVariant = Color(0xFFE6ECF5),
    onSurfaceVariant = Color(0xFF4F5B6E)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF60A5FA),
    onPrimary = Color(0xFF0B1528),
    background = Color(0xFF12151C),
    onBackground = Color(0xFFF3F6FC),
    surface = Color(0xFF181D27),
    onSurface = Color(0xFFF3F6FC),
    surfaceVariant = Color(0xFF242B3A),
    onSurfaceVariant = Color(0xFFA2AEC2)
)

val SlateTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = OutfitFontFamily,
        fontWeight = FontWeight.Light,
        fontSize = 42.sp,
        lineHeight = 48.sp,
        letterSpacing = (-0.8).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = OutfitFontFamily,
        fontWeight = FontWeight.Light,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.4).sp
    ),
    titleMedium = TextStyle(
        fontFamily = OutfitFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = OutfitFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = OutfitFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp
    ),
    labelMedium = TextStyle(
        fontFamily = OutfitFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.3.sp
    )
)

@Composable
fun SlateTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val palette = if (darkTheme) DarkSlatePalette else LightSlatePalette
    val colorScheme = if (darkTheme) DarkColors else LightColors

    CompositionLocalProvider(LocalSlatePalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = SlateTypography,
            content = content
        )
    }
}
