package com.masdien.musehub.core

import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.masdien.musehub.core.store.DashboardStore

/**
 * Bridge identitas + status sesi — dipanggil TOKEN_JS (audit §2.5, §7.2).
 *
 * Dipakai [TokenJs.TOKEN_JS] lewat `callAccountBridge(...)` (dengan guard
 * `typeof` di sisi JS, jadi halaman tidak crash bila bridge belum
 * didaftarkan):
 * - `onSessionStatus(vmState, vmName, expired)` — hasil intersepsi
 *   `/api/session`; 401 = sesi kedaluwarsa.
 * - `onDetectedName(name)` — nama akun dari `document.title`
 *   ("Chat — <nama>"); hanya subtitle, nama MANUAL user tidak pernah
 *   diganti oleh ini.
 * - `onAvatarFound(url)` — URL avatar terpilih (heuristik skor §7.2);
 *   diunduh + disimpan via [AvatarStore] (cookie sesi akun ini).
 *
 * BUKAN relay: bridge ini hanya menerima sinyal identitas/status dari
 * halaman. Tidak ada pengiriman pesan, tidak ada klik.
 */
class MuseAccountBridge(
    context: Context,
    private val slotId: String,
) {
    private val appContext: Context = context.applicationContext

    fun inject(webView: WebView) {
        webView.addJavascriptInterface(this, "MuseAccountBridge")
    }

    @JavascriptInterface
    fun onSessionStatus(vmState: String, vmName: String, expired: Boolean) {
        DashboardStore.setSessionStatus(appContext, slotId, vmState, vmName, expired)
    }

    @JavascriptInterface
    fun onDetectedName(name: String) {
        if (name.isBlank()) return
        DashboardStore.setDetectedName(appContext, slotId, name)
    }

    /**
     * Email sesi live dari halaman (v1.0.35, bug 6) — dari respons
     * `/api/session` (`source="session"`, tepercaya) atau halaman
     * /settings (`source="settings"`, sudah distabilkan 2 pindai di
     * JS). Email ini MENANG atas email tersimpan yang diketik manual
     * saat tambah akun: kartu dashboard + auto-fill login memakai
     * email sesi yang sebenarnya.
     *
     * Bila identitas sesi BERGANTI (email terdeteksi berubah dari
     * nilai lama, atau pertama kali terdeteksi tapi berbeda dari
     * email tersimpan), token tersimpan DIINVALIDASI — angka token
     * lama dibaca saat akun lain yang login dan tidak boleh lagi
     * tampil sebagai token akun ini. Kartu lalu menampilkan "belum
     * terbaca" yang jujur sampai cek token berikutnya berhasil.
     */
    @JavascriptInterface
    fun onDetectedEmail(email: String, source: String) {
        val clean = email.trim().take(100)
        if (!isValidEmail(clean)) return
        val info = DashboardStore.getAccountInfo(appContext, slotId)
        if (info.detectedEmail == clean) return
        val storedEmail = AccountStore(appContext).getEmail(slotId)
        val drifted = shouldInvalidateTokenOnEmailChange(info.detectedEmail, clean, storedEmail)
        DashboardStore.setDetectedEmail(appContext, slotId, clean)
        // Email sesi live adalah kebenaran untuk slot ini — simpan
        // juga sebagai email akun supaya auto-fill di halaman login
        // berikutnya tidak menawarkan email lama yang sudah tidak
        // dipakai. (Dashboard memakai detectedEmail dari file store
        // lintas proses, bukan prefs ini — jadi tampilan tidak
        // bergantung pada cache SharedPreferences per proses.)
        if (storedEmail != clean) {
            runCatching { AccountStore(appContext).setEmail(slotId, clean) }
        }
        if (drifted) {
            DashboardStore.saveToken(
                appContext, slotId,
                DashboardStore.TokenInfo(
                    remainingPct = -1,
                    resetText = "",
                    extraText = "",
                    checkedAt = System.currentTimeMillis(),
                    planName = "",
                    diagnostic = "Email sesi berubah ($source) — token lama " +
                        "tidak berlaku untuk akun ini. Buka akun untuk mengecek token.",
                    origin = "",
                ),
            )
        }
    }

    @JavascriptInterface
    fun onAvatarFound(url: String) {
        if (url.isBlank()) return
        // Unduh di thread latar — jangan blokir thread bridge WebView.
        Thread {
            try {
                AvatarStore.downloadAvatar(appContext, slotId, url)
            } catch (e: Exception) {
                // Abaikan: avatar gagal = fallback huruf awal.
            }
        }.start()
    }

    companion object {
        /**
         * Validasi email sederhana (v1.0.35, bug 6) — pure,
         * unit-testable. Menolak string kosong / terlalu panjang /
         * tanpa "@" atau domain yang sah, supaya teks halaman yang
         * kebetulan mirip email tidak menimpa identitas slot.
         */
        fun isValidEmail(email: String): Boolean {
            val clean = email.trim()
            if (clean.isEmpty() || clean.length > 100) return false
            return Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$").matches(clean)
        }

        /**
         * Email yang tampil di kartu (v1.0.35, bug 6) — pure,
         * unit-testable. Terdeksi dari sesi menang; bila belum ada,
         * email tersimpan; bila keduanya kosong, "" (kartu menampilkan
         * "Email belum terdeteksi", bukan email lama yang dipaksakan).
         */
        fun resolveDisplayEmail(detectedEmail: String, storedEmail: String): String =
            detectedEmail.trim().ifBlank { storedEmail.trim() }

        /**
         * True bila token tersimpan harus diinvalidasi karena identitas
         * sesi berganti (v1.0.35, bug 6) — pure, unit-testable:
         * email terdeteksi berubah dari nilai lama yang sudah ada,
         * ATAU pertama kali terdeteksi tapi berbeda dari email
         * tersimpan (token lama dibaca saat akun lain yang login).
         */
        fun shouldInvalidateTokenOnEmailChange(
            oldDetected: String,
            newDetected: String,
            storedEmail: String,
        ): Boolean {
            val clean = newDetected.trim()
            if (clean.isEmpty() || clean == oldDetected.trim()) return false
            if (oldDetected.isNotBlank()) return true
            return storedEmail.isNotBlank() && storedEmail.trim() != clean
        }
    }
}
