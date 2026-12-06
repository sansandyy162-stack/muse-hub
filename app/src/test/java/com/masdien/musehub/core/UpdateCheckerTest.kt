package com.masdien.musehub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.0.13 — [UpdateChecker.compareVersions] (murni JVM).
 *
 * Perbandingan versi dipakai untuk memutuskan ada/tidaknya update
 * APK; toggle notifikasi update di Setting mengandalkan hasil ini
 * (saat toggle mati, cek tidak jalan sama sekali — lihat
 * [UpdateChecker.checkForUpdate]).
 */
class UpdateCheckerTest {

    @Test
    fun newerVersionIsGreater() {
        assertTrue(UpdateChecker.compareVersions("1.0.13", "1.0.12") > 0)
        assertTrue(UpdateChecker.compareVersions("1.1.0", "1.0.12") > 0)
        assertTrue(UpdateChecker.compareVersions("2.0.0", "1.9.9") > 0)
    }

    @Test
    fun olderVersionIsSmaller() {
        assertTrue(UpdateChecker.compareVersions("1.0.11", "1.0.12") < 0)
        assertTrue(UpdateChecker.compareVersions("0.9", "0.10") < 0)
    }

    @Test
    fun equalVersionsCompareZero() {
        assertEquals(0, UpdateChecker.compareVersions("1.0.12", "1.0.12"))
        assertEquals(0, UpdateChecker.compareVersions("v1.0.12", "1.0.12"))
        assertEquals(0, UpdateChecker.compareVersions("1.0.12-debug", "1.0.12"))
        assertEquals(0, UpdateChecker.compareVersions("1.0.12-tahap1", "1.0.12"))
    }

    @Test
    fun numericSegmentsNotLexicographic() {
        // "0.9" < "0.10" — per segmen angka, bukan string.
        assertTrue(UpdateChecker.compareVersions("0.10", "0.9") > 0)
        assertTrue(UpdateChecker.compareVersions("1.0.9", "1.0.10") < 0)
    }

    @Test
    fun currentReleaseLineComparisons() {
        // Lini rilis 1.0.16 → 1.0.17 (auto-update v1.0.17).
        assertTrue(UpdateChecker.compareVersions("1.0.17", "1.0.16") > 0)
        assertTrue(UpdateChecker.compareVersions("1.0.16", "1.0.17") < 0)
        assertEquals(0, UpdateChecker.compareVersions("v1.0.16", "1.0.16"))
    }
}
