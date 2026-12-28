package com.blueocean.ai.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object BlueOceanColors {
    val VoidBlack = Color(0xFF02050B)
    val AbyssalNavy = Color(0xFF060E1F)
    val ObsidianGlass = Color(0xCC0B162C)
    val ObsidianGlassElevated = Color(0xE60F1E3A)
    val SpecularCyanRim = Color(0x5538BDF8)
    val PelagicSapphire = Color(0xFF1D4ED8)
    val CeruleanGlow = Color(0xFF0EA5E9)
    val StarlightCyan = Color(0xFF7DD3FC)
    val AlienIndigo = Color(0xFF4F46E5)
    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)
    val Hairline = Color(0x2638BDF8)
}

private val BlueOceanScheme = darkColorScheme(
    primary = BlueOceanColors.CeruleanGlow,
    secondary = BlueOceanColors.PelagicSapphire,
    tertiary = BlueOceanColors.StarlightCyan,
    background = BlueOceanColors.VoidBlack,
    surface = BlueOceanColors.AbyssalNavy,
    onPrimary = Color.White,
    onBackground = BlueOceanColors.TextPrimary,
    onSurface = BlueOceanColors.TextPrimary
)

private val BlueOceanTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 29.sp,
        letterSpacing = (-0.3).sp,
        color = BlueOceanColors.TextPrimary
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        color = BlueOceanColors.TextPrimary
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.5.sp,
        lineHeight = 24.sp,
        color = BlueOceanColors.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 20.sp,
        color = BlueOceanColors.TextSecondary
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        letterSpacing = 0.8.sp,
        color = BlueOceanColors.StarlightCyan
    )
)

@Composable
fun BlueOceanTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = BlueOceanScheme,
        typography = BlueOceanTypography,
        content = content
    )
}
