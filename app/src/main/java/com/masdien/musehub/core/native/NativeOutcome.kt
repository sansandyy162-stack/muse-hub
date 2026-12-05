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

    /** Protokol tidak bisa melayani — beralih ke WebView. */
    data class FallbackWebView(val message: String) : NativeOutcome<Nothing>()
}
