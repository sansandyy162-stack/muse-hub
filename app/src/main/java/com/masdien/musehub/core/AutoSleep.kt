package com.masdien.musehub.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.masdien.musehub.core.store.DashboardStore

/**
 * Auto-sleep sesi nganggur (v1.0.6).
 *
 * Sesi yang tidak aktif melewati ambang otomatis diakhiri lewat
 * broadcast penutup yang sudah ada ([SessionProbe.requestCloseSession])
 * — TIDAK logout / hapus data: cookie + direktori WebView tetap ada,
 * buka lagi dari Dashboard memulihkan sesi seperti biasa. Sesi yang
 * sedang di foreground tidak pernah ikut tertutup (caller mengecualikan
 * slotnya sendiri lewat [foregroundSlotId]).
 *
 * Waktu terakhir aktif dicatat [DashboardStore.recordLastActive] di
 * onResume/onPause ChatActivity.
 */
object AutoSleep {

    /** 0 = mati. */
    const val OFF = 0

    /** Pilihan di drawer dashboard. */
    val OPTIONS_MINUTES = listOf(15, 30, 60, OFF)

    fun label(minutes: Int): String = when (minutes) {
        OFF -> "Mati"
        else -> "$minutes menit"
    }

    /**
     * Satu sapuan: tutup semua sesi terbuka yang idle melewati ambang,
     * kecuali [foregroundSlotId] (sesi yang sedang dipakai).
     * Sesi tanpa catatan last-active dilewati (jangan tidur — datanya
     * belum ada, mis. sesi yang dibuka sebelum v1.0.6).
     */
    fun sweep(context: Context, foregroundSlotId: String?) {
        try {
            val thresholdMin = DashboardStore.getAutoSleepMinutes(context)
            if (thresholdMin <= 0) return
            val thresholdMs = thresholdMin * 60_000L
            val now = System.currentTimeMillis()
            val open = DashboardStore.getOpenSessionsRaw(context)
            for (slotId in open) {
                if (slotId == foregroundSlotId) continue
                val lastActive = DashboardStore.getLastActive(context, slotId)
                if (lastActive <= 0L) continue
                if (now - lastActive >= thresholdMs) {
                    SessionProbe.requestCloseSession(context, slotId)
                }
            }
        } catch (e: Exception) {
            // Best-effort — auto-sleep tidak boleh mengganggu aplikasi.
        }
    }

    /**
     * Penjadwal sapuan berkala (Handler, tanpa dependensi baru).
     * Sapuan pertama langsung jalan saat start, lalu tiap 60 detik.
     * Caller wajib stop() saat activity-nya pause/destroy.
     */
    class Scheduler(
        context: Context,
        private val foregroundSlotId: String?,
    ) {
        private val appContext = context.applicationContext
        private val handler = Handler(Looper.getMainLooper())
        private val runnable = object : Runnable {
            override fun run() {
                sweep(appContext, foregroundSlotId)
                handler.postDelayed(this, 60_000L)
            }
        }

        fun start() {
            handler.removeCallbacks(runnable)
            handler.post(runnable)
        }

        fun stop() {
            handler.removeCallbacks(runnable)
        }
    }
}
