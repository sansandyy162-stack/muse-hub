package com.masdien.musehub.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import com.masdien.musehub.core.store.DashboardStore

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
 * Semua callback `@JavascriptInterface` jalan di thread JS WebView,
 * bukan main thread — semua kerja di sini di-post ke main thread.
 */
class TokenBridge(
    context: Context,
    private val slotId: String,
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
        mainHandler.post { requestTokenCheckInternal(attempt = 0) }
    }

    // ------------------------------------------------------------------
    // @JavascriptInterface — audit §2.6 (4 method) + onTokenDiagnostic
    // (v1.0.30: diagnostik jalur in-page — teks ringkas nama action +
    // tahap + alasan, tanpa nilai sensitif).
    // ------------------------------------------------------------------

    /**
     * Diagnostik jalur in-page dari JS (`reportInPageDiag`). Disimpan
     * ke [DashboardStore] tanpa mengubah nilai token yang tersimpan —
     * dialog diagnostik dashboard membacanya lewat [TokenInfo].
     */
    @JavascriptInterface
    fun onTokenDiagnostic(diag: String) {
        mainHandler.post {
            val clean = sanitizeTokenDiagnostic(diag)
            if (clean.isBlank()) return@post
            val stored = DashboardStore.getToken(appContext, slotId)
            if (clean == stored.diagnostic) return@post
            DashboardStore.saveToken(
                appContext,
                slotId,
                stored.copy(diagnostic = clean),
            )
        }
    }

    /**
     * Hasil pembacaan token. `remainingPct` di-coerce ke -1..100;
     * -1 = belum terbaca (audit §2.7 — JANGAN tampilkan angka palsu).
     * Dedupe terhadap nilai tersimpan: tulis hanya kalau berubah.
     */
    @JavascriptInterface
    fun onTokenFound(
        remainingPct: Int,
        resetText: String,
        extraText: String,
        isUsagePage: Boolean,
        planName: String = "",
    ) {
        mainHandler.post {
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
                    "plan='$planName' reset='$resetText'",
            )

            val stored = DashboardStore.getToken(appContext, slotId)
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
                    diagnostic = stored.diagnostic,
                )
                saveIfChanged(merged, stored)
                return@post
            }

            val info = DashboardStore.TokenInfo(
                remainingPct = pct,
                resetText = resetText,
                extraText = extraText,
                checkedAt = System.currentTimeMillis(),
                planName = planName,
                diagnostic = stored.diagnostic,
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
        }
    }

    /** Tahap terakhir (sa_*, dom_*) — untuk pesan watchdog yang spesifik. */
    @JavascriptInterface
    fun onTokenStage(stage: String) {
        mainHandler.post { lastStage = stage }
    }

    /** SA ok — matikan watchdog kalau "Cek token" manual sedang aktif. */
    @JavascriptInterface
    fun onTokenCheckSucceeded() {
        mainHandler.post { if (manualCheckActive) cancelWatchdog() }
    }

    /** SA gagal → alur DOM mulai. Hanya catat tahap; tanpa toast. */
    @JavascriptInterface
    fun onTokenDomFallback() {
        mainHandler.post { lastStage = "dom_fallback" }
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    /**
     * Simpan bila ada field yang berubah (dedupe audit §2.6), lalu
     * teruskan state ke [onToken]. Callback tetap dipanggil walau
     * tidak ada perubahan — UI sudah punya nilai yang sama.
     */
    private fun saveIfChanged(info: DashboardStore.TokenInfo, stored: DashboardStore.TokenInfo) {
        val changed = info.remainingPct != stored.remainingPct ||
            info.resetText != stored.resetText ||
            info.extraText != stored.extraText ||
            info.planName != stored.planName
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

        /** Batas panjang teks diagnostik token yang disimpan (v1.0.30). */
        const val MAX_TOKEN_DIAGNOSTIC_CHARS = 1500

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
