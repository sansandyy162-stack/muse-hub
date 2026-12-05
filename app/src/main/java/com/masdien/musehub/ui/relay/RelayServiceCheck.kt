package com.masdien.musehub.ui.relay

import android.app.ActivityManager
import android.content.Context
import com.masdien.musehub.core.relay.RelayService

/**
 * Cek apakah [RelayService] sedang berjalan (R3).
 *
 * Dipakai layar room untuk membedakan dua keadaan status RUNNING:
 * - service berjalan → round sungguhan sedang jalan;
 * - service TIDAK berjalan tapi status room masih RUNNING → round
 *   terpotong karena sistem membunuh service (R2: tidak ada
 *   pemulihan otomatis) — UI menampilkan keadaan basi ini + tombol
 *   reset status, jangan biarkan UI macet di RUNNING selamanya.
 *
 * `ActivityManager.getRunningServices` memang deprecated sejak API 26,
 * tapi untuk service MILIK APLIKASI SENDIRI ia tetap mengembalikan
 * daftar yang benar — itulah satu-satunya yang dicek di sini.
 */
@Suppress("DEPRECATION")
fun isRelayServiceRunning(context: Context): Boolean {
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        ?: return false
    return am.getRunningServices(Int.MAX_VALUE).any {
        it.service.className == RelayService::class.java.name
    }
}
