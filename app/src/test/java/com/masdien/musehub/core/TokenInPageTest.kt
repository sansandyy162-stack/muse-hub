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

    // --- v1.0.31: reload segar + fallback DOM teks pengaturan ---

    @Test
    fun freshReloadPayloadPresent() {
        val js = TokenJs.TOKEN_JS
        listOf(
            "onTokenRequestFreshReload",
            "parseSettingsQuotaText",
            "__museParseSettingsQuotaText",
            "__museReloadInfo",
            "pageAgeText",
            "bundleTag",
            "cache: 'reload'",
        ).forEach { marker ->
            assertTrue("TOKEN_JS harus memuat $marker", js.contains(marker))
        }
        assertFalse(
            "resolusi ID tidak boleh memakai cache force-cache lagi",
            js.contains("cache: 'force-cache'"),
        )
        assertTrue(
            "JS harus minta reload saat pemanggilan ditolak not found",
            js.contains("was not found on the server"),
        )
    }

    @Test
    fun formatPageAgeCases() {
        assertEquals("baru saja", TokenBridge.formatPageAge(0L))
        assertEquals("baru saja", TokenBridge.formatPageAge(59_000L))
        assertEquals("45 mnt", TokenBridge.formatPageAge(45L * 60_000L))
        assertEquals("2 jam", TokenBridge.formatPageAge(2L * 60L * 60_000L))
        assertEquals("3 hari", TokenBridge.formatPageAge(3L * 24L * 60L * 60_000L))
    }

    @Test
    fun extractActionIdHexCases() {
        assertEquals(
            "40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63",
            TokenBridge.extractActionIdHex(
                "in-page: call_failed | Server Action \"40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63\" was not found",
            ),
        )
        assertNull(TokenBridge.extractActionIdHex("in-page: ok tanpa id"))
        assertNull(TokenBridge.extractActionIdHex("id pendek 1234abcd"))
    }

    @Test
    fun decideFreshReloadCases() {
        // Halaman segar + tidak ada not-found -> tidak reload.
        assertFalse(TokenBridge.decideFreshReload(5L * 60_000L, false, false, false, -1L))
        // Tepat 30 menit -> belum basi (batas > 30 mnt).
        assertFalse(TokenBridge.decideFreshReload(TokenBridge.PAGE_STALE_MS, false, false, false, -1L))
        // 31 menit -> reload.
        assertTrue(TokenBridge.decideFreshReload(TokenBridge.PAGE_STALE_MS + 1L, false, false, false, -1L))
        // Action terakhir not-found -> reload walau halaman baru.
        assertTrue(TokenBridge.decideFreshReload(0L, true, false, false, -1L))
        // Tab sedang aktif -> jangan reload (draf user bisa hilang).
        assertFalse(TokenBridge.decideFreshReload(2L * 60L * 60_000L, true, true, false, -1L))
        // Sudah reload di cek ini -> jangan reload lagi.
        assertFalse(TokenBridge.decideFreshReload(2L * 60L * 60_000L, true, false, true, -1L))
        // Cooldown belum habis -> jangan reload.
        assertFalse(TokenBridge.decideFreshReload(2L * 60L * 60_000L, true, false, false, 5L * 60_000L))
        // Cooldown habis -> reload.
        assertTrue(TokenBridge.decideFreshReload(2L * 60L * 60_000L, true, false, false, 0L))
    }

    @Test
    fun reloadIdNoteCases() {
        assertEquals(
            "ID 40e0249e → 9b51f2a0",
            TokenBridge.reloadIdNote(
                "40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63",
                "9b51f2a0c4d78e9a1234567890abcdef12345678",
            ),
        )
        assertEquals(
            "ID 40e0249e → tidak dilaporkan",
            TokenBridge.reloadIdNote("40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63", null),
        )
        assertEquals(
            "ID ? → tidak dilaporkan",
            TokenBridge.reloadIdNote(null, null),
        )
    }

    // --- v1.0.32: ID fallback lama dicoba eksplisit + jejak + asal nilai ---

    @Test
    fun legacyFallbackIdTriedInPage() {
        val js = TokenJs.TOKEN_JS
        assertTrue(
            "in-page harus mencoba ID fallback lama 406cd444 sesudah default",
            js.contains("if (tryIds.indexOf(FALLBACK_SUB_ACTION_ID) === -1) tryIds.push(FALLBACK_SUB_ACTION_ID);"),
        )
        assertTrue(
            "pemindaian 0 nama action harus dilaporkan eksplisit",
            js.contains("pemindaian: ' + ((names && names.length) || 0) + ' nama action'"),
        )
        assertTrue(
            "jejak ID yang dicoba harus ada",
            js.contains("noteTriedId") && js.contains("dicoba: ' + TRIED_IDS.join(', ')"),
        )
        assertTrue(
            "ID default mati tidak boleh jadi satu-satunya kandidat tanpa jejak",
            js.contains("if (tryIds.length === 0) tryIds.push(INPAGE_DEFAULT_ACTION_ID);"),
        )
    }

    @Test
    fun postChainTriesLegacyFallback() {
        val js = TokenJs.TOKEN_JS
        assertTrue(
            "POST harus memakai rantai kandidat postWithId",
            js.contains("function postWithId(actionId)") &&
                js.contains("chain = chain.catch(function() { return postWithId(id); });"),
        )
        assertTrue(
            "POST harus mencatat tahap sa_try_ per ID yang dicoba",
            js.contains("stage('sa_try_' + String(actionId).slice(0, 8));"),
        )
        assertTrue(
            "POST sukses harus menandai asal 'post'",
            js.contains("window.__museQuotaOrigin = 'post';"),
        )
        assertTrue(
            "in-page sukses harus menandai asal 'in-page'",
            js.contains("window.__museQuotaOrigin = 'in-page';"),
        )
    }

    @Test
    fun domFallbackRunsToCompletion() {
        val js = TokenJs.TOKEN_JS
        assertTrue(
            "DOM harus memindai teks halaman dulu sebelum mengklik",
            js.contains("function startDomCheck()") &&
                js.contains("var direct = scanPageForQuota();"),
        )
        assertTrue(
            "helper pindai harus coba dialog Usage dulu lalu teks settings",
            js.contains("function scanPageForQuota()") &&
                js.contains("var direct = parseUsageDialogText();") &&
                js.contains("return parseSettingsQuotaText(bodyTxt);"),
        )
        assertTrue(
            "DOM harus melakukan pindaian terakhir sebelum menyerah",
            js.contains("var lastTry = null;") &&
                js.contains("try { lastTry = scanPageForQuota(); } catch (e) {}"),
        )
        assertTrue(
            "DOM sukses harus melaporkan tahap dom_ok + asal 'dom'",
            js.contains("stage('dom_ok');") &&
                js.contains("deliverToken(parsed, true, 'dom');"),
        )
        assertTrue(
            "cek baru harus memberi sinyal reset jejak ke Kotlin",
            js.contains("callTokenBridge('onTokenCheckStarted', []);"),
        )
        assertTrue(
            "onTokenFound harus membawa asal sebagai argumen ke-6",
            js.contains("parsed.additionalText || '', !!isUsagePage, parsed.plan || '', org"),
        )
    }

    @Test
    fun originLabelCases() {
        assertEquals("in-page (Turbopack)", TokenBridge.originLabel("in-page"))
        assertEquals("Server Action POST", TokenBridge.originLabel("post"))
        assertEquals("DOM halaman", TokenBridge.originLabel("dom"))
        assertEquals("tidak diketahui", TokenBridge.originLabel(""))
        assertEquals("tidak diketahui", TokenBridge.originLabel("asal_tidak_dikenal"))
    }

    // --- v1.0.33: diagnosis DOM fase 0 + navigasi /settings ---

    @Test
    fun domPhase0ProbePayloadPresent() {
        val js = TokenJs.TOKEN_JS
        listOf(
            "domPhase0Probe",
            "dom0: ' + parts.join(' | ')",
            "scanPageForQuota",
            "__museSkipSaCheck",
            "sa_skipped_settings",
            "a[href*=\"/settings\"]",
            "reportDomDiag(domPhase0Probe())",
        ).forEach { marker ->
            assertTrue("TOKEN_JS harus memuat $marker", js.contains(marker))
        }
        assertTrue(
            "fase 0 harus memindai ulang teks tiap tick (hydrate /settings)",
            js.contains("var tickParsed = scanPageForQuota();"),
        )
        assertTrue(
            "deadline fase 1/2/3 harus melaporkan probe ringkas",
            js.contains("reportDomDiag(domPhaseProbe(phase));"),
        )
    }

    @Test
    fun isSettingsUrlCases() {
        assertTrue(TokenBridge.isSettingsUrl("https://muse.ai/settings"))
        assertTrue(TokenBridge.isSettingsUrl("https://muse.ai/settings/billing"))
        assertTrue(TokenBridge.isSettingsUrl("https://muse.ai/settings?tab=usage"))
        assertTrue(TokenBridge.isSettingsUrl("https://app.muse.ai/settings"))
        assertFalse(TokenBridge.isSettingsUrl("https://muse.ai/"))
        assertFalse(TokenBridge.isSettingsUrl("https://muse.ai"))
        assertFalse(TokenBridge.isSettingsUrl("https://muse.ai/chat/abc123"))
        assertFalse(TokenBridge.isSettingsUrl("https://muse.ai/setting"))
        assertFalse(TokenBridge.isSettingsUrl("https://muse.ai/settingsx"))
        assertFalse(TokenBridge.isSettingsUrl("https://evil.com/settings"))
        assertFalse(TokenBridge.isSettingsUrl("https://muse.ai.evil.com/settings"))
        assertFalse(TokenBridge.isSettingsUrl(""))
        assertFalse(TokenBridge.isSettingsUrl("muse.ai/settings"))
    }

    @Test
    fun decideSettingsNavigationCases() {
        // Semua syarat terpenuhi -> navigasi.
        assertTrue(TokenBridge.decideSettingsNavigation(false, false, false))
        // Tab sedang aktif -> jangan pindah halaman user.
        assertFalse(TokenBridge.decideSettingsNavigation(true, false, false))
        // Sudah di /settings -> jangan navigasi berulang.
        assertFalse(TokenBridge.decideSettingsNavigation(false, true, false))
        // Sudah dicoba di cek ini -> max 1x per cek.
        assertFalse(TokenBridge.decideSettingsNavigation(false, false, true))
        // Semua penghalang sekaligus -> tetap jangan.
        assertFalse(TokenBridge.decideSettingsNavigation(true, true, true))
    }

    @Test
    fun traceCapacityCases() {
        assertEquals("jejak menampung 12 baris (v1.0.33)", 12, TokenBridge.MAX_TRACE_LINES)
        assertEquals("diagnostik menampung 2000 karakter (v1.0.33)", 2000, TokenBridge.MAX_TOKEN_DIAGNOSTIC_CHARS)
        assertEquals(
            "teks sepanjang batas tetap utuh",
            TokenBridge.MAX_TOKEN_DIAGNOSTIC_CHARS,
            TokenBridge.sanitizeTokenDiagnostic("x".repeat(3000)).length,
        )
    }

    @Test
    fun v1035PayloadMarkersPresent() {
        // v1.0.35: gate + tunda auto-sync (bug 3) dan deteksi email
        // sesi live (bug 6) harus ada di payload JS yang dikirim.
        val js = TokenJs.TOKEN_JS
        listOf(
            "shouldAutoSync",
            "onDetectedEmail",
            "findSettingsEmail",
            "detectEmail",
        ).forEach { marker ->
            assertTrue("TOKEN_JS harus memuat $marker", js.contains(marker))
        }
        // Auto-sync ditunda sampai halaman tenang (bukan 1500 ms lagi).
        assertTrue("auto-sync harus ditunda 4000 ms", js.contains("}, 4000);"))
        // Polling identitas diperlambat (bukan 400 ms lagi).
        assertTrue("interval identitas harus 1500 ms", js.contains("}, 1500);"))
    }
}
