package com.masdien.musehub.core.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test setting proxy (v1.0.36): validasi, keadaan usable,
 * dan — yang paling penting — password TIDAK PERNAH bocor ke
 * toString/ringkasan/sidik jari/JSON tersimpan.
 */
class ProxySettingsTest {

    @Test
    fun `default nonaktif dan tidak usable`() {
        val settings = ProxySettings.DISABLED
        assertFalse(settings.enabled)
        assertFalse(settings.isUsable)
        assertTrue(settings.validationErrors().isEmpty())
    }

    @Test
    fun `nonaktif menerima isi field apa pun`() {
        val settings = ProxySettings(
            enabled = false,
            host = "bukan host valid!!!",
            port = -5,
        )
        assertTrue(settings.validationErrors().isEmpty())
        assertFalse(settings.isUsable)
    }

    @Test
    fun `aktif valid dengan auth usable`() {
        val settings = ProxySettings(
            enabled = true,
            host = "203.0.113.10",
            port = 8888,
            username = "user1",
            password = "rahasia-kuat",
        )
        assertTrue(settings.validationErrors().isEmpty())
        assertTrue(settings.isUsable)
        assertTrue(settings.hasAuth)
    }

    @Test
    fun `aktif valid tanpa auth usable`() {
        val settings = ProxySettings(
            enabled = true,
            host = "proxy.contoh.com",
            port = 3128,
        )
        assertTrue(settings.isUsable)
        assertFalse(settings.hasAuth)
    }

    @Test
    fun `host kosong saat aktif tidak valid`() {
        val settings = ProxySettings(enabled = true, host = "  ", port = 8888)
        assertFalse(settings.validationErrors().isEmpty())
        assertFalse(settings.isUsable)
    }

    @Test
    fun `host dengan skema ditolak`() {
        val settings = ProxySettings(
            enabled = true,
            host = "http://203.0.113.10",
            port = 8888,
        )
        assertFalse(settings.validationErrors().isEmpty())
        assertFalse(settings.isUsable)
    }

    @Test
    fun `host dengan port menempel ditolak`() {
        val settings = ProxySettings(
            enabled = true,
            host = "203.0.113.10:8888",
            port = 8888,
        )
        assertFalse(settings.validationErrors().isEmpty())
    }

    @Test
    fun `port di luar rentang ditolak`() {
        for (port in listOf(-1, 0, 65536, 99999)) {
            val settings = ProxySettings(
                enabled = true,
                host = "203.0.113.10",
                port = port,
            )
            assertFalse("port $port harus ditolak", settings.validationErrors().isEmpty())
            assertFalse(settings.isUsable)
        }
    }

    @Test
    fun `password tanpa username ditolak`() {
        val settings = ProxySettings(
            enabled = true,
            host = "203.0.113.10",
            port = 8888,
            username = "",
            password = "rahasia",
        )
        assertFalse(settings.validationErrors().isEmpty())
        assertFalse(settings.isUsable)
    }

    @Test
    fun `password tidak bocor ke toString ringkasan dan sidik jari`() {
        val secret = "password-super-rahasia-123"
        val settings = ProxySettings(
            enabled = true,
            host = "203.0.113.10",
            port = 8888,
            username = "user-rahasia",
            password = secret,
        )
        assertFalse(settings.toString().contains(secret))
        assertFalse(settings.redactedSummary().contains(secret))
        assertFalse(settings.fingerprint().contains(secret))
        // Username juga kredensial — tidak ikut ringkasan/toString.
        assertFalse(settings.toString().contains("user-rahasia"))
        assertFalse(settings.redactedSummary().contains("user-rahasia"))
        // Ringkasan tetap informatif: host:port + penanda auth.
        assertTrue(settings.redactedSummary().contains("203.0.113.10:8888"))
        assertTrue(settings.redactedSummary().contains("auth: ya"))
    }

    @Test
    fun `sidik jari berubah saat konfigurasi berubah`() {
        val base = ProxySettings(
            enabled = true,
            host = "203.0.113.10",
            port = 8888,
            username = "u",
            password = "p",
        )
        assertEquals(base.fingerprint(), base.copy().fingerprint())
        assertFalse(base.fingerprint() == base.copy(port = 3128).fingerprint())
        assertFalse(base.fingerprint() == base.copy(enabled = false).fingerprint())
        assertFalse(base.fingerprint() == base.copy(host = "198.51.100.7").fingerprint())
    }

    @Test
    fun `encode decode store round trip tanpa password mentah`() {
        val settings = ProxySettings(
            enabled = true,
            host = "203.0.113.10",
            port = 8888,
            username = "user1",
            password = "password-mentah-jangan-disimpan",
        )
        // Store mengenkripsi password sebelum encode; di sini
        // ciphertext disimulasikan string lain.
        val encoded = ProxySettingsStore.encode(settings, "iv64:cipher64")
        assertFalse(encoded.contains("password-mentah-jangan-disimpan"))
        val decoded = ProxySettingsStore.decode(encoded)
        assertTrue(decoded != null)
        assertEquals(true, decoded!!.settings.enabled)
        assertEquals("203.0.113.10", decoded.settings.host)
        assertEquals(8888, decoded.settings.port)
        assertEquals("user1", decoded.settings.username)
        assertEquals("", decoded.settings.password)
        assertEquals("iv64:cipher64", decoded.passwordEnc)
    }

    @Test
    fun `decode json rusak mengembalikan null`() {
        assertEquals(null, ProxySettingsStore.decode("bukan json"))
        assertEquals(null, ProxySettingsStore.decode(""))
    }
}
