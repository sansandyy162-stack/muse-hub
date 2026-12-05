package com.masdien.musehub.core

import android.content.Context
import com.masdien.musehub.core.store.DashboardStore

/**
 * Kontrak deteksi notifikasi / pesan belum dibaca.
 *
 * KOREKSI terhadap komentar tahap 1 di file ini: larangan DOM-bridge
 * berlaku untuk RELAY (RelayLogic / RELAY_JS), BUKAN untuk deteksi
 * notifikasi. Deteksi "Muse selesai menjawab" via [NotifyJs] +
 * [NotifyBridge] adalah pola yang DIPANEN dari audit
 * `docs/audit-harvest.md` §3 (terbukti jalan live di HP user sejak
 * v0.19) — dan implementasi di bawah membaca hasil deteksi itu dari
 * [DashboardStore], bukan menebak DOM sendiri.
 *
 * Alur data: [NotifyJs.NOTIFY_JS] di halaman → [NotifyBridge] →
 * `DashboardStore.recordReply()` (unread naik bila user tidak sedang
 * melihat sesi itu) → [BadgeHelper.syncBadge] + [NotificationHelper].
 * Kelas ini hanya MEMBACA statistik itu untuk dashboard / lonceng.
 */
interface NotificationDetector {

    /** Jumlah pesan belum dibaca untuk satu akun. */
    suspend fun unreadCount(accountId: String): Int

    /** Jumlah total pesan belum dibaca semua akun (untuk lonceng). */
    suspend fun totalUnread(): Int

    /** Tandai semua pesan akun sebagai sudah dibaca. */
    suspend fun markAllRead(accountId: String)
}

/**
 * Implementasi live — membaca [DashboardStore.getStats] (file JSON
 * segar per slot, pola audit §6; prefs hanya fallback di dalam store).
 *
 * `DemoNotificationDetector` tahap 1 DIHAPUS — angka demo dari DemoData
 * tidak lagi dipakai di mana pun; unread yang ditampilkan dashboard
 * sekarang berasal dari deteksi nyata.
 */
class LiveNotificationDetector(
    private val context: Context,
) : NotificationDetector {

    override suspend fun unreadCount(accountId: String): Int =
        DashboardStore.getStats(context, accountId).unread.coerceAtLeast(0)

    override suspend fun totalUnread(): Int =
        BadgeHelper.FALLBACK_SLOT_IDS.sumOf { slotId ->
            DashboardStore.getStats(context, slotId).unread.coerceAtLeast(0)
        }

    override suspend fun markAllRead(accountId: String) {
        DashboardStore.clearUnread(context, accountId)
        NotificationHelper.cancelForSlot(context, accountId)
        BadgeHelper.syncBadge(context)
    }
}
