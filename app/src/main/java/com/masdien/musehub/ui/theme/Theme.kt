package com.masdien.musehub.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val DarkScheme = darkColorScheme(
    primary = MuseHubColors.NeonPurple,
    secondary = MuseHubColors.NeonCyan,
    tertiary = MuseHubColors.NeonPink,
    background = MuseHubColors.DarkBackground,
    surface = MuseHubColors.DarkSurface,
    surfaceVariant = MuseHubColors.DarkSurfaceVariant,
    onBackground = MuseHubColors.TabTextDark,
    onSurface = MuseHubColors.TabTextDark,
    onSurfaceVariant = MuseHubColors.DarkTextSecondary,
    outline = MuseHubColors.DarkBorder,
    error = MuseHubColors.Danger,
)

private val LightScheme = lightColorScheme(
    primary = MuseHubColors.NeonPurple,
    secondary = MuseHubColors.NeonCyan,
    tertiary = MuseHubColors.NeonPink,
    background = MuseHubColors.LightBackground,
    surface = MuseHubColors.LightSurface,
    surfaceVariant = MuseHubColors.LightSurfaceVariant,
    onBackground = MuseHubColors.TabTextLight,
    onSurface = MuseHubColors.TabTextLight,
    onSurfaceVariant = MuseHubColors.LightTextSecondary,
    outline = MuseHubColors.LightBorder,
    error = MuseHubColors.Danger,
)

/**
 * True bila skema GELAP sedang aktif. Dikenali dari warna background
 * skema (kedua skema memakai background yang berbeda) — bukan dari
 * sistem, karena tema Muse Hub dikendalikan toggle di drawer, bukan
 * mengikuti sistem. Dipakai komponen yang butuh warna eksplisit
 * per-tema (mis. latar tab aktif di ChatScreen).
 */
@Composable
fun isDarkScheme(): Boolean =
    MaterialTheme.colorScheme.background == MuseHubColors.DarkBackground

/**
 * Tema Muse Hub. Dark neon adalah tema utama (default); light tersedia
 * lewat toggle di drawer. [darkTheme] null = ikut sistem.
 */
@Composable
fun MuseHubTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkScheme else LightScheme,
        typography = MuseHubTypography,
        content = content,
    )
}
