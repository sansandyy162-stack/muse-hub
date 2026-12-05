package com.masdien.musehub.core.native

import android.webkit.CookieManager

/**
 * Sumber cookie sesi Muse untuk jalur native (M2).
 *
 * Satu fungsi kecil yang jelas — sengaja TIDAK mengubah ChatActivity
 * atau alur WebView apa pun. Dipanggil dari proses `:acc_*` akun itu,
 * yang cookie store-nya sudah terisolasi per akun (WebView
 * `setDataDirectorySuffix` per akun), jadi cookie yang terbaca adalah
 * cookie akun itu saja.
 *
 * Mengembalikan null bila tidak ada cookie / CookieManager belum siap.
 * TIDAK PERNAH mencetak nilai cookie ke log.
 */
object CookieProvider {
    const val MUSE_URL = "https://muse.ai"

    fun getMuseCookieHeader(): String? {
        return try {
            CookieManager.getInstance().getCookie(MUSE_URL)?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }
}
