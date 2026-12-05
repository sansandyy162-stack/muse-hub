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
 * - Prioritas nama tampil ([displayName]): **nama manual (override) >
 *   nama terdeteksi dari sesi > nama tersimpan > `"Mendeteksi…"`**.
 *   [load] menyimpan nama mentah supaya [save] tidak menimpa nama
 *   manual dengan nama terdeteksi.
 * - [setAutoName]: saklar "Ikuti nama akun Muse" — ON hapus tanda
 *   manual, OFF tandai manual. [renameAccount] (long-press kartu)
 *   otomatis mematikan saklar auto-nama. Tanda manual disimpan di
 *   [KEY_MANUAL_NAMES] (StringSet berisi id slot).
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
     * Nama tampil. Prioritas: manual > terdeteksi > tersimpan >
     * `"Mendeteksi…"`. [detectedName] dibaca pemanggil dari
     * `DashboardStore.getAccountInfo(...).detectedName`.
     */
    fun displayName(slotId: String, detectedName: String? = null): String {
        val saved = savedName(slotId).trim()
        if (isManual(slotId)) {
            return saved.ifBlank { DETECTING_LABEL }
        }
        val detected = detectedName?.trim().orEmpty()
        if (detected.isNotBlank()) return detected
        if (saved.isNotBlank()) return saved
        return DETECTING_LABEL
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
     * Rename manual (long-press kartu): simpan nama + OTOMATIS
     * mematikan auto-nama. Return false bila slot tidak terdaftar.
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

        const val MAX_NAME_LENGTH = 30
    }
}
