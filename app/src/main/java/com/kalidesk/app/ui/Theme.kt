package com.kalidesk.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Bg = Color(0xFF0B0F14)
val Surface1 = Color(0xFF131A22)
val Surface2 = Color(0xFF1C2530)
val Accent = Color(0xFF3BA55C)
val KaliBlue = Color(0xFF367BF0)
val TextMain = Color(0xFFE6EDF3)
val TextDim = Color(0xFF9AA7B4)

private val scheme = darkColorScheme(
    primary = KaliBlue,
    onPrimary = Color.White,
    secondary = Accent,
    onSecondary = Color(0xFF04140A),
    background = Bg,
    onBackground = TextMain,
    surface = Surface1,
    onSurface = TextMain,
    surfaceVariant = Surface2,
    onSurfaceVariant = TextDim,
    error = Color(0xFFFF6B6B),
)

@Composable
fun KaliTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, content = content)
}
