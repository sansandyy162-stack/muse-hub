package com.masdien.musehub.ui.settings

import com.masdien.musehub.core.AutoSleep
import com.masdien.musehub.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.0.13 — logika murni layar Setting (JVM).
 *
 * Yang diuji di sini: format versi APK, pemetaan mode tema
 * gelap/terang, dan pilihan durasi non-aktif. Persistensi
 * SharedPreferences-nya (tema, durasi, toggle update) tidak bisa
 * diuji di JVM tanpa Robolectric — diverifikasi lewat CI build +
 * tes live; kuncinya didokumentasikan di SettingsScreen.
 */
class SettingsTest {

    @Test
    fun formatAppVersionShowsNameAndCode() {
        assertEquals("1.0.12 (12)", formatAppVersion("1.0.12", 12))
        assertEquals("1.0.13 (13)", formatAppVersion("1.0.13", 13))
    }

    @Test
    fun themeModeOfDarkBooleanIsDark() {
        assertEquals(ThemeMode.DARK, ThemeMode.of(true))
        assertTrue(ThemeMode.of(true).isDark())
    }

    @Test
    fun themeModeOfLightBooleanIsLight() {
        assertEquals(ThemeMode.LIGHT, ThemeMode.of(false))
        assertFalse(ThemeMode.of(false).isDark())
    }

    @Test
    fun themeModeRoundTripThroughBoolean() {
        // Boolean simpanan (dark_theme) → mode → boolean kembali.
        assertTrue(ThemeMode.of(true).isDark())
        assertFalse(ThemeMode.of(false).isDark())
        assertEquals(ThemeMode.DARK, ThemeMode.of(ThemeMode.DARK.isDark()))
        assertEquals(ThemeMode.LIGHT, ThemeMode.of(ThemeMode.LIGHT.isDark()))
    }

    @Test
    fun autoSleepOptionsAre15_30_60_Off() {
        assertEquals(listOf(15, 30, 60, AutoSleep.OFF), AutoSleep.OPTIONS_MINUTES)
    }

    @Test
    fun autoSleepLabels() {
        assertEquals("15 menit", AutoSleep.label(15))
        assertEquals("30 menit", AutoSleep.label(30))
        assertEquals("60 menit", AutoSleep.label(60))
        assertEquals("Mati", AutoSleep.label(AutoSleep.OFF))
    }
}
