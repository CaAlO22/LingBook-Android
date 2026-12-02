package com.lingji.desktop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp

/** 暖白纸张 + 石墨主色 + 紫色 AI 强调，对齐 Android 端视觉。 */
val Paper = Color(0xFFFDFBF7)
val PaperDeep = Color(0xFFF7F4EE)
val Ink = Color(0xFF292524)
val InkSoft = Color(0xFF78716C)
val Outline = Color(0xFFE7E5E4)
val Accent = Color(0xFF9333EA)
val AccentSoft = Color(0xFFF3E8FF)
val CardWhite = Color(0xFFFFFFFF)

private val scheme = lightColorScheme(
    primary = Ink,
    onPrimary = Color.White,
    secondary = Accent,
    onSecondary = Color.White,
    tertiary = Accent,
    background = Paper,
    onBackground = Ink,
    surface = CardWhite,
    onSurface = Ink,
    surfaceVariant = PaperDeep,
    onSurfaceVariant = InkSoft,
    outline = Outline,
    outlineVariant = Outline,
)

@Composable
fun LingjiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = scheme,
        typography = Typography(
            headlineMedium = TextStyle(fontFamily = FontFamily.Serif, fontSize = 28.sp, color = Ink),
            titleLarge = TextStyle(fontFamily = FontFamily.Serif, fontSize = 20.sp, color = Ink),
        ),
        content = content,
    )
}
