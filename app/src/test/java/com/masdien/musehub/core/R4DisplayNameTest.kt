package com.masdien.musehub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test R4 — penyatuan nama tampil + label kursi netral.
 *
 * MURNI JVM (tanpa Context Android): yang diuji adalah logika
 * prioritas nama ([AccountStore.resolveDisplayName]) dan label kursi
 * ([AccountRegistry.slotLabel]). [AccountStore.displayName] sendiri
 * hanya delegasi ke fungsi murni ini (baca SharedPreferences).
 *
 * Aturan yang dikunci (diputus R4):
 * - nama terdeteksi dari sesi MENANG atas nama manual/nickname;
 * - nama manual hanya tampil bila nama sesi belum ada;
 * - sesi kedaluwarsa → nama terdeteksi DIABAIKAN (basi);
 * - tidak ada nama apa pun → "Mendeteksi…";
 * - suffix slot mentah (acc_dhy/…) TIDAK PERNAH jadi label tampil —
 *   kursi disebut "Slot N" (nomor urut registry).
 */
class R4DisplayNameTest {

    // ---- Prioritas nama tampil ------------------------------------------

    @Test
    fun resolveDisplayName_detectedBeatsManualNickname() {
        // Nama manual "Label Lama" (diketik di dialog tambah akun)
        // TIDAK PERNAH menutupi nama sesi "Dhy Asli".
        assertEquals(
            "Dhy Asli",
            AccountStore.resolveDisplayName(
                saved = "Label Lama",
                isManual = true,
                detectedName = "Dhy Asli",
            ),
        )
    }

    @Test
    fun resolveDisplayName_manualShownOnlyWhenNoDetected() {
        assertEquals(
            "Label Lama",
            AccountStore.resolveDisplayName(
                saved = "Label Lama",
                isManual = true,
                detectedName = null,
            ),
        )
        assertEquals(
            "Label Lama",
            AccountStore.resolveDisplayName(
                saved = "Label Lama",
                isManual = true,
                detectedName = "   ",
            ),
        )
    }

    @Test
    fun resolveDisplayName_savedNameFallsBackWhenNoDetectedNoManual() {
        assertEquals(
            "Nama Lama",
            AccountStore.resolveDisplayName(
                saved = "Nama Lama",
                isManual = false,
                detectedName = null,
            ),
        )
    }

    @Test
    fun resolveDisplayName_nothingKnown_isDetecting() {
        assertEquals(
            AccountStore.DETECTING_LABEL,
            AccountStore.resolveDisplayName(
                saved = "",
                isManual = false,
                detectedName = null,
            ),
        )
        assertEquals(
            AccountStore.DETECTING_LABEL,
            AccountStore.resolveDisplayName(
                saved = "   ",
                isManual = true,
                detectedName = "  ",
            ),
        )
    }

    @Test
    fun resolveDisplayName_expiredSession_ignoresDetected() {
        // Sesi kedaluwarsa: nama terdeteksi lama ("Dhy Asli") basi —
        // tampilkan nickname / "Mendeteksi…", bukan nama basi itu.
        assertEquals(
            "Label Lama",
            AccountStore.resolveDisplayName(
                saved = "Label Lama",
                isManual = true,
                detectedName = "Dhy Asli",
                sessionExpired = true,
            ),
        )
        assertEquals(
            AccountStore.DETECTING_LABEL,
            AccountStore.resolveDisplayName(
                saved = "",
                isManual = false,
                detectedName = "Dhy Asli",
                sessionExpired = true,
            ),
        )
    }

    // ---- Label kursi netral ----------------------------------------------

    @Test
    fun slotLabel_registryOrder_neutral() {
        // Kursi tetap: urutan registry, BUKAN penghuni. Myong yang
        // duduk di acc_dhy tetap "Slot 1" — suffix acc_dhy tidak
        // pernah tampil.
        assertEquals("Slot 1", AccountRegistry.slotLabel("acc_dhy"))
        assertEquals("Slot 2", AccountRegistry.slotLabel("acc_elio"))
        assertEquals("Slot 3", AccountRegistry.slotLabel("acc_myon"))
        assertEquals("Slot 4", AccountRegistry.slotLabel("acc_04"))
        assertEquals("Slot 10", AccountRegistry.slotLabel("acc_10"))
    }

    @Test
    fun slotLabel_unknownSlot_returnsIdForDebugging() {
        assertEquals("acc_tidak_ada", AccountRegistry.slotLabel("acc_tidak_ada"))
    }

    @Test
    fun slotLabel_neverLeaksRawSuffix() {
        for (slot in AccountRegistry.slots) {
            val label = AccountRegistry.slotLabel(slot.id)
            assertTrue("label $label membocorkan suffix", !label.contains("acc_"))
            assertTrue("label $label", label.startsWith("Slot "))
        }
    }
}
