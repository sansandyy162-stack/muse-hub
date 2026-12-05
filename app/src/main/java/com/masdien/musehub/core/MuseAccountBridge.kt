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
}
