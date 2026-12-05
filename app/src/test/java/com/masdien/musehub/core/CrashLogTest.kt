package com.masdien.musehub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.0.10 — CrashLog (murni JVM).
 *
 * Aturan yang dikunci:
 * - Jejak crash DIREDAKSI: nilai token/cookie/password/secret/auth
 *   (baik `kunci=nilai` maupun parameter query URL) diganti
 *   `[redacted]` — tidak ada secret yang lolos ke file jejak.
 * - Nama kelas/metode/file/baris TIDAK disentuh — jejak tetap bisa
 *   dipakai pinpoint penyebab crash.
 * - `formatCrash` memuat rantai exception + stack trace, dibatasi
 *   [CrashLog.MAX_CHARS].
 */
class CrashLogTest {

    @Test
    fun `redact menyamarkan nilai token dan cookie`() {
        val input = "java.lang.IllegalStateException: token=abc123xyz " +
            "cookie: sess=def456; url=https://x.test/?auth=secret789&other=keep"
        val out = CrashLog.redact(input)
        assertFalse(out.contains("abc123xyz"))
        assertFalse(out.contains("sess=def456"))
        assertFalse(out.contains("secret789"))
        // Nilai yang bukan rahasia tetap ada.
        assertTrue(out.contains("other=keep"))
        assertTrue(out.contains("[redacted]"))
    }

    @Test
    fun `redact menyamarkan password dan api key`() {
        val input = "password=hunter2 api_key=AKIA123456 secret=topsecret"
        val out = CrashLog.redact(input)
        assertFalse(out.contains("hunter2"))
        assertFalse(out.contains("AKIA123456"))
        assertFalse(out.contains("topsecret"))
    }

    @Test
    fun `redact tidak mengubah nama kelas dan baris stack trace`() {
        val input = "at com.masdien.musehub.ui.relay.RoomChatScreen.refresh(" +
            "RoomChatScreen.kt:123)\n" +
            "at com.masdien.musehub.core.TokenBridge.read(TokenBridge.kt:45)"
        val out = CrashLog.redact(input)
        assertEquals(input, out)
    }

    @Test
    fun `formatCrash memuat rantai exception dan dibatasi panjangnya`() {
        val cause = IllegalArgumentException("slot tidak dikenal: acc_xx")
        val e = IllegalStateException("gagal membuat room", cause)
        val out = CrashLog.formatCrash(e, "main", 1_767_000_000_000L)
        assertTrue(out.contains("IllegalStateException"))
        assertTrue(out.contains("gagal membuat room"))
        assertTrue(out.contains("Caused by: java.lang.IllegalArgumentException"))
        assertTrue(out.contains("slot tidak dikenal: acc_xx"))
        assertTrue(out.length <= CrashLog.MAX_CHARS)
    }

    @Test
    fun `formatCrash meredaksi secret di pesan exception`() {
        val e = RuntimeException("gagal auth: token=tok_rahasiabanget123")
        val out = CrashLog.formatCrash(e, "main", 1_767_000_000_000L)
        assertFalse(out.contains("tok_rahasiabanget123"))
        assertTrue(out.contains("token=[redacted]"))
    }
}
