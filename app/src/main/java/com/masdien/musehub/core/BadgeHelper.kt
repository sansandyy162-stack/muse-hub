package com.masdien.musehub.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.masdien.musehub.MainActivity
import com.masdien.musehub.core.store.DashboardStore

/**
 * Badge angka di ikon launcher — dipanen dari audit
 * `docs/audit-harvest.md` §3.4 (Circle-Muse `BadgeHelper.kt`).
 *
 * Jalur standar Android (API 26+; dipakai One UI Samsung di Android 8+):
 * launcher menampilkan badge dari NOTIFIKASI AKTIF aplikasi. Karena itu
 * badge dijaga lewat satu notifikasi ringkasan (ID 999) yang membawa
 * `setNumber(total belum dibaca)`.
 *
 * - Channel `muse_badge` ("Belum dibaca"), `IMPORTANCE_LOW`
 *   (tanpa bunyi/getar), `ongoing` (tidak bisa di-swipe), tap →
 *   dashboard ([MainActivity]).
 * - Total 0 → notifikasi dicabut (badge hilang).
 * - Hitungan = total unread dari akun yang TIDAK dibisukan.
 * - Notifikasi per akun digabung dalam satu grup (`muse_replies`)
 *   dengan ringkasan ini sebagai group summary.
 * - Yang TIDAK dipakai: legacy Samsung BadgeProvider
 *   (`com.sec.android.provider.badge`) — pra-Android 8, butuh izin
 *   tambahan, diabaikan One UI di API 28+.
 *
 * Dipanggil dari: [NotifyBridge.onReplyFinished] (sesudah recordReply),
 * `markOpened` / `onResume` sesi akun, dan refresh dashboard.
 *
 * Dipakai API framework langsung (tanpa androidx.core) supaya tidak
 * menambah dependensi.
 */
object BadgeHelper {

    /** ID notifikasi ringkasan badge (audit §3.4). */
    const val SUMMARY_NOTIFICATION_ID = 999

    /** Channel notifikasi ringkasan badge. */
    const val CHANNEL_BADGE = "muse_badge"

    /** Grup yang sama dengan notifikasi per akun ([NotificationHelper.GROUP_KEY]). */
    const val GROUP_KEY = "muse_replies"

    /**
     * Daftar semua slot akun (dari [AccountRegistry]) untuk menghitung
     * total unread. Slot yang belum pernah dipakai mengembalikan
     * statistik default (unread 0), jadi tidak menggelembungkan
     * hitungan.
     */
    val FALLBACK_SLOT_IDS: List<String> get() = AccountRegistry.slots.map { it.id }

    /** Sinkronkan badge launcher dengan total unread akun yang tidak dibisukan. */
    fun syncBadge(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        var total = 0
        for (slotId in FALLBACK_SLOT_IDS) {
            val stats = try {
                DashboardStore.getStats(context, slotId)
            } catch (e: Exception) {
                continue
            }
            if (!stats.muted) total += stats.unread.coerceAtLeast(0)
        }
        if (total <= 0) {
            nm.cancel(SUMMARY_NOTIFICATION_ID)
            return
        }
        ensureBadgeChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, CHANNEL_BADGE)
            .setContentTitle("Muse Hub")
            .setContentText("$total pesan belum dibaca")
            .setSmallIcon(com.masdien.musehub.R.mipmap.ic_launcher)
            .setNumber(total)
            .setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
        nm.notify(SUMMARY_NOTIFICATION_ID, notification)
    }

    /** Buat channel badge sekali (idempotent — aman dipanggil berulang). */
    private fun ensureBadgeChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_BADGE) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_BADGE,
                "Belum dibaca",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }
}
