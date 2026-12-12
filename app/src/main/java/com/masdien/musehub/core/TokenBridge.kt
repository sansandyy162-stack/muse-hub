package com.masdien.musehub.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Toast
import com.masdien.musehub.core.store.DashboardStore
import org.json.JSONObject

/**
 * Sisi Kotlin pembaca token — dipanen dari Circle-Muse v0.28–v0.36
 * (audit-harvest.md §2.6, §2.7).
 *
 * Dipakai oleh activity akun (ChatActivity, TODO pekerja lain):
 * daftarkan SATU instance per WebView akun, inject di tiap
 * `onPageFinished` (TOKEN_JS sendiri punya guard install sekali per
 * dokumen, jadi inject ulang aman).
 *
 * Alur:
 * 1. [inject] — daftarkan bridge `MuseTokenBridge` + inject
 *    [TokenJs.TOKEN_JS]. Nama bridge persis audit §7.4, jangan diubah
 *    tanpa alasan — JS di halaman memanggil nama ini.
 * 2. [startTokenCheck] / [requestTokenCheck] — minta cek token.
 *    `requestTokenCheck()` mengecek dulu
 *    `typeof window.__museRequestTokenCheck === 'function'`, ulang
 *    max 5x tiap 800 ms; bila tetap tidak ada, inject ulang TOKEN_JS
 *    lalu panggil (bug v0.24: panggilan langsung setelah inject bisa
 *    no-op karena `evaluateJavascript` async).
 * 3. Hasil masuk lewat [onTokenFound] → simpan via
 *    [DashboardStore.saveToken] (file JSON atomik per slot + prefs
 *    fallback + broadcast bawa nilai baru, audit §2.7/§6) → teruskan
 *    ke callback [onToken] sebagai [TokenProvider.TokenState].
 *
 * Aturan toast (audit §2.6):
 * - Toast sukses HANYA bila pembacaan berasal dari dialog Usage
 *   (`isUsagePage`) dan angka valid — auto-sync senyap TIDAK PERNAH
 *   memunculkan toast.
 * - Toast "Mengecek token…" hanya untuk cek manual.
 * - Watchdog 45 detik hanya untuk cek manual; pesannya SPESIFIK per
 *   tahap terakhir (`dom_dialog_no_data` / `dom_entry_missing` /
 *   `dom_menu_closed` / `sa_*` / generik).
 *
 * v1.0.31 — reload segar sebelum cek token:
 * - Halaman yang dimuat berhari-hari lalu menjalankan bundle JS basi;
 *   ID action di bundle lama tidak dikenal server yang sudah redeploy
 *   ("was not found on the server"). Sebelum cek, [maybeReloadForFreshBundle]
 *   me-reload halaman bypass-cache bila umur halaman > [PAGE_STALE_MS]
 *   atau pemanggilan terakhir ditolak "not found"; cek diulang otomatis
 *   sesudah load ([notePageLoaded]). JS juga bisa minta reload lewat
 *   bridge `onTokenRequestFreshReload` saat pemanggilan ditolak.
 * - TIDAK reload bila tab sedang aktif (foreground) — user bisa
 *   kehilangan draf chat yang belum terkirim; info itu masuk
 *   diagnostik. Sekali reload per cek + jeda cooldown antar reload.
 * - Diagnostik mencatat umur halaman, tag bundle, info reload, dan
 *   apakah ID action berubah sesudah reload.
 * - Fallback DOM v1.0.31 juga membaca teks halaman pengaturan
 *   (`parseSettingsQuotaText` di TokenJs) tanpa klik.
 *
 * v1.0.32 — ID fallback lama dicoba eksplisit + jejak + asal nilai:
 * - JS mencoba ID fallback lama v1.0.21 (`406cd444...`, terakhir
 *   berhasil baca 7 Des) sesudah ID default 40e0249e yang mati —
 *   in-page (kandidat kedua callServer) dan POST (kandidat kedua
 *   sesudah ID hasil resolusi runtime). Pemindaian 0 nama action
 *   dilaporkan eksplisit + jejak semua ID yang dicoba.
 * - DOM 4 fase diperkuat: pindai langsung teks halaman dulu (tanpa
 *   klik), pindaian terakhir sebelum menyerah di tiap fase, tahap
 *   `dom_ok`; DOM adalah satu-satunya jalur tanpa Server Action.
 * - Jejak cek token ([diagTrace]): baris in-page + tahap POST/DOM
 *   digabung jadi satu `diagnostic` (direset tiap cek baru, kecuali
 *   retry sesudah reload segar). Setiap nilai tersimpan mencatat
 *   asalnya (`TokenInfo.origin`: in-page / post / dom).
 *
 * v1.0.33 — Server Action DEFINITIF mati + DOM mentok fase 0:
 * - Screenshot v1.0.32 (10 Des 19:53): pemindaian 0 nama action +
 *   `sa_try_406cd444` juga HTTP 409 + DOM mentok `dom_phase_0` dua
 *   kali. Satu-satunya jalur tersisa adalah DOM — dan fase 0-nya
 *   tidak pernah lolos entry.
 * - Bila fase 0 gagal ([onTokenStage] menerima `dom_entry_missing`),
 *   [navigateToSettingsForTokenCheck] menavigasi WebView akun ke
 *   `/settings` SELAMA cek ini (sekali per cek, hanya bila tab TIDAK
 *   sedang aktif, dan tidak bila sudah di /settings). Sesudah halaman
 *   /settings dimuat ([notePageLoaded]), JS dilewati SA-nya
 *   (`window.__museSkipSaCheck`, tanpa buang 10 dtk timeout in-page)
 *   dan cek diulang — pindaian teks /settings langsung yang bekerja.
 *   Sesudah cek selesai (sukses via [onTokenFound] atau gagal
 *   terminal), [restoreAfterSettingsCheck] mengembalikan tab ke
 *   halaman chat via `goBack()` (hanya bila URL masih /settings).
 * - JS melaporkan diagnosis fase 0 yang sebenarnya ke jejak
 *   (`dom0: url + title + hitungan selector + body`) — keputusan
 *   perbaikan DOM berikutnya dibaca dari jejak itu, bukan ditebak.
 * - Keputusan v1.0.31 yang menolak navigasi paksa ke /settings
 *   DIEVALUASI ULANG di sini: klik-klik 4 fase memang tidak bisa
 *   mencapai UI Usage karena entry-nya hilang (dom_phase_0 dua kali),
 *   jadi navigasi langsung adalah jalurnya — dengan pengaman tab
 *   aktif + sekali per cek + kembali sesudah cek.
 *
 * Semua callback `@JavascriptInterface` jalan di thread JS WebView,
 * bukan main thread — semua kerja di sini di-post ke main thread.
 */
class TokenBridge(
    context: Context,
    private val slotId: String,
    private val isForeground: () -> Boolean = { true },
    private val onToken: (TokenProvider.TokenState) -> Unit,
) {

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var webView: WebView? = null
    private var bridgeAdded = false

    /** Tahap terakhir yang dilaporkan JS (sa_*, dom_*). */
    private var lastStage: String = ""

    /** True selama "Cek token" manual menunggu hasil. */
    private var manualCheckActive = false
    private var watchdogRunnable: Runnable? = null

    /** Waktu muat halaman terakhir (diisi [notePageLoaded]). */
    private var pageLoadedAtMs: Long = 0L
    /** Pemanggilan action terakhir ditolak server "not found". */
    private var lastActionNotFound: Boolean = false
    /** ID action (hex 40–64) terakhir yang dicoba — dari diagnostik. */
    private var lastAttemptedActionId: String? = null
    /** Info reload segar yang baru selesai — dipakai diagnostik berikutnya. */
    private var preReloadActionId: String? = null
    private var preReloadPageAgeText: String = ""
    private var pendingReloadCheck: Boolean = false
    private var reloadAttemptedThisCheck: Boolean = false
    private var lastReloadAtMs: Long = 0L
    private var reloadCacheBypassActive: Boolean = false
    /** Navigasi ke /settings untuk cek token sedang menunggu (v1.0.33). */
    private var pendingSettingsCheck: Boolean = false
    /** Navigasi /settings sudah dicoba di cek ini (max 1x per cek). */
    private var settingsNavAttemptedThisCheck: Boolean = false
    /** Navigasi /settings aktif — tab perlu dikembalikan sesudah cek. */
    private var settingsNavActive: Boolean = false
    /** Retry sesudah navigasi /settings adalah SATU cek logis (v1.0.33):
     *  jejak TIDAK direset saat cek ulang itu dimulai (mirip retry
     *  sesudah reload segar via [reloadAttemptedThisCheck]). */
    private var keepTraceForRetry: Boolean = false

    /**
     * Jejak cek token terakhir (v1.0.32): baris-baris in-page + POST +
     * DOM, ditampilkan dialog diagnostik sebagai SATU teks. Direset
     * tiap cek baru ([requestTokenCheck]); retry sesudah reload segar
     * TIDAK mereset (satu cek logis = satu jejak).
     */
    private val diagTrace = ArrayDeque<String>()

    // ------------------------------------------------------------------
    // API publik — dipakai ChatActivity
    // ------------------------------------------------------------------

    /**
     * Daftarkan bridge + inject TOKEN_JS ke [webView].
     * Panggil dari main thread (mis. `onPageFinished`); aman dipanggil
     * berulang — bridge hanya didaftarkan sekali, TOKEN_JS punya guard
     * install sekali per dokumen.
     */
    fun inject(webView: WebView) {
        this.webView = webView
        mainHandler.post {
            if (!bridgeAdded) {
                webView.addJavascriptInterface(this, "MuseTokenBridge")
                bridgeAdded = true
            }
            webView.evaluateJavascript(TokenJs.TOKEN_JS, null)
        }
    }

    /**
     * v1.0.35 (bug 3): daftarkan bridge SAJA tanpa mengevaluasi
     * TOKEN_JS — dipakai [ChatActivity.configureChatWebView] sebelum
     * halaman dimuat. Evaluasi JS di about:blank adalah kerja
     * sia-sia di jalur masuk akun (TOKEN_JS dievaluasi lagi di
     * `onPageFinished` untuk dokumen yang sebenarnya).
     */
    fun registerOnly(webView: WebView) {
        this.webView = webView
        mainHandler.post {
            if (!bridgeAdded) {
                webView.addJavascriptInterface(this, "MuseTokenBridge")
                bridgeAdded = true
            }
        }
    }

    /**
     * v1.0.35 (bug 3): gate auto-sync token senyap (dipanggil JS
     * sebelum `fetchQuota()` awal). True bila token belum pernah
     * terbaca atau terakhir dicek sudah lama — supaya masuk akun
     * tidak selalu memicu pindai Turbopack + unduh chunk di saat
     * halaman masih hydrate. Dipanggil dari thread JS WebView —
     * baca file JSON kecil, aman di thread itu.
     */
    @JavascriptInterface
    fun shouldAutoSync(): Boolean {
        val last = DashboardStore.getToken(appContext, slotId).checkedAt
        return decideAutoSync(last, System.currentTimeMillis())
    }

    /**
     * Catat halaman baru selesai dimuat — panggil dari `onPageFinished`
     * (v1.0.31). Halaman segar mereset dugaan bundle basi; bila cek
     * sesudahnya tetap "not found", flag disetel lagi oleh diagnostik.
     * Bila reload segar sedang menunggu, kembalikan cache mode normal
     * lalu cek ulang token otomatis sesudah halaman hydrate.
     */
    fun notePageLoaded() {
        mainHandler.post {
            pageLoadedAtMs = System.currentTimeMillis()
            lastActionNotFound = false
            if (pendingReloadCheck) {
                pendingReloadCheck = false
                if (reloadCacheBypassActive) {
                    reloadCacheBypassActive = false
                    try { webView?.settings?.cacheMode = WebSettings.LOAD_DEFAULT } catch (e: Exception) { /* abaikan */ }
                }
                setReloadInfoMarker("reload: ya (umur halaman: $preReloadPageAgeText)")
                mainHandler.postDelayed({ requestTokenCheckInternal(0) }, 1000L)
            }
            // v1.0.33: halaman /settings selesai dimuat sesudah navigasi
            // cek token — lewati SA (sudah terbukti mati dua ID) supaya
            // cek langsung ke DOM teks /settings; cek diulang otomatis
            // sesudah halaman hydrate (flag disetel SEBELUM auto-sync
            // 1,5 dtk, jadi auto-sync pun melewati SA).
            if (pendingSettingsCheck) {
                pendingSettingsCheck = false
                try {
                    webView?.evaluateJavascript("window.__museSkipSaCheck = true;", null)
                } catch (e: Exception) { /* abaikan */ }
                mainHandler.postDelayed({ requestTokenCheckInternal(0) }, 1000L)
            }
        }
    }

    /**
     * Mulai cek token. [manual] = true bila dipicu tombol "Cek token"
     * / intent dashboard (toast "Mengecek token…" + watchdog 45 dtk);
     * false = cek senyap (tanpa toast, tanpa watchdog).
     */
    fun startTokenCheck(manual: Boolean) {
        mainHandler.post {
            if (manual) {
                Toast.makeText(appContext, "Mengecek token…", Toast.LENGTH_SHORT).show()
                startWatchdog()
            }
            requestTokenCheck()
        }
    }

    /**
     * Minta JS menjalankan `__museRequestTokenCheck()`. Cek dulu
     * fungsinya ada; ulang max 5x tiap 800 ms; bila tetap tidak ada,
     * inject ulang TOKEN_JS lalu panggil.
     */
    fun requestTokenCheck() {
        mainHandler.post {
            reloadAttemptedThisCheck = false
            settingsNavAttemptedThisCheck = false
            keepTraceForRetry = false
            // v1.0.32: cek baru = jejak baru.
            diagTrace.clear()
            requestTokenCheckInternal(attempt = 0)
        }
    }

    /**
     * v1.0.31: JS minta reload segar — pemanggilan action terakhir
     * ditolak server "not found". Reload hanya 1x per cek + tidak
     * saat tab sedang aktif + jeda cooldown; selebihnya abaikan.
     */
    @JavascriptInterface
    fun onTokenRequestFreshReload() {
        mainHandler.post {
            if (reloadAttemptedThisCheck) return@post
            if (isForeground()) {
                setReloadInfoMarker("reload diminta tapi dilewati — tab sedang aktif")
                return@post
            }
            val now = System.currentTimeMillis()
            if (now - lastReloadAtMs < RELOAD_COOLDOWN_MS) return@post
            performFreshReload()
        }
    }

    // ------------------------------------------------------------------
    // @JavascriptInterface — audit §2.6 (4 method) + onTokenDiagnostic
    // (v1.0.30: diagnostik jalur in-page — teks ringkas nama action +
    // tahap + alasan, tanpa nilai sensitif).
    // ------------------------------------------------------------------

    /**
     * Diagnostik jalur in-page dari JS (`reportInPageDiag`). Masuk
     * JEJAK cek token (v1.0.32) — bukan timpa nilai diagnostik lama:
     * baris in-page + tahap POST + DOM digabung jadi satu teks yang
     * dibaca dialog diagnostik lewat [TokenInfo]. Nilai token yang
     * tersimpan tidak diubah di sini.
     */
    @JavascriptInterface
    fun onTokenDiagnostic(diag: String) {
        mainHandler.post {
            var clean = sanitizeTokenDiagnostic(diag)
            if (clean.isBlank()) return@post
            // v1.0.31: pemanggilan ditolak "not found" → bundle halaman
            // ini basi; cek berikutnya reload segar dulu.
            if (clean.contains("was not found on the server")) {
                lastActionNotFound = true
            }
            extractActionIdHex(clean)?.let { lastAttemptedActionId = it }
            // v1.0.31: diagnostik pertama sesudah reload segar — catat
            // apakah ID action berubah (bukti bundle benar-benar segar).
            val preId = preReloadActionId
            if (preId != null) {
                preReloadActionId = null
                val postId = extractActionIdHex(clean)
                    ?: Regex("id=([0-9a-f]{8})").find(clean)?.groupValues?.getOrNull(1)
                clean = sanitizeTokenDiagnostic("$clean | ${reloadIdNote(preId, postId)}")
            }
            pushTraceLine(clean)
        }
    }

    /**
     * Hasil pembacaan token. `remainingPct` di-coerce ke -1..100;
     * -1 = belum terbaca (audit §2.7 — JANGAN tampilkan angka palsu).
     * Dedupe terhadap nilai tersimpan: tulis hanya kalau berubah.
     * v1.0.32: `origin` = jalur yang berhasil ('in-page' / 'post' /
     * 'dom') — disimpan di [DashboardStore.TokenInfo.origin] supaya
     * setiap nilai tersimpan tahu asalnya; diagnostik yang disimpan
     * adalah jejak cek ini (bila ada), bukan jejak lama.
     */
    @JavascriptInterface
    fun onTokenFound(
        remainingPct: Int,
        resetText: String,
        extraText: String,
        isUsagePage: Boolean,
        planName: String = "",
        origin: String = "",
    ) {
        mainHandler.post {
            // v1.0.31: token terbaca = bundle halaman ini bekerja.
            lastActionNotFound = false
            var pct = remainingPct.coerceIn(-1, 100)
            val unlimited = extraText.contains("tanpa batas", ignoreCase = true) ||
                extraText.contains("never expires", ignoreCase = true)
            if (unlimited && pct < 0) pct = 100

            // Diagnostik v1.0.5: payload mentah ke logcat (filter
            // "MuseHubToken") + bisa dilihat di aplikasi lewat long-press
            // bar token di kartu dashboard — format live Server Action
            // tidak bisa diverifikasi dari VM, jadi data mentah inilah
            // yang menentukan perbaikan parser berikutnya.
            Log.d(
                TAG_TOKEN,
                "slot=$slotId remaining=$pct extraText='$extraText' " +
                    "plan='$planName' reset='$resetText' origin='$origin'",
            )

            val stored = DashboardStore.getToken(appContext, slotId)
            val traceText = diagTrace.joinToString("\n")
            val diag = if (traceText.isNotBlank()) traceText else stored.diagnostic
            if (pct < 0) {
                // Hanya data tambahan yang terbaca (free tidak ada):
                // JANGAN timpa sisa free yang sudah tersimpan dengan -1.
                // Gabungkan: pertahankan remainingPct lama, perbarui
                // teks lain bila berubah. v1.0.5: bila belum pernah ada
                // data sama sekali, SIMPAN extraText-nya (dengan
                // remainingPct -1) — sebelumnya dibuang, sehingga teks
                // mentah tidak pernah sampai ke diagnostik/kartu.
                val merged = DashboardStore.TokenInfo(
                    remainingPct = stored.remainingPct,
                    resetText = resetText,
                    extraText = extraText,
                    checkedAt = System.currentTimeMillis(),
                    planName = planName,
                    diagnostic = diag,
                    origin = origin.ifBlank { stored.origin },
                )
                saveIfChanged(merged, stored)
                // v1.0.33: nilai (parsial) terbaca di /settings → tab kembali ke chat.
                restoreAfterSettingsCheck()
                return@post
            }

            val info = DashboardStore.TokenInfo(
                remainingPct = pct,
                resetText = resetText,
                extraText = extraText,
                checkedAt = System.currentTimeMillis(),
                planName = planName,
                diagnostic = diag,
                origin = origin.ifBlank { stored.origin },
            )
            saveIfChanged(info, stored)

            if (manualCheckActive) cancelWatchdog()
            if (isUsagePage) {
                val name = DashboardStore.getAccountInfo(appContext, slotId)
                    .detectedName.ifBlank { slotId }
                val msg = if (unlimited) "Token $name: tanpa batas"
                else "Token $name: sisa $pct%"
                Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
            }
            // v1.0.33: token terbaca di /settings → tab kembali ke chat.
            restoreAfterSettingsCheck()
        }
    }

    /** Cek token baru dimulai (JS) — jejak direset, kecuali retry
     *  sesudah reload segar atau navigasi /settings (satu cek logis
     *  dengan cek sebelumnya). */
    @JavascriptInterface
    fun onTokenCheckStarted() {
        mainHandler.post {
            if (!reloadAttemptedThisCheck && !keepTraceForRetry) diagTrace.clear()
            keepTraceForRetry = false
        }
    }

    /** Tahap terakhir (sa_*, dom_*) — untuk pesan watchdog yang spesifik. */
    @JavascriptInterface
    fun onTokenStage(stage: String) {
        mainHandler.post {
            lastStage = stage
            // v1.0.32: tahap POST + DOM masuk jejak (tahap in-page
            // sudah dibawa baris diagnostik in-page sendiri).
            if (stage.startsWith("sa_") || stage.startsWith("dom_")) {
                pushTraceLine("tahap: $stage")
            }
            // v1.0.33: DOM mentok fase 0 (entry Settings tidak ketemu)
            // → coba baca kuota langsung dari /settings. Navigasi
            // sekali per cek, hanya bila tab tidak aktif; bila
            // navigasi TIDAK terjadi dan tab sedang di /settings,
            // berarti cek terminal di halaman /settings itu sendiri →
            // kembalikan tab ke chat.
            if (stage == "dom_entry_missing") {
                val navigated = navigateToSettingsForTokenCheck()
                if (!navigated && settingsNavActive) {
                    restoreAfterSettingsCheck()
                }
            } else if (settingsNavActive &&
                (stage == "dom_menu_closed" || stage == "dom_dialog_no_data")
            ) {
                restoreAfterSettingsCheck()
            }
        }
    }

    /** SA ok — matikan watchdog kalau "Cek token" manual sedang aktif. */
    @JavascriptInterface
    fun onTokenCheckSucceeded() {
        mainHandler.post { if (manualCheckActive) cancelWatchdog() }
    }

    /** SA gagal → alur DOM mulai. Hanya catat tahap; tanpa toast. */
    @JavascriptInterface
    fun onTokenDomFallback() {
        mainHandler.post {
            lastStage = "dom_fallback"
            pushTraceLine("tahap: dom_fallback")
        }
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    /**
     * Simpan bila ada field yang berubah (dedupe audit §2.6), lalu
     * teruskan state ke [onToken]. Callback tetap dipanggil walau
     * tidak ada perubahan — UI sudah punya nilai yang sama.
     * v1.0.32: asal nilai + diagnostik ikut dibandingkan — bila angka
     * sama tapi jalurnya berubah (mis. dulu POST, kini DOM), asal
     * baru tetap disimpan.
     */
    private fun saveIfChanged(info: DashboardStore.TokenInfo, stored: DashboardStore.TokenInfo) {
        val changed = info.remainingPct != stored.remainingPct ||
            info.resetText != stored.resetText ||
            info.extraText != stored.extraText ||
            info.planName != stored.planName ||
            info.origin != stored.origin ||
            info.diagnostic != stored.diagnostic
        if (changed) DashboardStore.saveToken(appContext, slotId, info)
        onToken(
            TokenProvider.TokenState(
                freePercent = info.remainingPct,
                extraUsedPercent = parseExtraUsedPercent(info.extraText),
                extraTotalLabel = parseExtraTotalLabel(info.extraText),
                lastReadAtMs = info.checkedAt,
            ),
        )
    }

    /**
     * Tambah satu baris ke jejak cek token (v1.0.32): tanpa duplikat
     * berurutan, max 8 baris; simpan ke store supaya dialog
     * diagnostik selalu menampilkan jejak terbaru.
     */
    private fun pushTraceLine(line: String) {
        val clean = sanitizeTokenDiagnostic(line)
        if (clean.isBlank()) return
        if (diagTrace.lastOrNull() == clean) return
        diagTrace.addLast(clean)
        while (diagTrace.size > MAX_TRACE_LINES) diagTrace.removeFirst()
        storeTrace()
    }

    /** Simpan jejak saat ini sebagai `diagnostic` nilai tersimpan. */
    private fun storeTrace() {
        val text = diagTrace.joinToString("\n")
        val capped = if (text.length <= MAX_TOKEN_DIAGNOSTIC_CHARS) text
        else text.takeLast(MAX_TOKEN_DIAGNOSTIC_CHARS)
        val stored = DashboardStore.getToken(appContext, slotId)
        if (capped == stored.diagnostic) return
        DashboardStore.saveToken(appContext, slotId, stored.copy(diagnostic = capped))
    }

    /**
     * v1.0.31: bila halaman sudah basi (>30 mnt) atau pemanggilan
     * action terakhir ditolak "not found", reload segar bypass-cache
     * sebelum cek — supaya pemindaian in-page membaca bundle saat ini,
     * bukan cache berhari-hari. True = reload dimulai (cek diulang
     * sesudah load); false = lanjut cek seperti biasa.
     * TIDAK reload bila tab sedang aktif (user bisa kehilangan draf
     * chat yang belum terkirim) — info itu masuk diagnostik lewat
     * marker JS. Sekali reload per cek + jeda cooldown antar reload.
     */
    private fun maybeReloadForFreshBundle(): Boolean {
        val now = System.currentTimeMillis()
        val pageAgeMs = if (pageLoadedAtMs > 0L) now - pageLoadedAtMs else 0L
        val needsReload = pageAgeMs > PAGE_STALE_MS || lastActionNotFound
        if (!needsReload) return false
        val cooldownLeft = RELOAD_COOLDOWN_MS - (now - lastReloadAtMs)
        if (!decideFreshReload(pageAgeMs, lastActionNotFound, isForeground(), reloadAttemptedThisCheck, cooldownLeft)) {
            if (isForeground()) {
                setReloadInfoMarker("reload dilewati — tab sedang aktif (umur halaman: ${formatPageAge(pageAgeMs)})")
            } else if (cooldownLeft > 0) {
                setReloadInfoMarker("reload ditunda — baru reload ${formatPageAge(now - lastReloadAtMs)} lalu")
            }
            return false
        }
        return performFreshReload()
    }

    /** Reload bypass-cache + tandai cek ulang sesudah load. */
    private fun performFreshReload(): Boolean {
        val wv = webView ?: return false
        val url = wv.url
        if (url.isNullOrBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) return false
        val now = System.currentTimeMillis()
        val ageText = formatPageAge(if (pageLoadedAtMs > 0L) now - pageLoadedAtMs else 0L)
        return try {
            wv.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            wv.reload()
            preReloadActionId = lastAttemptedActionId
            preReloadPageAgeText = ageText
            lastActionNotFound = false
            reloadAttemptedThisCheck = true
            lastReloadAtMs = now
            pendingReloadCheck = true
            reloadCacheBypassActive = true
            true
        } catch (e: Exception) {
            try { wv.settings.cacheMode = WebSettings.LOAD_DEFAULT } catch (e2: Exception) { /* abaikan */ }
            false
        }
    }

    /** Tulis info reload ke window supaya diagnostik JS membawanya. */
    private fun setReloadInfoMarker(info: String) {
        try {
            webView?.evaluateJavascript(
                "window.__museReloadInfo = ${JSONObject.quote(info)};",
                null,
            )
        } catch (e: Exception) { /* abaikan */ }
    }

    /**
     * v1.0.33: navigasi ke /settings untuk cek token — DOM 4 fase
     * mentok di fase 0 (entry Settings tidak ketemu di halaman chat),
     * jadi baca kuota langsung dari halaman pengaturannya. Hanya bila
     * tab TIDAK sedang aktif (user bisa kehilangan draf chat bila
     * halamannya pindah mendadak), belum dicoba di cek ini, dan belum
     * di /settings. True = navigasi dimulai (cek diulang sesudah load
     * via [notePageLoaded]); false = lanjut tanpa navigasi.
     */
    private fun navigateToSettingsForTokenCheck(): Boolean {
        val wv = webView ?: return false
        val url = wv.url.orEmpty()
        if (!decideSettingsNavigation(isForeground(), isSettingsUrl(url), settingsNavAttemptedThisCheck)) {
            when {
                isForeground() -> pushTraceLine("navigasi /settings dilewati — tab sedang aktif")
                isSettingsUrl(url) -> pushTraceLine("navigasi /settings dilewati — sudah di /settings")
                settingsNavAttemptedThisCheck -> pushTraceLine("navigasi /settings dilewati — sudah dicoba di cek ini")
            }
            return false
        }
        return try {
            settingsNavAttemptedThisCheck = true
            settingsNavActive = true
            pendingSettingsCheck = true
            keepTraceForRetry = true
            pushTraceLine("navigasi /settings: ya")
            wv.loadUrl("https://muse.ai/settings")
            true
        } catch (e: Exception) {
            settingsNavActive = false
            pendingSettingsCheck = false
            pushTraceLine("navigasi /settings gagal")
            false
        }
    }

    /**
     * v1.0.33: kembalikan tab ke halaman chat sesudah cek di /settings
     * selesai. Hanya bila navigasi /settings aktif DAN URL masih di
     * /settings (user belum pindah sendiri) — `goBack()` mengembalikan
     * halaman chat dari riwayat. Sekali panggil = flag mati, jadi
     * pemanggilan ganda aman.
     */
    private fun restoreAfterSettingsCheck() {
        val wv = webView ?: return
        if (!settingsNavActive) return
        settingsNavActive = false
        val url = wv.url.orEmpty()
        if (!isSettingsUrl(url)) return
        try {
            if (wv.canGoBack()) {
                pushTraceLine("kembali ke chat sesudah cek /settings")
                wv.goBack()
            }
        } catch (e: Exception) { /* abaikan */ }
    }

    private fun startWatchdog() {
        cancelWatchdog()
        manualCheckActive = true
        lastStage = ""
        val runnable = Runnable {
            manualCheckActive = false
            Toast.makeText(appContext, watchdogMessage(lastStage), Toast.LENGTH_LONG).show()
        }
        watchdogRunnable = runnable
        mainHandler.postDelayed(runnable, WATCHDOG_TIMEOUT_MS)
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
        manualCheckActive = false
    }

    private fun requestTokenCheckInternal(attempt: Int) {
        val wv = webView ?: return
        // v1.0.31: halaman basi / action terakhir "not found" → reload
        // segar dulu; cek diulang otomatis sesudah load.
        if (attempt == 0 && maybeReloadForFreshBundle()) return
        wv.evaluateJavascript("typeof window.__museRequestTokenCheck === 'function'") { result ->
            if (result == "true") {
                wv.evaluateJavascript("window.__museRequestTokenCheck()", null)
            } else if (attempt < MAX_REQUEST_RETRIES) {
                mainHandler.postDelayed({ requestTokenCheckInternal(attempt + 1) }, REQUEST_RETRY_DELAY_MS)
            } else {
                // Tetap tidak ada: inject ulang TOKEN_JS lalu panggil.
                inject(wv)
                mainHandler.postDelayed(
                    { wv.evaluateJavascript("window.__museRequestTokenCheck()", null) },
                    REQUEST_RETRY_DELAY_MS,
                )
            }
        }
    }

    companion object {
        /** Tag logcat diagnostik token (v1.0.5). */
        const val TAG_TOKEN = "MuseHubToken"

        /** Watchdog "Cek token" manual (audit §2.6). */
        const val WATCHDOG_TIMEOUT_MS = 45_000L

        /** Ulang cek keberadaan `__museRequestTokenCheck` max 5x. */
        const val MAX_REQUEST_RETRIES = 5

        /** Jeda antar ulang cek keberadaan fungsi JS. */
        const val REQUEST_RETRY_DELAY_MS = 800L

        /** Pesan kegagalan spesifik per tahap terakhir (audit §2.6). */
        fun watchdogMessage(stage: String): String = when {
            stage == "dom_dialog_no_data" ->
                "Token tidak terbaca: dialog Usage terbuka tapi tanpa data. " +
                    "Buka sendiri Settings → General."
            stage == "dom_entry_missing" ->
                "Token tidak terbaca: pintu Settings tidak ditemukan. " +
                    "Buka sendiri Settings → General."
            stage == "dom_menu_closed" ->
                "Token tidak terbaca: menu Settings tertutup. " +
                    "Buka sendiri Settings → General."
            stage.startsWith("inpage_") ->
                "Token tidak terbaca (${inPageStageMessage(stage)}). " +
                    "Buka sendiri Settings → General."
            stage.startsWith("sa_") ->
                "Token tidak terbaca (Server Action gagal: $stage). " +
                    "Buka sendiri Settings → General."
            else ->
                "Token tidak terbaca. Buka sendiri Settings → General."
        }

        /** Batas panjang teks diagnostik token yang disimpan (v1.0.30; v1.0.33: 2000 — jejak kini memuat probe fase DOM 0 + navigasi /settings). */
        const val MAX_TOKEN_DIAGNOSTIC_CHARS = 2000

        /** Max baris jejak cek token yang disimpan (v1.0.32: 8; v1.0.33: 12 — jejak kini memuat probe fase DOM 0 + navigasi /settings). */
        const val MAX_TRACE_LINES = 12

        /** Halaman dianggap basi bila dimuat lebih dari ini (v1.0.31). */
        const val PAGE_STALE_MS = 30L * 60L * 1000L

        /**
         * v1.0.35 (bug 3): jeda minimum antar auto-sync token senyap
         * (15 menit). Masuk akun dengan token yang baru dicek tidak
         * memicu lagi pindai Turbopack + unduh chunk di saat halaman
         * masih hydrate.
         */
        const val AUTO_SYNC_MIN_INTERVAL_MS = 15L * 60L * 1000L

        /**
         * Keputusan auto-sync senyap — pure, unit-testable. True bila
         * token belum pernah terbaca (`lastCheckedAtMs` <= 0) atau
         * terakhir dicek sudah >= [minIntervalMs] lalu.
         */
        fun decideAutoSync(
            lastCheckedAtMs: Long,
            nowMs: Long,
            minIntervalMs: Long = AUTO_SYNC_MIN_INTERVAL_MS,
        ): Boolean {
            if (lastCheckedAtMs <= 0L) return true
            return nowMs - lastCheckedAtMs >= minIntervalMs
        }

        /** Jeda minimum antar reload segar per akun (v1.0.31). */
        const val RELOAD_COOLDOWN_MS = 10L * 60L * 1000L

        /**
         * Keputusan reload segar — pure, unit-testable. True bila
         * halaman basi atau action terakhir "not found", DAN tab tidak
         * sedang aktif, DAN belum reload di cek ini, DAN cooldown habis.
         */
        fun decideFreshReload(
            pageAgeMs: Long,
            actionNotFound: Boolean,
            foreground: Boolean,
            attempted: Boolean,
            cooldownLeftMs: Long,
        ): Boolean =
            (pageAgeMs > PAGE_STALE_MS || actionNotFound) && !foreground && !attempted && cooldownLeftMs <= 0

        /** Format umur halaman untuk diagnostik — pure. */
        fun formatPageAge(ageMs: Long): String {
            if (ageMs < 60_000L) return "baru saja"
            val mins = ageMs / 60_000L
            if (mins < 60L) return "$mins mnt"
            val hours = mins / 60L
            if (hours < 48L) return "$hours jam"
            return "${hours / 24L} hari"
        }

        /** ID action hex (40–64) pertama dari teks — pure. */
        fun extractActionIdHex(text: String): String? =
            Regex("[0-9a-f]{40,64}").find(text)?.value

        /** Catatan perubahan ID sesudah reload segar — pure. */
        fun reloadIdNote(preId: String?, postId: String?): String {
            val pre = (preId ?: "").take(8).ifEmpty { "?" }
            val post = (postId ?: "").take(8).ifEmpty { "tidak dilaporkan" }
            return "ID $pre → $post"
        }

        /**
         * Bersihkan teks diagnostik in-page sebelum disimpan: ratakan
         * whitespace + potong. Pure — unit-testable.
         */
        fun sanitizeTokenDiagnostic(diag: String): String {
            val flat = diag.replace(Regex("\\s+"), " ").trim()
            return if (flat.length <= MAX_TOKEN_DIAGNOSTIC_CHARS) flat
            else flat.take(MAX_TOKEN_DIAGNOSTIC_CHARS)
        }

        /**
         * True bila URL adalah halaman pengaturan muse.ai (v1.0.33) —
         * pure, unit-testable. Host harus muse.ai; path harus
         * `/settings` (boleh sub-path / query). Dipakai supaya
         * navigasi /settings tidak berulang saat sudah di sana.
         */
        fun isSettingsUrl(url: String): Boolean {
            val lower = url.lowercase()
            val afterScheme = lower.substringAfter("://", "")
            if (afterScheme.isEmpty() || afterScheme == lower) return false
            val host = afterScheme.substringBefore("/", "")
            if (host != "muse.ai" && !host.endsWith(".muse.ai")) return false
            val path = afterScheme.substringAfter("/", "")
            return path == "settings" || path.startsWith("settings/") || path.startsWith("settings?")
        }

        /**
         * Keputusan navigasi ke /settings untuk cek token (v1.0.33) —
         * pure, unit-testable. True hanya bila tab TIDAK sedang aktif,
         * belum di /settings, dan belum dicoba di cek ini.
         */
        fun decideSettingsNavigation(
            foreground: Boolean,
            alreadyOnSettings: Boolean,
            attempted: Boolean,
        ): Boolean = !foreground && !alreadyOnSettings && !attempted

        /**
         * Label manusiawi asal nilai token (v1.0.32) — pure.
         * Dipakai dialog diagnostik ("Sumber nilai: ...").
         */
        fun originLabel(origin: String): String = when (origin) {
            "in-page" -> "in-page (Turbopack)"
            "post" -> "Server Action POST"
            "dom" -> "DOM halaman"
            else -> "tidak diketahui"
        }

        /**
         * Alasan manusiawi per tahap gagal jalur in-page (v1.0.30).
         * Pure — unit-testable.
         */
        fun inPageStageMessage(stage: String): String = when (stage) {
            "inpage_no_turbopack" -> "halaman tidak memuat Turbopack"
            "inpage_wrong_host" -> "tab tidak sedang di muse.ai"
            "inpage_no_runtime" -> "runtime Turbopack tidak bisa diakses"
            "inpage_no_action" -> "aksi langganan tidak ditemukan di halaman"
            "inpage_no_call_path" -> "aksi ditemukan tapi tidak bisa dipanggil"
            "inpage_call_failed" -> "pemanggilan aksi dari halaman gagal"
            "inpage_no_quota_node" -> "aksi terpanggil tapi tanpa data langganan"
            "inpage_timeout" -> "jalur in-page kehabisan waktu"
            "inpage_eval_error" -> "evaluasi JS di halaman gagal"
            else -> "jalur in-page gagal"
        }
    }
}
