package com.masdien.musehub.core.native

import java.net.URI

/**
 * Redaksi untuk layar diagnostik Native PoC (M4).
 *
 * ATURAN TAMPIL — jangan pernah dilanggar:
 * - Token lengkap / cookie lengkap / URL WS lengkap (auth_token ada
 *   di query parameter) TIDAK PERNAH tampil di layar, ringkasan,
 *   atau clipboard.
 * - Yang BOLEH tampil: 4 karakter terakhir token + panjangnya;
 *   host gateway saja; nama cookie saja (tanpa nilai); teks balasan
 *   Muse; durasi tiap langkah; skippedDecodeCount; status langkah.
 *
 * Semua fungsi di sini murni (tanpa I/O) supaya bisa diuji hermetic.
 */
object DiagnosticRedaction {

    /**
     * Token → "••••<4 karakter terakhir> (N karakter)".
     * Token ≤ 4 karakter tidak ditampilkan sama sekali (4 karakter
     * terakhir = token lengkap) — hanya panjangnya.
     */
    fun maskToken(token: String?): String {
        if (token.isNullOrEmpty()) return "— (kosong)"
        if (token.length <= 4) return "•••• (${token.length} karakter)"
        return "••••${token.takeLast(4)} (${token.length} karakter)"
    }

    /**
     * URL WS lengkap → "wss://<host>/v1/noise" (host saja, tanpa
     * query auth_token). URL bukan WS / tidak bisa di-parse →
     * placeholder tanpa host.
     */
    fun maskWsUrl(url: String?): String {
        if (url.isNullOrBlank()) return "—"
        return try {
            val uri = URI(url)
            val host = uri.host?.takeIf { it.isNotBlank() }
                ?: return "wss://(host tidak dikenal)"
            val scheme = if (uri.scheme == "ws") "ws" else "wss"
            "$scheme://$host/v1/noise"
        } catch (e: Exception) {
            "wss://(host tidak dikenal)"
        }
    }

    /**
     * Header Cookie ("nama=nilai; nama2=nilai2") → "N cookie
     * (nama, nama2)" — nama saja, nilai TIDAK PERNAH tampil.
     */
    fun maskCookieHeader(header: String?): String {
        if (header.isNullOrBlank()) return "— (kosong)"
        val names = header.split(";").mapNotNull { part ->
            part.substringBefore("=").trim().takeIf { it.isNotEmpty() }
        }
        if (names.isEmpty()) return "— (kosong)"
        return "${names.size} cookie (${names.joinToString(", ")})"
    }

    /** Potong teks balasan untuk tampilan (teks balasan BOLEH tampil). */
    fun truncateReply(text: String, maxChars: Int = 500): String =
        if (text.length <= maxChars) text else text.take(maxChars) + "…"

    /** Format durasi milidetik untuk tampilan ("120 mdtk" / "1,5 dtk"). */
    fun formatDuration(durationMs: Long?): String {
        if (durationMs == null || durationMs < 0) return "—"
        return if (durationMs < 1_000) "$durationMs mdtk"
        else String.format(java.util.Locale("in", "ID"), "%.1f dtk", durationMs / 1_000.0)
    }

    /**
     * Bersihkan pesan error untuk diagnostik (M5, langkah 5): hapus
     * URL lengkap apa pun (skema `://` + sisanya sampai spasi),
     * query `auth_token`/`vm_id`/`notary_token` yang lolos, dan
     * token mentah. Yang tersisa hanya kelas + pesan wrapper —
     * cukup untuk tahu "gagal di mana", tanpa secret/URL lengkap.
     * Pesan null/kosong → "—".
     */
    fun sanitizeErrorMessage(message: String?): String {
        if (message.isNullOrBlank()) return "—"
        var s = message.trim()
        // URL lengkap apa pun (wss/https/...) → placeholder host saja.
        s = s.replace(Regex("[a-zA-Z][a-zA-Z0-9+.-]*://\\S+"), "(url disembunyikan)")
        // Sisa query auth yang menempel tanpa skema.
        s = s.replace(Regex("(?i)(auth_token|notary_token|vm_id)=\\S+"), "$1=(disembunyikan)")
        return s.take(200)
    }
}
