package com.masdien.musehub.core

import android.content.Context
import android.os.Build
import android.webkit.WebView

/**
 * Kontrak isolasi sesi — IMPLEMENTASI NYATA (WebView-first, v1).
 *
 * Keputusan yang dipertahankan dari audit v0.36 (§4):
 * 1 akun = 1 proses + 1 WebView data dir. Sesi/cookie satu akun
 * TIDAK BOLEH bocor ke akun lain.
 *
 * Cara kerja:
 * - 10 slot tetap di [AccountRegistry]: `acc_dhy`, `acc_elio`,
 *   `acc_myon`, `acc_04` s.d. `acc_10`. Slot proses 0..9 = indeks
 *   slot di registry. Proses Android HARUS dideklarasikan statis di
 *   manifest — slot tidak bisa dibuat sambil jalan.
 * - Suffix WebView data dir HARUS `"acc_<id>"` per akun, sama dengan
 *   id slot (bukan hash, bukan nomor). Suffix lama `acc_dhy` /
 *   `acc_elio` / `acc_myon` dipertahankan supaya sesi yang sudah
 *   login tidak hilang.
 * - [WebView.setDataDirectorySuffix] dipanggil sekali per proses,
 *   SEBELUM WebView pertama dibuat di proses itu — memanggilnya
 *   sesudah WebView dibuat akan crash. Pemanggilannya dilakukan di
 *   [com.masdien.musehub.MuseHubApp.onCreate] berdasarkan nama
 *   proses ([suffixForProcessName]); proses utama tidak set apa-apa
 *   dan TIDAK PERNAH membuat WebView.
 *
 * BATASAN API 26–27: `setDataDirectorySuffix()` hanya ada di API 28+.
 * Pada API 26–27 tidak ada suffix — satu-satunya isolasi yang
 * tersedia adalah pemisahan proses (cookie/cache in-memory kepisah,
 * tapi data dir WebView di disk tetap berbagi folder default).
 * Karena itu minSdk proyek ini 28 (lihat app/build.gradle.kts) dan
 * cabang API < 28 di bawah ini praktis tidak terjangkau — dipertahankan
 * sebagai pengaman + dokumentasi, bukan sebagai jalur yang didukung.
 */
interface SessionManager {

    /** Slot proses yang dipakai satu akun (0..9). */
    data class AccountSession(
        val accountId: String,
        /** Nomor slot proses = indeks slot di [AccountRegistry] (0..9). */
        val processSlot: Int,
        /** Suffix WebView data dir — SELALU id slot, mis. "acc_dhy". */
        val dataDirSuffix: String,
    )

    /** Daftarkan akun dan alokasikan slot proses + data dir. */
    fun registerAccount(accountId: String): AccountSession

    /** Hapus sesi akun dari registry memori (penghapusan data disk
     *  adalah tugas [AccountStore.deleteAccountData]). */
    fun removeAccount(accountId: String)

    /** Sesi untuk akun, atau null bila belum terdaftar. */
    fun sessionFor(accountId: String): AccountSession?

    /**
     * Panggil SEBELUM WebView pertama dibuat di proses ini.
     * Pada API >= 28 memanggil [WebView.setDataDirectorySuffix].
     */
    fun prepareWebViewDataDir(context: Context, session: AccountSession)
}

/**
 * Ambil suffix WebView dari nama proses, atau null bila proses ini
 * bukan proses akun. Nama proses akun berbentuk
 * `com.masdien.musehub:acc_<id>` — bagian sesudah ":" dipakai hanya
 * bila diawali `"acc_"`. Proses utama (tanpa ":") → null.
 */
fun suffixForProcessName(processName: String?): String? {
    val suffix = processName?.substringAfter(":", "") ?: return null
    return if (suffix.startsWith("acc_")) suffix else null
}

/** Implementasi nyata — alokasi slot dari [AccountRegistry]. */
class RealSessionManager : SessionManager {
    private val sessions = mutableMapOf<String, SessionManager.AccountSession>()

    override fun registerAccount(accountId: String): SessionManager.AccountSession {
        sessions[accountId]?.let { return it }
        val slot = AccountRegistry.slotForAccount(accountId)
            ?: error("Slot tidak dikenal untuk akun: $accountId")
        val index = AccountRegistry.slots.indexOf(slot)
        val session = SessionManager.AccountSession(
            accountId = slot.id,
            processSlot = index,
            // Suffix HARUS id slot ("acc_<id>") — bukan hash/nomor.
            dataDirSuffix = slot.id,
        )
        sessions[slot.id] = session
        return session
    }

    override fun removeAccount(accountId: String) {
        // Hapus juga kunci alias ("dhy" dsb.) yang mungkin dipakai saat register.
        val slotId = AccountRegistry.slotForAccount(accountId)?.id ?: accountId
        sessions.remove(slotId)
        sessions.remove(accountId)
        // CATATAN: data WebView di disk TIDAK dihapus di sini — itu tugas
        // AccountStore.deleteAccountData(slotId).
    }

    override fun sessionFor(accountId: String): SessionManager.AccountSession? {
        sessions[accountId]?.let { return it }
        val slotId = AccountRegistry.slotForAccount(accountId)?.id ?: return null
        return sessions[slotId]
    }

    override fun prepareWebViewDataDir(
        context: Context,
        session: SessionManager.AccountSession,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // HARUS sebelum WebView pertama di proses ini; hanya bisa
            // dipanggil sekali per proses (WebView melempar
            // IllegalStateException bila sudah ada WebView).
            WebView.setDataDirectorySuffix(session.dataDirSuffix)
        } else {
            // API 26–27: tidak ada suffix; andalkan pemisahan proses
            // saja (lihat dokumentasi di atas). minSdk 28 membuat
            // cabang ini tidak terjangkau di build saat ini.
        }
    }
}
