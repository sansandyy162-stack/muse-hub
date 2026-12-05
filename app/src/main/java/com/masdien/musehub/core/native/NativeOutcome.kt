package com.masdien.musehub.core.native

/**
 * Taksonomi hasil operasi protokol native Muse — port enum
 * `ProtocolOutcome<T>` dari ldjx7 (`protocol_client.rs`).
 *
 * Aturan pemetaan (lihat `MuseAuthClient`):
 * - [Ok]: operasi berhasil, [data] berisi hasilnya.
 * - [NeedsAuth]: 401/403 di langkah mana pun, cookie kosong, atau
 *   body auth_check valid tapi `ok != true` — sesi kedaluwarsa,
 *   satu-satunya jalan adalah login ulang di WebView.
 * - [NeedsApproval]: server meminta konfirmasi izin (approval) di
 *   tengah streaming — M3. [partialText] adalah balasan sejauh ini,
 *   [approval] permintaan izinnya. Pemanggil WAJIB menampilkan
 *   permintaan ini ke user dan TIDAK auto-decide; keputusan user
 *   diteruskan lewat `MuseNoiseClient.resolveApprovalAndResume`.
 * - [FallbackWebView]: semua kegagalan lain (gagal sewa VM, token
 *   kosong, error jaringan, body bukan JSON, CVM) — BUKAN error
 *   fatal; pemanggil harus beralih ke WebView akun itu.
 *
 * Sengaja TIDAK ada varian error generik: kegagalan protokol tidak
 * pernah menjadi satu-satunya jalan, persis seperti desain ldjx7.
 */
sealed class NativeOutcome<out T> {
    /** Operasi berhasil. */
    data class Ok<T>(val data: T) : NativeOutcome<T>()

    /** Sesi kedaluwarsa — minta login ulang di WebView. */
    data class NeedsAuth(val message: String) : NativeOutcome<Nothing>()

    /**
     * Server meminta konfirmasi izin di tengah streaming.
     * BUKAN error — tampilkan [approval] ke user, jangan auto-decide.
     */
    data class NeedsApproval(
        val partialText: String,
        val approval: DirectApprovalRequest,
    ) : NativeOutcome<Nothing>()

    /** Protokol tidak bisa melayani — beralih ke WebView. */
    data class FallbackWebView(val message: String) : NativeOutcome<Nothing>()
}
