package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val NesDarkColorScheme =
  darkColorScheme(
    primary = NesRed,
    onPrimary = Color.White,
    secondary = NesCard,
    onSecondary = NesLightGray,
    tertiary = NesRedDark,
    background = NesBlack,
    onBackground = NesLightGray,
    surface = NesPanel,
    onSurface = NesLightGray,
    surfaceVariant = NesCard,
    onSurfaceVariant = NesMutedGray,
  )

@Composable
fun NesPlayerTheme(content: @Composable () -> Unit) {
  MaterialTheme(colorScheme = NesDarkColorScheme, typography = Typography, content = content)
}
