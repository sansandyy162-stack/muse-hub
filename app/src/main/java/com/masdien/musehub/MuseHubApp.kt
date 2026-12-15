package com.masdien.musehub

import android.app.Application
import android.os.Build
import android.util.Log
import android.webkit.WebView
import com.masdien.musehub.core.proxy.ProxyRuntime
import com.masdien.musehub.core.suffixForProcessName

/**
 * Application Muse Hub — isolasi sesi (audit §4.2).
 *
 * Di SETIAP proses (utama + tiap `:acc_*`), sebelum WebView pertama
 * dibuat, suffix data dir diambil dari nama proses:
 * `com.masdien.musehub:acc_<id>` → suffix `"acc_<id>"`, lalu
 * [WebView.setDataDirectorySuffix] dipanggil — cookie, cache,
 * localStorage, dan IndexedDB tiap akun kepisah di folder
 * `app_webview_<suffix>/` masing-masing.
 *
 * Proses utama tidak punya `":"` di namanya → suffix null → tidak
 * set apa-apa dan TIDAK PERNAH membuat WebView (WebView hanya hidup
 * di proses `:acc_*` lewat ChatActivity).
 *
 * `setDataDirectorySuffix()` hanya ada di API 28+ dan hanya bisa
 * dipanggil sekali per proses, sebelum WebView pertama. minSdk
 * proyek ini 28, jadi guard API di sini praktis selalu lolos.
 */
class MuseHubApp : Application() {
    override fun onCreate() {
        super.onCreate()
        var isAccountProcess = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val suffix = suffixForProcessName(Application.getProcessName())
            isAccountProcess = suffix != null
            if (suffix != null) {
                try {
                    WebView.setDataDirectorySuffix(suffix)
                } catch (e: IllegalStateException) {
                    // WebView sudah dibuat sebelum Application.onCreate
                    // selesai — seharusnya tidak terjadi; catat saja,
                    // sesi akun ini akan berbagi data dir default.
                    Log.e("MuseHubApp", "setDataDirectorySuffix terlambat untuk $suffix", e)
                }
            }
            // Proses utama: suffix null → tidak set apa-apa.
        }
        // v1.0.36: runtime proxy per proses — baca setting global,
        // jalankan penerus lokal bila aktif, dan (hanya proses akun)
        // pasang override proxy WebView sedini mungkin, sebelum
        // activity/WebView pertama dibuat, supaya muat pertama
        // muse.ai tidak sempat jalan tanpa proxy.
        ProxyRuntime.init(this, isAccountProcess)
    }
}
