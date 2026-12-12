package com.masdien.musehub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Identitas email sesi live (v1.0.35, bug 6) — kartu dashboard harus
 * menampilkan akun yang sedang dipakai, bukan email lama yang diketik
 * manual saat tambah akun. Yang diuji di sini: validasi + resolusi
 * tampilan + keputusan invalidasi token (murni). Deteksi dari halaman
 * (JS) dan penyimpanan lintas proses TIDAK bisa dibuktikan dari VM —
 * itu wajib diuji user di HP nyata.
 */
class AccountEmailTest {

    @Test
    fun validEmailsAccepted() {
        assertTrue(MuseAccountBridge.isValidEmail("masdien321@gmail.com"))
        assertTrue(MuseAccountBridge.isValidEmail("nama.user+tag@sub.domain.co.id"))
        assertTrue(MuseAccountBridge.isValidEmail("a@b.co"))
    }

    @Test
    fun invalidEmailsRejected() {
        assertFalse(MuseAccountBridge.isValidEmail(""))
        assertFalse(MuseAccountBridge.isValidEmail("   "))
        assertFalse(MuseAccountBridge.isValidEmail("bukan-email"))
        assertFalse(MuseAccountBridge.isValidEmail("a@b"))
        assertFalse(MuseAccountBridge.isValidEmail("a@b."))
        assertFalse(MuseAccountBridge.isValidEmail("@b.com"))
        assertFalse(MuseAccountBridge.isValidEmail("a b@c.com"))
        assertFalse(MuseAccountBridge.isValidEmail("a".repeat(101) + "@b.com"))
    }

    @Test
    fun displayEmailPrefersDetected() {
        assertEquals(
            "baru@gmail.com",
            MuseAccountBridge.resolveDisplayEmail("baru@gmail.com", "lama@gmail.com"),
        )
        // Belum terdeteksi: fallback email tersimpan.
        assertEquals(
            "lama@gmail.com",
            MuseAccountBridge.resolveDisplayEmail("", "lama@gmail.com"),
        )
        assertEquals(
            "lama@gmail.com",
            MuseAccountBridge.resolveDisplayEmail("   ", "lama@gmail.com"),
        )
        // Keduanya kosong: jujur kosong (kartu menampilkan
        // "Email belum terdeteksi").
        assertEquals("", MuseAccountBridge.resolveDisplayEmail("", ""))
    }

    @Test
    fun tokenInvalidatedWhenDetectedEmailChanges() {
        // Email terdeteksi berubah dari nilai lama yang sudah ada.
        assertTrue(
            MuseAccountBridge.shouldInvalidateTokenOnEmailChange(
                oldDetected = "lama@gmail.com",
                newDetected = "baru@gmail.com",
                storedEmail = "lama@gmail.com",
            ),
        )
        // Email sama: tidak ada yang berubah.
        assertFalse(
            MuseAccountBridge.shouldInvalidateTokenOnEmailChange(
                oldDetected = "sama@gmail.com",
                newDetected = "sama@gmail.com",
                storedEmail = "sama@gmail.com",
            ),
        )
        // Email baru kosong: bukan pergantian.
        assertFalse(
            MuseAccountBridge.shouldInvalidateTokenOnEmailChange(
                oldDetected = "lama@gmail.com",
                newDetected = "",
                storedEmail = "lama@gmail.com",
            ),
        )
    }

    @Test
    fun tokenInvalidatedOnFirstDetectionDifferentFromStored() {
        // Pertama kali terdeteksi, tapi berbeda dari email tersimpan:
        // token lama dibaca saat akun lain yang login.
        assertTrue(
            MuseAccountBridge.shouldInvalidateTokenOnEmailChange(
                oldDetected = "",
                newDetected = "baru@gmail.com",
                storedEmail = "lama@gmail.com",
            ),
        )
        // Pertama kali terdeteksi dan sama dengan email tersimpan:
        // tidak ada bukti pergantian — token dipertahankan.
        assertFalse(
            MuseAccountBridge.shouldInvalidateTokenOnEmailChange(
                oldDetected = "",
                newDetected = "sama@gmail.com",
                storedEmail = "sama@gmail.com",
            ),
        )
        // Pertama kali terdeteksi, email tersimpan kosong: tidak ada
        // pembanding — token dipertahankan.
        assertFalse(
            MuseAccountBridge.shouldInvalidateTokenOnEmailChange(
                oldDetected = "",
                newDetected = "baru@gmail.com",
                storedEmail = "",
            ),
        )
    }
}
