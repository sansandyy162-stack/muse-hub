package com.masdien.musehub.core.native

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * Baca cookie sesi Muse satu akun dari file, dari proses UTAMA (M4).
 *
 * KENAPA FILE, BUKAN CookieManager: layar diagnostik jalan di proses
 * utama, tapi cookie Muse tiap akun ada di data dir WebView proses
 * `:acc_*` — CookieManager proses utama TIDAK melihat cookie akun.
 * Pola file ini sama seperti [com.masdien.musehub.core.SessionProbe.hasCookies]:
 * `app_webview_<slotId>/Default/Cookies` (SQLite) dibuka READ-ONLY.
 *
 * Tentang isi file: WebView Android menyimpan cookie di kolom `value`
 * sebagai plaintext (berbeda dengan Chrome desktop yang memakai
 * `encrypted_value` terenkripsi). Bila `value` kosong, baris itu
 * dilewati — tidak ada upaya dekripsi apa pun.
 *
 * Tentang kunci WAL: bila proses akun sedang hidup, DB bisa terkunci
 * (mode WAL) dan open read-only gagal. Fallback: salin file Cookies
 * + Cookies-wal + Cookies-journal ke cache lalu buka salinannya
 * (best-effort; menyalin tidak mengubah file asli dan tidak
 * mengganggu proses akun). Bila tetap gagal → null (pemanggil
 * menampilkan NeedsAuth + instruksi login, bukan crash).
 *
 * TIDAK ADA nilai cookie yang pernah di-log di file ini. String
 * header cookie hanya hidup di memori pemanggil dan diteruskan ke
 * [MuseAuthClient] — tampilannya selalu lewat
 * [DiagnosticRedaction.maskCookieHeader] (nama saja).
 */
class AccountCookieReader(
    private val context: Context,
    private val dbOpener: CookieDbOpener = RealCookieDbOpener(),
) {

    /**
     * Header Cookie ("nama=nilai; …") untuk akun [slotId], atau null
     * bila file tidak ada / kosong / tidak bisa dibaca / tidak ada
     * cookie muse.ai yang belum kedaluwarsa.
     */
    fun readCookieHeader(slotId: String): String? {
        val cookiesFile = File(
            context.applicationInfo.dataDir,
            "app_webview_$slotId/Default/Cookies",
        )
        if (!cookiesFile.exists() || cookiesFile.length() == 0L) return null
        val rows = try {
            dbOpener.readRows(cookiesFile)
        } catch (e: Exception) {
            null
        } ?: run {
            // DB terkunci proses akun → baca dari salinan di cache.
            try {
                val tmpDir = File(context.cacheDir, "native-poc-cookies-$slotId")
                    .apply { mkdirs() }
                copyCookiesDbFiles(cookiesFile.parentFile ?: return null, tmpDir)
                dbOpener.readRows(File(tmpDir, "Cookies"))
            } catch (e: Exception) {
                null
            }
        } ?: return null
        return buildCookieHeader(rows)
    }

    companion object {
        /**
         * Salin file-file DB Cookies (utama + WAL + journal) dari
         * [sourceDir] ke [destDir]. Murni java.io — bisa diuji di JVM.
         */
        fun copyCookiesDbFiles(sourceDir: File, destDir: File) {
            for (name in listOf("Cookies", "Cookies-wal", "Cookies-journal", "Cookies-shm")) {
                val src = File(sourceDir, name)
                if (src.exists() && src.isFile) {
                    src.copyTo(File(destDir, name), overwrite = true)
                }
            }
        }
    }
}

/** Satu baris cookie muse.ai dari tabel `cookies`. */
data class CookieRow(
    val name: String,
    val value: String,
    /** `expires_utc` Chromium (mikrodetik sejak 1601); 0 = cookie sesi. */
    val expiresUtcUs: Long,
)

/** Abstraksi baca DB supaya unit test JVM bisa memakai fake (SQLite Android hanya stub di JVM). */
interface CookieDbOpener {
    fun readRows(dbFile: File): List<CookieRow>
}

/** Implementasi nyata di atas `android.database.sqlite.SQLiteDatabase` (read-only). */
class RealCookieDbOpener : CookieDbOpener {
    override fun readRows(dbFile: File): List<CookieRow> {
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
            val cursor = db.rawQuery(
                "SELECT name, value, expires_utc FROM cookies WHERE host_key LIKE '%muse.ai%'",
                null,
            )
            cursor.use {
                val nameIdx = it.getColumnIndex("name")
                val valueIdx = it.getColumnIndex("value")
                val expIdx = it.getColumnIndex("expires_utc")
                val rows = mutableListOf<CookieRow>()
                while (it.moveToNext()) {
                    val name = if (nameIdx >= 0) it.getString(nameIdx).orEmpty() else ""
                    val value = if (valueIdx >= 0) it.getString(valueIdx).orEmpty() else ""
                    val exp = if (expIdx >= 0) it.getLong(expIdx) else 0L
                    rows += CookieRow(name, value, exp)
                }
                return rows
            }
        } finally {
            try {
                db?.close()
            } catch (e: Exception) {
                // Abaikan — penutupan best-effort.
            }
        }
    }
}

/**
 * Bangun header Cookie dari baris-baris DB. Murni (tanpa I/O) —
 * bisa diuji hermetic. Aturan: nama/nilai kosong dilewati, cookie
 * kedaluwarsa dilewati (batas memakai epoch Chromium), nama ganda
 * hanya dipakai sekali (kemunculan pertama menang).
 */
fun buildCookieHeader(rows: List<CookieRow>, nowMs: Long = System.currentTimeMillis()): String? {
    // Epoch Chromium: mikrodetik sejak 1601-01-01 =
    // (epoch Unix detik + 11.644.473.600) * 1.000.000.
    val nowChromiumUs = (nowMs / 1_000 + 11_644_473_600L) * 1_000_000L
    val parts = rows
        .filter { it.name.isNotBlank() && it.value.isNotBlank() }
        .filter { it.expiresUtcUs == 0L || it.expiresUtcUs > nowChromiumUs }
        .distinctBy { it.name }
        .map { "${it.name}=${it.value}" }
    return parts.joinToString("; ").takeIf { it.isNotEmpty() }
}
