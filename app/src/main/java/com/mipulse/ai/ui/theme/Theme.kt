package com.mipulse.ai.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Accent = Color(0xFFFF8A4C)
val AccentDeep = Color(0xFFE2542A)
val Blue = Color(0xFF6FB6FF)
val Mint = Color(0xFF8FE3C8)
val Bg = Color(0xFF0A0F1C)
val Surface1 = Color(0xFF121A2B)
val Surface2 = Color(0xFF1A2334)
val Line = Color(0xFF25314A)
val TextPri = Color(0xFFE8EEF9)
val TextSec = Color(0xFF93A1B8)
val Danger = Color(0xFFFF6B6B)

private val scheme = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF2B1300),
    primaryContainer = AccentDeep,
    onPrimaryContainer = Color(0xFF2B1300),
    secondary = Blue,
    onSecondary = Color(0xFF00182E),
    tertiary = Mint,
    background = Bg,
    onBackground = TextPri,
    surface = Surface1,
    onSurface = TextPri,
    surfaceVariant = Surface2,
    onSurfaceVariant = TextSec,
    outline = Line,
    error = Danger
)

private val type = Typography(
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontSize = 13.5.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium)
)

@Composable
fun MiPulseTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = type, content = content)
}
