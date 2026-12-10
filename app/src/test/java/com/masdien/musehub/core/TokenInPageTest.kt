package com.masdien.musehub.core

import com.masdien.musehub.refreshTokensMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Jalur in-page Turbopack Android (v1.0.30) — port IN_PAGE_QUOTA_JS
 * Windows v1.0.29.
 *
 * Evaluasi JS live di WebView sungguhan TIDAK bisa dibuktikan dari VM;
 * yang diuji di sini: payload yang dikirim (marker + larangan baca
 * secret), orkestrasi (in-page dulu, POST cadangan), pesan watchdog
 * per tahap, pesan toast refresh, dan parse label token tambahan.
 * Perilaku JS end-to-end dibuktikan mock Node
 * (app/scripts/test-token-inpage.mjs, langkah CI build-apk.yml).
 */
class TokenInPageTest {

    @Test
    fun inPagePayloadPresent() {
        val js = TokenJs.TOKEN_JS
        listOf(
            "fetchQuotaInPage",
            "findInPageSubNode",
            "globalThis.TURBOPACK",
            "createServerReference",
            "preloadHatchSettingsData",
            "callServer",
            "fetchSubscriptionAction",
            "onTokenDiagnostic",
            "__museInPageDiag",
            "__musehubTp",
            "fetchQuotaPost",
        ).forEach { marker ->
            assertTrue("TOKEN_JS harus memuat $marker", js.contains(marker))
        }
    }

    @Test
    fun inPagePayloadNeverReadsSecrets() {
        val js = TokenJs.TOKEN_JS
        listOf("localStorage", "sessionStorage", "document.cookie").forEach { forbidden ->
            assertFalse("TOKEN_JS tidak boleh memuat $forbidden", js.contains(forbidden))
        }
    }

    @Test
    fun inPageRunsBeforePostFallback() {
        val js = TokenJs.TOKEN_JS
        assertTrue(
            "orkestrator harus mencoba in-page dulu lalu POST",
            js.contains("fetchQuotaInPage().catch(function() { return fetchQuotaPost(); })"),
        )
        assertTrue(
            "entry point harus memakai orkestrator",
            js.contains("fetchQuota().then(function(parsed)"),
        )
        assertFalse(
            "tidak boleh ada pemanggil fetchQuotaDirect tersisa",
            js.contains("fetchQuotaDirect("),
        )
    }

    @Test
    fun inPageTriesRenamedQuotaActions() {
        val js = TokenJs.TOKEN_JS
        assertTrue(
            "in-page harus mencoba aksi lain bernama subscription/quota/usage",
            js.contains("/subscription|quota|usage/i.test(a.name)"),
        )
    }

    @Test
    fun watchdogInPageStagesAreSpecific() {
        val msg = TokenBridge.watchdogMessage("inpage_no_action")
        assertTrue("pesan harus menyebut aksi langganan", msg.contains("aksi langganan tidak ditemukan"))
        assertTrue("pesan harus menyebut Settings", msg.contains("Settings"))
        val generic = TokenBridge.watchdogMessage("tahap_tidak_dikenal_xyz")
        assertFalse("pesan in-page harus berbeda dari generik", msg == generic)
        assertEquals(
            "halaman tidak memuat Turbopack",
            TokenBridge.inPageStageMessage("inpage_no_turbopack"),
        )
        assertEquals("jalur in-page gagal", TokenBridge.inPageStageMessage("inpage_tidak_dikenal"))
    }

    @Test
    fun sanitizeTokenDiagnostic() {
        assertEquals("", TokenBridge.sanitizeTokenDiagnostic("   "))
        assertEquals("in-page: ok", TokenBridge.sanitizeTokenDiagnostic("  in-page: ok\n"))
        assertEquals(
            TokenBridge.MAX_TOKEN_DIAGNOSTIC_CHARS,
            TokenBridge.sanitizeTokenDiagnostic("x".repeat(3000)).length,
        )
    }

    @Test
    fun refreshTokensMessageCases() {
        assertEquals("Belum ada akun yang login.", refreshTokensMessage(emptyList(), 0, 0))
        assertEquals("Mengecek token 2 akun…", refreshTokensMessage(emptyList(), 2, 2))
        assertEquals(
            "Akun Elio belum dibuka — buka akunnya dulu supaya token bisa dicek.",
            refreshTokensMessage(listOf("Elio"), 0, 1),
        )
        assertEquals(
            "Mengecek token 1 akun. Akun Elio belum dibuka — buka akunnya dulu supaya token bisa dicek.",
            refreshTokensMessage(listOf("Elio"), 1, 2),
        )
        assertTrue(
            "nama ke-4 diringkas jadi +1 lagi",
            refreshTokensMessage(listOf("A", "B", "C", "D"), 0, 4).contains("+1 lagi"),
        )
    }

    @Test
    fun parseExtraUsedPercentCases() {
        assertEquals(1, parseExtraUsedPercent("1% used (29B tokens left)"))
        assertEquals(1, parseExtraUsedPercent("290M of 29B used"))
        assertEquals(1, parseExtraUsedPercent("remaining 28.7B of 29B"))
        assertNull(parseExtraUsedPercent("Tanpa batas"))
        assertEquals("29B", parseExtraTotalLabel("1% used (29B tokens left)"))
    }
}
