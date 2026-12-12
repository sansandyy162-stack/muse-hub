package com.masdien.musehub.core

import android.content.Context
import com.masdien.musehub.core.store.DashboardStore
import java.io.File

/**
 * Daftar akun + nama tampil — sesuai audit §7.1.
 *
 * - Prefs `"muse_accounts"`, format `"slotId:nama;slotId:nama"`.
 * - Sanitasi nama: buang `;`, `:`, newline, max 30 karakter.
 * - **Install baru mulai KOSONG** (tidak ada akun bawaan).
 *   [addAccount] memakai slot kosong pertama, nama awal `""` — nama
 *   tampil `"Mendeteksi…"` sampai terdeteksi dari sesi
 *   (`"Chat — <nama>"`, dibaca dari [DashboardStore] oleh pemanggil).
 *
 * - KURSI TETAP (kesimpulan verifikasi R4, 6 Des 00:43 WIB):
 *   [AccountRegistry] punya 10 slot TETAP; tiga nama pertama
 *   (acc_dhy/acc_elio/acc_myon) adalah label lama dari versi dulu
 *   supaya sesi lama tidak hilang. [addAccount] memakai slot kosong
 *   PERTAMA, jadi urutan tambah akun menentukan kursi (Myong dulu →
 *   acc_dhy, Dhy kedua → acc_elio, Elio ketiga → acc_myon) — itu
 *   DESAIN, BUKAN bug pemetaan. Nama tampil sudah benar (dari sesi
 *   yang login di kursi itu); sesi/cookie tiap akun tetap milik akun
 *   itu, hanya tersimpan di folder kursi tersebut. JANGAN PERNAH
 *   "memperbaiki" dengan memindah sesi antar kursi, me-rename, atau
 *   memigrasi slotId — itu merusak login. Suffix slot mentah tidak
 *   pernah tampil sebagai identitas (lihat
 *   [AccountRegistry.slotLabel]).
 *
 * - Prioritas nama tampil ([displayName], diputus R4):
 *   **nama terdeteksi dari sesi > nama manual (nickname) > nama
 *   tersimpan > `"Mendeteksi…"`**. Nama sesi live adalah sumber
 *   kebenaran tunggal — nama yang diketik user (di dialog tambah
 *   akun / rename) hanya label/nickname sekunder: ia tampil hanya
 *   bila nama sesi belum terdeteksi, dan tidak pernah menutupi nama
 *   sesi. [sessionName] memberi pemanggil nama sesi sebenarnya;
 *   [nickname] memberi nama manual bila ada.
 * - [setAutoName]: saklar "Ikuti nama akun Muse" — ON hapus tanda
 *   manual, OFF tandai manual. [renameAccount] otomatis mematikan
 *   saklar auto-nama. Tanda manual disimpan di [KEY_MANUAL_NAMES]
 *   (StringSet berisi id slot). CATATAN R4: TIDAK ADA UI untuk
 *   rename / saklar ini di aplikasi saat ini — [renameAccount]
 *   hanya dipanggil dari alur tambah akun (MainActivity), dan
 *   [setAutoName] belum punya pemanggil UI sama sekali. Keduanya
 *   tetap dipertahankan sebagai API store; memasang dialog rename
 *   + saklar butuh plumbing callback di MainActivity (di luar
 *   lingkup R4 — lihat docs/r4-fix.md).
 * - Migrasi v0.35 (BUG 7): migrasi v0.34 menandai SEMUA akun lama
 *   sebagai manual. Di Muse Hub tidak ada data v0.34 (install baru),
 *   jadi tidak ada yang perlu dibersihkan — flag
 *   [KEY_MANUAL_MIGRATED_V035] langsung ditandai selesai saat pertama
 *   kali store dipakai.
 *
 * CATATAN lintas proses (audit §6): SharedPreferences di-cache PER
 * PROSES. Daftar akun hanya ditulis dari proses utama (dashboard),
 * dibaca dari proses utama + proses akun (guard hapus di onResume).
 * Perubahan daftar tidak di-broadcast — proses akun hanya butuh tahu
 * "apakah slot saya masih ada", dan itu dicek segar tiap onResume
 * lewat [hasAccount] (baca prefs selalu lewat instance baru).
 */
class AccountStore(context: Context) {

    private val appContext = context.applicationContext

    private val prefs get() =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateManualFlagsOnce()
    }

    // ------------------------------------------------------------------
    // Model
    // ------------------------------------------------------------------

    data class AccountEntry(
        val slotId: String,
        /** Nama tersimpan mentah ("" = belum ada nama). */
        val savedName: String,
        /** True bila nama ini override manual user. */
        val isManual: Boolean,
    )

    // ------------------------------------------------------------------
    // Baca / tulis
    // ------------------------------------------------------------------

    /** Semua akun terdaftar, urut slot registry (acc_dhy dulu). */
    fun accounts(): List<AccountEntry> {
        val saved = loadRaw()
        val manual = manualSet()
        return AccountRegistry.slots
            .filter { saved.containsKey(it.id) }
            .map { AccountEntry(it.id, saved.getValue(it.id), manual.contains(it.id)) }
    }

    fun hasAccount(slotId: String): Boolean = loadRaw().containsKey(slotId)

    fun savedName(slotId: String): String = loadRaw()[slotId] ?: ""

    /** Email akun (diisi dari dialog tambah akun; tidak diverifikasi). */
    fun getEmail(slotId: String): String =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("$KEY_EMAIL_PREFIX$slotId", "") ?: ""

    fun setEmail(slotId: String, email: String) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("$KEY_EMAIL_PREFIX$slotId", email.trim().take(100))
            .commit()
    }

    fun isManual(slotId: String): Boolean = manualSet().contains(slotId)

    /**
     * Nama tampil. Prioritas (diputus R4): terdeteksi dari sesi >
     * nama manual (nickname) > nama tersimpan > `"Mendeteksi…"`.
     * [detectedName] dibaca pemanggil dari
     * `DashboardStore.getAccountInfo(...).detectedName`.
     * Bila [sessionExpired] true, nama terdeteksi DIABAIKAN — ia
     * basi (dari sesi yang sudah kedaluwarsa/logout) dan tidak boleh
     * lagi tampil sebagai identitas.
     * Logika prioritas murni ada di [resolveDisplayName] (bisa
     * di-unit-test JVM).
     */
    fun displayName(
        slotId: String,
        detectedName: String? = null,
        sessionExpired: Boolean = false,
    ): String {
        val saved = savedName(slotId).trim()
        return resolveDisplayName(
            saved = saved,
            isManual = isManual(slotId),
            detectedName = detectedName,
            sessionExpired = sessionExpired,
        )
    }

    /**
     * Nama sesi sebenarnya (R4) — nama akun Muse yang login di
     * kursi ini, tanpa nickname/manual. "" bila belum terdeteksi.
     * Dipakai pemanggil yang butuh identitas sesi, bukan label.
     */
    fun sessionName(slotId: String, detectedName: String?): String =
        detectedName?.trim().orEmpty()

    /**
     * Nickname manual user untuk slot ini (R4) — nama yang diketik
     * di dialog tambah akun / rename. "" bila tidak ada nama manual.
     * Nickname TIDAK PERNAH menutupi nama sesi (lihat [displayName]).
     */
    fun nickname(slotId: String): String =
        if (isManual(slotId)) savedName(slotId).trim() else ""

    /**
     * Label kursi netral slot ini — "Slot N" (R4). Delegasi ke
     * [AccountRegistry.slotLabel]; suffix slot mentah tidak pernah
     * tampil sebagai identitas.
     */
    fun slotLabel(slotId: String): String = AccountRegistry.slotLabel(slotId)

    /**
     * Bersihkan identitas basi satu slot (R4): kosongkan nama
     * terdeteksi + hapus avatar. Dipanggil saat sesi
     * kedaluwarsa/logout terdeteksi (pembersihan malas dari
     * [com.masdien.musehub.ui.dashboard.loadDashboardAccounts];
     * hook live yang berwenang adalah
     * `MuseAccountBridge.onSessionStatus` — di luar file yang
     * boleh disentuh R4, lihat docs/r4-fix.md). Best-effort:
     * kegagalan tulis/hapus tidak dilempar.
     * v1.0.35 (bug 6): email terdeteksi dari sesi lama ikut
     * dibersihkan — email basi tidak boleh nyangkut di kartu.
     * Email tersimpan (diketik manual) TIDAK dihapus: ia fallback
     * bila sesi baru belum terdeteksi.
     */
    fun clearStaleIdentity(context: Context, slotId: String) {
        try {
            DashboardStore.setDetectedName(context, slotId, "")
        } catch (e: Exception) {
            // Diabaikan — pembersihan best-effort.
        }
        try {
            DashboardStore.setDetectedEmail(context, slotId, "")
        } catch (e: Exception) {
            // Diabaikan — pembersihan best-effort.
        }
        try {
            AvatarStore.deleteAvatar(context, slotId)
        } catch (e: Exception) {
            // Diabaikan — pembersihan best-effort.
        }
    }

    /**
     * Tambah akun di slot kosong pertama. Nama awal `""`.
     * Return null bila semua 10 slot sudah terisi.
     */
    fun addAccount(): AccountEntry? {
        val saved = loadRaw()
        val free = AccountRegistry.slots.firstOrNull { !saved.containsKey(it.id) }
            ?: return null
        saved[free.id] = ""
        saveRaw(saved)
        return AccountEntry(free.id, "", false)
    }

    /**
     * Rename manual: simpan nama + OTOMATIS mematikan auto-nama.
     * Return false bila slot tidak terdaftar.
     * CATATAN R4: saat ini hanya dipanggil dari alur tambah akun
     * (MainActivity — nama yang diketik di dialog). TIDAK ADA dialog
     * rename di aplikasi (klaim "long-press kartu" di KDoc lama
     * salah — tidak ada pemanggil UI long-press). Nama manual yang
     * disimpan di sini adalah nickname sekunder (lihat [displayName]).
     */
    fun renameAccount(slotId: String, name: String): Boolean {
        val saved = loadRaw()
        if (!saved.containsKey(slotId)) return false
        saved[slotId] = sanitizeName(name)
        saveRaw(saved)
        setManualFlag(slotId, true)
        return true
    }

    /**
     * Saklar "Ikuti nama akun Muse": ON = hapus tanda manual (nama
     * terdeteksi berlaku lagi), OFF = tandai manual (nama tersimpan
     * yang berlaku). Return false bila slot tidak terdaftar.
     * CATATAN R4: saklar ini BELUM PUNYA pemanggil UI sama sekali —
     * tidak ada switch "Ikuti nama akun Muse" di aplikasi.
     * Dipertahankan sebagai API store; memasangnya butuh plumbing
     * callback di MainActivity (lihat docs/r4-fix.md).
     */
    fun setAutoName(slotId: String, on: Boolean): Boolean {
        if (!loadRaw().containsKey(slotId)) return false
        setManualFlag(slotId, !on)
        return true
    }

    /**
     * Hapus akun dari daftar + hapus semua datanya
     * ([deleteAccountData]). Return false bila slot tidak terdaftar.
     */
    fun removeAccount(slotId: String): Boolean {
        val saved = loadRaw()
        if (!saved.containsKey(slotId)) return false
        saved.remove(slotId)
        saveRaw(saved)
        setManualFlag(slotId, false)
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove("$KEY_EMAIL_PREFIX$slotId")
            .commit()
        deleteAccountData(slotId)
        return true
    }

    /**
     * Hapus data satu slot: direktori WebView `app_webview_<slotId>`
     * (cookie, cache, localStorage) secara rekursif, state dashboard
     * ([DashboardStore.clearSlot]), dan avatar ([AvatarStore]).
     * Best-effort: kalau proses akun masih hidup, sisa file ikut
     * bersih saat prosesnya mati (dan activity akun menutup sendiri
     * lewat guard onResume). Slot kosong bisa dipakai akun baru.
     */
    fun deleteAccountData(slotId: String): Boolean {
        var ok = true
        try {
            val webViewDir = File(appContext.applicationInfo.dataDir, "app_webview_$slotId")
            if (webViewDir.exists()) {
                webViewDir.deleteRecursively()
                if (webViewDir.exists()) ok = false
            }
        } catch (e: Exception) {
            ok = false
        }
        try { DashboardStore.clearSlot(appContext, slotId) } catch (e: Exception) { ok = false }
        try { AvatarStore.deleteAvatar(appContext, slotId) } catch (e: Exception) { ok = false }
        return ok
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    private fun loadRaw(): MutableMap<String, String> {
        val out = mutableMapOf<String, String>()
        val raw = prefs.getString(KEY_ACCOUNTS, "") ?: ""
        if (raw.isBlank()) return out
        for (part in raw.split(";")) {
            if (part.isBlank()) continue
            val idx = part.indexOf(":")
            if (idx <= 0) continue
            val slotId = part.substring(0, idx)
            // Hanya slot yang dikenal yang diterima.
            if (AccountRegistry.slotById(slotId) == null) continue
            out[slotId] = sanitizeName(part.substring(idx + 1))
        }
        return out
    }

    private fun saveRaw(map: Map<String, String>) {
        val raw = AccountRegistry.slots
            .filter { map.containsKey(it.id) }
            .joinToString(";") { "${it.id}:${map.getValue(it.id)}" }
        prefs.edit().putString(KEY_ACCOUNTS, raw).commit()
    }

    private fun manualSet(): Set<String> =
        prefs.getStringSet(KEY_MANUAL_NAMES, emptySet()) ?: emptySet()

    private fun setManualFlag(slotId: String, manual: Boolean) {
        val set = manualSet().toMutableSet()
        if (manual) set.add(slotId) else set.remove(slotId)
        prefs.edit().putStringSet(KEY_MANUAL_NAMES, set).commit()
    }

    /**
     * Sekali jalan (flag [KEY_MANUAL_MIGRATED_V035]): di Muse Hub
     * tidak ada data v0.34, jadi tidak ada tanda manual hasil
     * bulk-marking yang perlu dibersihkan — flag langsung ditandai.
     */
    private fun migrateManualFlagsOnce() {
        if (prefs.getBoolean(KEY_MANUAL_MIGRATED_V035, false)) return
        prefs.edit().putBoolean(KEY_MANUAL_MIGRATED_V035, true).commit()
    }

    companion object {
        const val PREFS_NAME = "muse_accounts"
        const val KEY_ACCOUNTS = "accounts"
        const val KEY_MANUAL_NAMES = "manual_names"
        const val KEY_MANUAL_MIGRATED_V035 = "manual_migrated_v035"
        const val KEY_EMAIL_PREFIX = "email_"

        /** Nama tampil sebelum nama akun terdeteksi dari sesi. */
        const val DETECTING_LABEL = "Mendeteksi…"

        /** Sanitasi nama: buang `;`, `:`, newline; max 30 karakter. */
        fun sanitizeName(name: String): String =
            name.replace(";", "")
                .replace(":", "")
                .replace("\n", "")
                .replace("\r", "")
                .trim()
                .take(MAX_NAME_LENGTH)

        /**
         * Logika prioritas nama tampil, MURNI (R4 — bisa di-unit-test
         * JVM tanpa Context): nama terdeteksi dari sesi MENANG bila
         * ada dan sesi tidak kedaluwarsa; bila tidak, nama manual
         * (nickname) bila ada; bila tidak, nama tersimpan; bila
         * tidak ada satu pun, [DETECTING_LABEL].
         *
         * [isManual] hanya membedakan "nama tersimpan ini nickname
         * yang diketik user" vs "nama tersimpan lama" — keduanya
         * jatuh di prioritas yang sama (di bawah nama sesi).
         */
        fun resolveDisplayName(
            saved: String,
            isManual: Boolean,
            detectedName: String?,
            sessionExpired: Boolean = false,
        ): String {
            val detected = detectedName?.trim().orEmpty()
            if (!sessionExpired && detected.isNotBlank()) return detected
            val savedTrimmed = saved.trim()
            if (savedTrimmed.isNotBlank()) return savedTrimmed
            return DETECTING_LABEL
        }

        const val MAX_NAME_LENGTH = 30
    }
}
