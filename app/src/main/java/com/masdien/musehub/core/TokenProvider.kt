package com.masdien.musehub.core

import android.content.Context
import android.content.Intent
import com.masdien.musehub.core.store.DashboardStore

/**
 * Kontrak pembaca token Muse.
 *
 * Pola yang dipakai (audit-harvest.md §2): baca token lewat Server
 * Action resmi Muse (`fetchSubscriptionAction`) dari dalam WebView
 * yang sedang login, BUKAN lewat DOM scraping. DOM hanya cadangan
 * di dalam TOKEN_JS bila Server Action gagal.
 *
 * Batasan arsitektur yang mengikat (baca sebelum memakai [refreshAll]):
 * live check HANYA bisa jalan di dalam WebView proses akun itu sendiri
 * ([TokenBridge] + [TokenJs.TOKEN_JS]) — proses dashboard tidak punya
 * sesi login akun tersebut dan tidak boleh menebak angka. Karena itu:
 * - [readTokens] membaca nilai TERSIMPAN via [DashboardStore.getToken]
 *   (cepat, tanpa WebView; null bila belum pernah terbaca).
 * - [refreshAll] hanya menyiarkan permintaan ke activity akun yang
 *   sedang warm; akun yang dingin terisi oleh auto-sync senyap 1,5 dtk
 *   sesudah WebView-nya load (guard `__museInitialSyncScheduled`).
 *
 * TIDAK ada fallback demo di sini: [DemoTokenProvider] tahap 1 DIHAPUS.
 * Angka demo yang dipakai diam-diam sama berbahayanya dengan angka
 * tebakan — bila belum terbaca, kembalikan null ("belum terbaca",
 * `remainingPct = -1` di store, audit §2.7).
 */
interface TokenProvider {

    /** Hasil pembacaan token satu akun. */
    data class TokenState(
        /** Sisa token free, 0..100 (%). null = belum terbaca. */
        val freePercent: Int?,
        /** Pemakaian token tambahan, 0..100 (% dari total). null = belum terbaca. */
        val extraUsedPercent: Int?,
        /** Label total token tambahan, mis. "29B". */
        val extraTotalLabel: String,
        /** Kapan terakhir berhasil dibaca (epoch ms). */
        val lastReadAtMs: Long,
    )

    /** Baca token akun [accountId]. Mengembalikan null bila belum terbaca. */
    suspend fun readTokens(accountId: String): TokenState?

    /** Paksa refresh token semua akun yang login (dipakai dashboard). */
    suspend fun refreshAll()

    companion object {
        /**
         * Action broadcast permintaan cek token. Dikirim [refreshAll]
         * tanpa extra slot = semua activity akun yang warm diminta cek.
         * Activity akun (ChatActivity, TODO pekerja lain) mendaftarkan
         * receiver ini (RECEIVER_NOT_EXPORTED) dan memanggil
         * `TokenBridge.requestTokenCheck()` saat menerimanya. Akun yang
         * tidak warm (tidak ada activity hidup) mengabaikan broadcast —
         * tokennya terisi oleh auto-sync 1,5 dtk sesudah WebView akun
         * itu dibuka dan load.
         */
        const val ACTION_REQUEST_TOKEN_CHECK = "com.masdien.musehub.REQUEST_TOKEN_CHECK"
    }
}

/**
 * Parse `extraText` Server Action menjadi pemakaian token tambahan.
 *
 * Format yang diparse (audit §2.3/§2.8): `"1% used (29B tokens left)"`
 * → used = 1, total = `"29B"`. `"Tanpa batas"` / `"Never expires"` →
 * null / `""` (tidak ada pemakaian yang bisa dihitung).
 *
 * Toleransi (bug v1.0.0): label live tidak selalu berbentuk kanonik —
 * terima juga bentuk `"used 1%"` dan label tanpa `%` sama sekali
 * (saat itu pemakaian = null/"belum terbaca", BUKAN 0% palsu).
 *
 * Satu-satunya tempat parse ini hidup — dipakai [ServerActionTokenProvider]
 * dan [TokenBridge] supaya keduanya menafsirkan teks yang sama dengan
 * cara yang sama.
 */
internal fun parseExtraUsedPercent(extraText: String): Int? {
    if (extraText.contains("tanpa batas", ignoreCase = true) ||
        extraText.contains("never expires", ignoreCase = true)
    ) return null
    val match = Regex("""(\d+)\s*%\s*used""", RegexOption.IGNORE_CASE).find(extraText)
        ?: Regex("""used\s*(\d+)\s*%""", RegexOption.IGNORE_CASE).find(extraText)
        ?: return null
    val value = match.groupValues[1].toIntOrNull() ?: return null
    return value.coerceIn(0, 100)
}

/**
 * Label total token tambahan dari `extraText`, mis. `"29B"` dari
 * `"1% used (29B tokens left)"` maupun dari `"29B tokens left"`
 * tanpa kurung (bug v1.0.0: label tanpa kurung sebelumnya gagal
 * di-parse sehingga total tampil kosong).
 */
internal fun parseExtraTotalLabel(extraText: String): String {
    val match = Regex(
        """\(?\s*(\d+(?:\.\d+)?\s*[A-Za-z]*)\s+tokens?\s+left\s*\)?""",
        RegexOption.IGNORE_CASE,
    ).find(extraText) ?: return ""
    return match.groupValues[1].replace(" ", "")
}

/**
 * Implementasi nyata: baca token dari penyimpanan lintas proses.
 *
 * Nilai ditulis oleh [TokenBridge.onTokenFound] (yang dipicu TOKEN_JS
 * di dalam WebView akun yang login) via [DashboardStore.saveToken].
 * [readTokens] TIDAK menyentuh WebView dan TIDAK memicu cek live —
 * itu tugas [TokenBridge] di proses akun.
 */
class ServerActionTokenProvider(context: Context) : TokenProvider {

    private val appContext: Context = context.applicationContext

    override suspend fun readTokens(accountId: String): TokenProvider.TokenState? {
        val info = DashboardStore.getToken(appContext, accountId)
        // remainingPct < 0 = belum pernah terbaca (audit §2.7).
        if (info.remainingPct < 0) return null
        return TokenProvider.TokenState(
            freePercent = info.remainingPct,
            extraUsedPercent = parseExtraUsedPercent(info.extraText),
            extraTotalLabel = parseExtraTotalLabel(info.extraText),
            lastReadAtMs = info.checkedAt,
        )
    }

    override suspend fun refreshAll() {
        // Live check hanya bisa jalan di dalam WebView proses akun
        // (TokenBridge). Dashboard tidak bisa memaksa akun yang dingin:
        // broadcast ini hanya membangunkan activity akun yang warm;
        // akun dingin terisi oleh auto-sync 1,5 dtk sesudah WebView-nya
        // load saat dibuka user. Jangan pernah mengisi angka dari sini.
        val intent = Intent(TokenProvider.ACTION_REQUEST_TOKEN_CHECK).apply {
            setPackage(appContext.packageName)
        }
        appContext.sendBroadcast(intent)
    }
}
