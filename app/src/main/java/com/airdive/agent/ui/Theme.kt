package com.airdive.agent.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object AirDiveColors {
    val Background = Color(0xFF070B14)
    val Surface = Color(0xFF0F172A)
    val SurfaceVariant = Color(0xFF17233A)
    val Border = Color(0xFF23324D)
    val Primary = Color(0xFF38BDF8)
    val Secondary = Color(0xFFA78BFA)
    val Success = Color(0xFF34D399)
    val Warning = Color(0xFFFBBF24)
    val Danger = Color(0xFFF87171)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFF94A3B8)
}

private val AirDiveDarkColorScheme = darkColorScheme(
    primary = AirDiveColors.Primary,
    onPrimary = Color(0xFF06131F),
    secondary = AirDiveColors.Secondary,
    onSecondary = Color(0xFF140D29),
    background = AirDiveColors.Background,
    onBackground = AirDiveColors.TextPrimary,
    surface = AirDiveColors.Surface,
    onSurface = AirDiveColors.TextPrimary,
    surfaceVariant = AirDiveColors.SurfaceVariant,
    onSurfaceVariant = AirDiveColors.TextSecondary,
    error = AirDiveColors.Danger
)

@Composable
fun AirDiveTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AirDiveDarkColorScheme,
        content = content
    )
}
