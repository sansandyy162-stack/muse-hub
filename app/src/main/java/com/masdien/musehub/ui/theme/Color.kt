package com.masdien.musehub.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Palet Muse Hub — dark neon (utama, sesuai referensi-dashboard) + light.
 * Keduanya proper, bukan invert asal: light memakai permukaan putih dengan
 * aksen neon yang sama tapi teks gelap.
 */
object MuseHubColors {
    // Aksen neon (dipakai di kedua tema).
    val NeonPurple = Color(0xFF8B5CF6)
    val NeonPink = Color(0xFFEC4899)
    val NeonCyan = Color(0xFF22D3EE)
    val NeonBlue = Color(0xFF3B82F6)
    val NeonGreen = Color(0xFF22C55E)
    val NeonAmber = Color(0xFFF59E0B)

    // Dark (utama).
    val DarkBackground = Color(0xFF0B0E14)
    val DarkSurface = Color(0xFF171B26)
    val DarkSurfaceVariant = Color(0xFF1F2433)
    val DarkBorder = Color(0xFF2E3550)
    val DarkText = Color(0xFFF2F4F8)
    val DarkTextSecondary = Color(0xFF9AA3B2)
    val DarkTopBar = Color(0xFF12151F)

    // Light.
    val LightBackground = Color(0xFFF4F5FA)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceVariant = Color(0xFFEDEFF7)
    val LightBorder = Color(0xFFD9DDEA)
    val LightText = Color(0xFF141824)
    val LightTextSecondary = Color(0xFF5B6478)
    val LightTopBar = Color(0xFFFFFFFF)

    // Teks header tab WebView — keputusan user 5 Des 2026 (bug v1.0.0):
    // tema gelap → broken white, tema terang → hitam. Dipakai eksplisit
    // di ChatScreen + sebagai onSurface/onBackground skema (Theme.kt),
    // supaya teks otomatis ikut tema dan tidak pernah gelap-di-atas-hitam.
    val TabTextDark = Color(0xFFF5F5F0)
    val TabTextLight = Color(0xFF000000)

    // Latar tab AKTIF di header tab browser (ChatScreen): harus jelas
    // beda dari latar bar (surfaceVariant) di KEDUA tema.
    // Dark: 0xFF2A3040 lebih terang dari bar 0xFF1F2433.
    // Light: putih, beda dari bar 0xFFEDEFF7.
    val TabActiveDark = Color(0xFF2A3040)
    val TabActiveLight = Color(0xFFFFFFFF)

    // Status.
    val Danger = Color(0xFFEF4444)
    val Warning = Color(0xFFEAB308)
    val Success = Color(0xFF22C55E)

    /**
     * Warna bar token free — keputusan v0.36 yang dipertahankan:
     * hijau > 50%, kuning 20–50%, merah < 20%.
     */
    fun tokenColor(freePercent: Int): Color = when {
        freePercent > 50 -> Success
        freePercent >= 20 -> Warning
        else -> Danger
    }
}
