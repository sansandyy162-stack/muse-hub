package com.masdien.musehub.core

import android.content.Context
import android.content.Intent
import com.masdien.musehub.core.store.DashboardStore
import kotlin.math.roundToInt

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
 * Toleransi (bug v1.0.0 + v1.0.5): label live tidak selalu berbentuk
 * kanonik — terima juga bentuk `"used 1%"`, label tanpa `%` sama
 * sekali, persen desimal (`"1.5% used"` — dulu salah baca jadi 5%),
 * kata topup/additional/extra, dan hitungan dari jumlah
 * (`"290M of 29B used"`, `"remaining 28.7B of 29B"`). Bila tetap
 * tidak bisa dihitung → null ("belum terbaca"), BUKAN 0% palsu.
 *
 * Satu-satunya tempat parse ini hidup — dipakai [ServerActionTokenProvider]
 * dan [TokenBridge] supaya keduanya menafsirkan teks yang sama dengan
 * cara yang sama.
 */
internal fun parseExtraUsedPercent(extraText: String): Int? {
    if (extraText.contains("tanpa batas", ignoreCase = true) ||
        extraText.contains("never expires", ignoreCase = true)
    ) return null
    // 1) Persen eksplisit di dekat kata "used"/"terpakai".
    val pctPatterns = listOf(
        """(\d+(?:\.\d+)?)\s*%\s*(?:used|terpakai|digunakan)""",
        """(?:used|terpakai|digunakan)\s*[:\-]?\s*(\d+(?:\.\d+)?)\s*%""",
        """(?:top[-_ ]?up|additional|extra)[^0-9%]{0,30}?(\d+(?:\.\d+)?)\s*%""",
        """(\d+(?:\.\d+)?)\s*%\s*(?:of|dari)\b""",
    )
    for (pattern in pctPatterns) {
        val match = Regex(pattern, RegexOption.IGNORE_CASE).find(extraText) ?: continue
        val value = match.groupValues[1].toDoubleOrNull() ?: continue
        return value.roundToInt().coerceIn(0, 100)
    }
    // 2) Sisa dari total — DIDAHULUKAN dari hitungan "X of Y" di bawah:
    // "remaining 28.7B of 29B" berarti SISA 28.7B → terpakai 1%, bukan
    // 99% (angka pertama di pola "X of Y" dianggap terpakai).
    val remainingPatterns = listOf(
        """(?:remaining|left|sisa)\s*[:\-]?\s*(\d+(?:\.\d+)?)\s*([KMB])?\s*(?:tokens?)?\s*(?:of|dari|/)\s*(\d+(?:\.\d+)?)\s*([KMB])?\s*(?:tokens?)?""",
        """(\d+(?:\.\d+)?)\s*([KMB])?\s*(?:tokens?)?\s*(?:left|remaining|sisa)\s*(?:of|dari|/)\s*(\d+(?:\.\d+)?)\s*([KMB])?\s*(?:tokens?)?""",
    )
    for (remainingPattern in remainingPatterns) {
        val remainingOf = Regex(remainingPattern, RegexOption.IGNORE_CASE).find(extraText)
        if (remainingOf != null) {
            val remaining = tokensAmount(remainingOf.groupValues[1], remainingOf.groupValues[2])
            val total = tokensAmount(remainingOf.groupValues[3], remainingOf.groupValues[4])
            if (remaining != null && total != null && total > 0) {
                return (100.0 * (1.0 - remaining / total)).roundToInt().coerceIn(0, 100)
            }
        }
    }
    // 3) Hitungan dari jumlah: "290M of 29B used" → 1%.
    val ofUsed = Regex(
        """(\d+(?:\.\d+)?)\s*([KMB])?\s*(?:tokens?)?\s*(?:of|dari|/)\s*(\d+(?:\.\d+)?)\s*([KMB])?\s*(?:tokens?)?""",
        RegexOption.IGNORE_CASE,
    ).find(extraText)
    if (ofUsed != null) {
        val used = tokensAmount(ofUsed.groupValues[1], ofUsed.groupValues[2])
        val total = tokensAmount(ofUsed.groupValues[3], ofUsed.groupValues[4])
        if (used != null && total != null && total > 0) {
            return (100.0 * used / total).roundToInt().coerceIn(0, 100)
        }
    }
    return null
}

/** Jumlah token dari angka + sufiks ("29", "1.5B", "500M", "12000"). */
internal fun tokensAmount(number: String, suffix: String): Double? {
    val n = number.replace(",", "").toDoubleOrNull() ?: return null
    return when (suffix.uppercase()) {
        "B" -> n * 1e9
        "M" -> n * 1e6
        "K" -> n * 1e3
        else -> n
    }
}

/**
 * Label total token tambahan dari `extraText`, mis. `"29B"` dari
 * `"1% used (29B tokens left)"` maupun dari `"29B tokens left"`
 * tanpa kurung (bug v1.0.0: label tanpa kurung sebelumnya gagal
 * di-parse sehingga total tampil kosong). v1.0.5: terima juga total
 * telanjang (`"29B"`, `"total: 29B"`, `"29B total"`).
 */
internal fun parseExtraTotalLabel(extraText: String): String {
    val patterns = listOf(
        // "1% used (29B tokens left)" / "29B tokens left"
        """\(?\s*(\d+(?:\.\d+)?\s*[KMB])\s+tokens?\s+left\s*\)?""",
        // "29B tokens" (tanpa "left"), "total: 29B", "29B total"
        """(\d+(?:\.\d+)?\s*[KMB])\s+tokens?\b""",
        """total\s*[:\-]?\s*(\d+(?:\.\d+)?\s*[KMB])""",
        // "290M of 29B" / "28.7B dari 29B" — total sesudah "of"/"dari"
        """(?:of|dari)\s*(\d+(?:\.\d+)?\s*[KMB])""",
        """(\d+(?:\.\d+)?\s*[KMB])\s*(?:total|tokens?)?\s*$""",
    )
    for (pattern in patterns) {
        val match = Regex(pattern, RegexOption.IGNORE_CASE).find(extraText.trim()) ?: continue
        return match.groupValues[1].replace(" ", "")
    }
    return ""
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
