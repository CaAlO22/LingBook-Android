package com.lingji.desktop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp

/** 暖白纸张 + 松石绿主色 + 石墨正文，对齐 Android 端视觉。 */
val Paper = Color(0xFFFCFBF8)
val PaperDeep = Color(0xFFF3F3EE)
val Ink = Color(0xFF263632)
val InkSoft = Color(0xFF6D7874)
val Outline = Color(0xFFE2E6DF)
val Accent = Color(0xFF10796C)
val AccentSoft = Color(0xFFDDEFE8)
val CardWhite = Color(0xFFFFFFFF)

private val scheme = lightColorScheme(
    primary = Accent,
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
