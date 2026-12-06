package com.masdien.musehub.core.relay

import android.content.Context
import com.masdien.musehub.core.native.AccountCookieReader
import com.masdien.musehub.core.native.MuseApproval
import com.masdien.musehub.core.native.MuseAuthClient
import com.masdien.musehub.core.native.MuseGatewayCreds
import com.masdien.musehub.core.native.MuseNoiseClient
import com.masdien.musehub.core.native.NativeOutcome
import com.masdien.musehub.core.native.NoiseReplyClient
import com.masdien.musehub.core.native.OkHttpMuseHttpClient
import com.masdien.musehub.core.native.OkHttpNoiseSocketFactory

/**
 * Pengirim giliran relay lewat jalur NATIVE yang sudah terbukti live
 * (PoC M4/M5, v1.0.7–v1.0.8) — pola yang sama seperti
 * `NativeDiagnosticRunner` langkah 5:
 *
 * cookie slot itu (file WebView `:acc_*` via [AccountCookieReader])
 * → kredensial gateway ([MuseAuthClient.fetchGatewayCreds], cache
 * 240 dtk) → koneksi Noise baru ([MuseNoiseClient.sendAndStreamReplyDetailed],
 * maks 3 percobaan: lease, ulang lease, URL default) → terima
 * balasan via streamer (message_done + settle) → tutup koneksi.
 *
 * Stateless per giliran: tidak ada chatId, tidak ada thread yang
 * dipertahankan antar giliran — konteks room disisipkan ke prompt
 * oleh [RelayEngine].
 *
 * KEPUTUSAN R2 yang didokumentasikan di sini:
 * - **TIDAK ADA fallback WebView per giliran.** Fallback WebView
 *   butuh interaksi UI per akun (buka ChatActivity slot itu, tunggu
 *   jawaban) — tidak layak di tengah round background yang
 *   sekuensial ke banyak akun. Bila native gagal untuk satu anggota,
 *   giliran itu dicatat [RelayTurnResult.Failed] dan [RelayEngine]
 *   lanjut ke anggota berikutnya (round tidak crash).
 * - **Approval: default TOLAK otomatis (deny), TIDAK PERNAH
 *   auto-setuju.** Bila model meminta izin di tengah giliran,
 *   keputusan `deny` dikirim lewat
 *   [MuseNoiseClient.resolveApprovalAndResumeDetailed] lalu streaming
 *   dilanjutkan untuk menerima balasan lanjutan model. Bila balasan
 *   lanjutan berhasil → [RelayTurnResult.Replied] dengan
 *   `approvalDenied` terisi (engine mencatat penolakannya di
 *   transkrip). Bila muncul approval KEDUA atau resume gagal →
 *   [RelayTurnResult.ApprovalDenied] (maks 1 auto-deny per giliran;
 *   tidak ada loop deny tanpa batas).
 * - **TIDAK ADA secret yang di-log / dikembalikan:** pesan
 *   [RelayTurnResult.Failed] hanya berisi pesan outcome native
 *   (sudah diredaksi di modul native — tanpa token/cookie/URL
 *   lengkap).
 *
 * Semua pemanggilan klien bersifat sinkron/blocking — pemanggil
 * WAJIB menjalankannya di luar main thread (mis. `Dispatchers.IO`
 * / thread worker [RelayService]).
 */
class NativeRelayMemberSender(
    // Nullable supaya bisa di-unit-test di JVM murni (test menyuntik
    // cookieReader sendiri dan tidak pernah memakai context ini).
    // Produksi selalu meneruskan context aplikasi asli.
    context: Context?,
    private val authClient: MuseAuthClient = MuseAuthClient(OkHttpMuseHttpClient()),
    private val noiseClient: NoiseReplyClient = MuseNoiseClient(OkHttpNoiseSocketFactory()),
    /** Baca header cookie akun dari file WebView-nya (disuntik untuk test). */
    private val cookieReader: (String) -> String? = { slotId ->
        val ctx = requireNotNull(context) { "NativeRelayMemberSender butuh Context untuk membaca cookie." }
        AccountCookieReader(ctx.applicationContext).readCookieHeader(slotId)
    },
    /** Jeda sebelum retry giliran (disuntik untuk test — 0 di test). */
    private val retryDelayMs: Long = RETRY_DELAY_MS,
    /** Tidur retry (disuntik untuk test — no-op di test). */
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) : RelayMemberSender {

    companion object {
        /** Pesan bila cookie sesi akun tidak ditemukan. */
        const val NO_COOKIE_MESSAGE =
            "Cookie sesi Muse tidak ditemukan — buka akun di WebView dan login dulu"

        /**
         * v1.0.15 — SATU retry per giliran bila koneksi WS gagal
         * (bukti live 6 Des 13:41 WIB: giliran Elio gagal padahal
         * Myong + Dhy di siaran yang sama berhasil — kegagalan WS
         * dua percobaan di koneksi data seluler yang lemah bersifat
         * transien). Retry memakai kredensial SEGAR (forceRefresh)
         * setelah jeda singkat, supaya lease/token basi sesaat tidak
         * mengulang kegagalan yang sama. Hanya kegagalan koneksi WS
         * yang di-retry — NeedsAuth / approval / kegagalan kirim
         * TIDAK (mengulanginya tidak ada gunanya / berbahaya).
         */
        const val RETRY_DELAY_MS = 3_000L

        /** True bila pesan outcome ini adalah kegagalan koneksi WS. */
        fun isWsConnectFailure(message: String): Boolean =
            message.startsWith("Koneksi WebSocket Noise gagal")
    }

    override fun sendTurn(
        slotId: String,
        prompt: String,
        onProgress: ((String) -> Unit)?,
    ): RelayTurnResult {
        val cookie = try {
            cookieReader(slotId)
        } catch (e: Exception) {
            null
        } ?: return RelayTurnResult.Failed(NO_COOKIE_MESSAGE)
        val sent = sendWithOneWsRetry(cookie, prompt, onProgress)
        return when (val outcome = sent.outcome) {
            is NativeOutcome.Ok ->
                RelayTurnResult.Replied(outcome.data)
            is NativeOutcome.NeedsAuth ->
                RelayTurnResult.Failed(
                    "Sesi Muse kedaluwarsa — login ulang di WebView. ${outcome.message}",
                )
            is NativeOutcome.FallbackWebView ->
                RelayTurnResult.Failed(outcome.message)
            is NativeOutcome.NeedsApproval ->
                denyAndResume(
                    getCreds = { force -> authClient.fetchGatewayCreds(cookie, force) },
                    outcome = outcome,
                    onProgress = onProgress,
                )
        }
    }

    /**
     * Kirim sekali; bila gagal karena koneksi WS tidak terbentuk,
     * tunggu [retryDelayMs] lalu kirim SEKALI lagi dengan kredensial
     * segar (forceRefresh). Semua outcome lain langsung dikembalikan
     * (termasuk NeedsAuth dan NeedsApproval — yang terakhir ditangani
     * [denyAndResume] oleh pemanggil).
     */
    private fun sendWithOneWsRetry(
        cookie: String,
        prompt: String,
        onProgress: ((String) -> Unit)?,
    ) = run {
        val first = noiseClient.sendAndStreamReplyDetailed(
            getCreds = { force -> authClient.fetchGatewayCreds(cookie, force) },
            prompt = prompt,
            onProgress = onProgress,
        )
        val firstOutcome = first.outcome
        if (firstOutcome is NativeOutcome.FallbackWebView &&
            isWsConnectFailure(firstOutcome.message)
        ) {
            sleeper(retryDelayMs)
            noiseClient.sendAndStreamReplyDetailed(
                getCreds = { authClient.fetchGatewayCreds(cookie, true) },
                prompt = prompt,
                onProgress = onProgress,
            )
        } else {
            first
        }
    }

    /**
     * Kebijakan approval relay: TOLAK otomatis (`deny`), lalu
     * lanjutkan streaming. TIDAK PERNAH `allow_once` / `allow_always`
     * otomatis — aksi yang tidak diminta admin tidak boleh disetujui
     * mesin.
     */
    private fun denyAndResume(
        getCreds: (Boolean) -> NativeOutcome<MuseGatewayCreds>,
        outcome: NativeOutcome.NeedsApproval,
        onProgress: ((String) -> Unit)?,
    ): RelayTurnResult {
        val approval = outcome.approval
        val resumed = noiseClient.resolveApprovalAndResumeDetailed(
            getCreds,
            approval.approvalId,
            MuseApproval.DECISION_DENY,
            approval.messageRevision,
            approval.allowAlwaysScope,
            onProgress,
        )
        return when (val resumedOutcome = resumed.outcome) {
            is NativeOutcome.Ok ->
                RelayTurnResult.Replied(
                    resumedOutcome.data,
                    approvalDenied = approval.summary,
                )
            is NativeOutcome.NeedsApproval ->
                // Approval KEDUA di giliran yang sama — berhenti,
                // jangan loop deny tanpa batas.
                RelayTurnResult.ApprovalDenied(
                    summary = resumedOutcome.approval.summary,
                    partialText = resumedOutcome.partialText,
                )
            is NativeOutcome.NeedsAuth ->
                RelayTurnResult.Failed(
                    "Sesi Muse kedaluwarsa saat menolak approval — login ulang di WebView.",
                )
            is NativeOutcome.FallbackWebView ->
                // Keputusan deny sudah terkirim (atau gagal terkirim
                // bersama koneksi) — catat sebagai penolakan dengan
                // teks parsial, bukan kegagalan biasa, supaya jejak
                // approval tidak hilang dari transkrip.
                RelayTurnResult.ApprovalDenied(
                    summary = approval.summary,
                    partialText = outcome.partialText,
                )
        }
    }
}
