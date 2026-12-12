package com.masdien.musehub.ui.dashboard

import android.content.Context
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.masdien.musehub.core.AccountRegistry
import com.masdien.musehub.core.AccountStore
import com.masdien.musehub.core.AvatarStore
import com.masdien.musehub.core.MuseAccountBridge
import com.masdien.musehub.core.parseExtraTotalLabel
import com.masdien.musehub.core.parseExtraUsedPercent
import com.masdien.musehub.core.store.DashboardStore
import com.masdien.musehub.model.Account

/**
 * Bangun daftar akun untuk UI dari store nyata (bukan DemoData).
 *
 * Sumber per akun:
 * - Daftar + nama: [AccountStore] (prioritas nama R4: terdeteksi
 *   dari sesi > manual/nickname > tersimpan > "Mendeteksi…").
 * - Token: [DashboardStore.getToken] — `remainingPct = -1` berarti
 *   belum pernah terbaca (audit §2.7): dipetakan ke `freeTokenPercent
 *   = -1`, dan kartu menampilkan "belum terbaca" (bukan angka palsu).
 * - Extra: [parseExtraUsedPercent]/[parseExtraTotalLabel] dari
 *   `extraText` Server Action ("1% used (29B tokens left)").
 * - Statistik: [DashboardStore.getStats] (unread, lastOpenedAt,
 *   loggedIn, colorIndex, muted).
 * - Foto: [AvatarStore.loadAvatarBitmap] (cache per akun, fallback
 *   huruf awal bila tidak ada).
 *
 * Panggil dari thread latar (membaca file JSON + decode bitmap),
 * lalu serahkan hasilnya ke state Compose.
 */
fun loadDashboardAccounts(context: Context, onlyOpenSessions: Boolean = false): List<Account> {
    val store = AccountStore(context)
    val openSessions = if (onlyOpenSessions) DashboardStore.getOpenSessions(context) else null
    return store.accounts().map { entry ->
        val info = DashboardStore.getAccountInfo(context, entry.slotId)
        // R4 (B.4): sesi kedaluwarsa → nama terdeteksi + avatar
        // dari sesi lama adalah identitas BASI: bersihkan sekali di
        // sini (pembersihan malas; hook live yang berwenang adalah
        // MuseAccountBridge.onSessionStatus — di luar file R4).
        // Setelah dibersihkan, displayName jatuh ke nickname /
        // "Mendeteksi…" dan avatar kembali ke huruf awal — identitas
        // basi tidak lagi tampil sebagai identitas akun. Dipanggil
        // tiap load selama expired, tapi setDetectedName("") no-op
        // bila sudah kosong dan hapus avatar best-effort.
        if (info.sessionExpired) {
            store.clearStaleIdentity(context, entry.slotId)
        }
        val token = DashboardStore.getToken(context, entry.slotId)
        val stats = DashboardStore.getStats(context, entry.slotId)
        val slotIndex = AccountRegistry.slots
            .indexOfFirst { it.id == entry.slotId }.coerceAtLeast(0)
        val colorIndex = if (stats.colorIndex >= 0) stats.colorIndex else slotIndex
        val bitmap: ImageBitmap? = try {
            AvatarStore.loadAvatarBitmap(context, entry.slotId)?.asImageBitmap()
        } catch (e: Exception) {
            null
        }
        Account(
            id = entry.slotId,
            displayName = store.displayName(
                entry.slotId,
                info.detectedName.ifBlank { null },
                sessionExpired = info.sessionExpired,
            ),
            // v1.0.35 (bug 6): email terdeteksi dari sesi live menang
            // atas email yang diketik manual saat tambah akun — kartu
            // menampilkan akun yang sedang dipakai, bukan email lama.
            email = MuseAccountBridge.resolveDisplayEmail(
                info.detectedEmail,
                store.getEmail(entry.slotId),
            ),
            // -1 = belum terbaca; kartu menanganinya secara eksplisit.
            freeTokenPercent = token.remainingPct,
            // null = belum terbaca — JANGAN di-coerce ke 0 (bug v1.0.0:
            // 0% palsu + total kosong membuat jumlah token tambahan
            // tidak pernah muncul).
            extraTokenUsedPercent = parseExtraUsedPercent(token.extraText),
            extraTokenTotalLabel = parseExtraTotalLabel(token.extraText),
            unreadCount = stats.unread,
            lastOpenedLabel = formatRelativeTime(stats.lastOpenedAt),
            accentColor = ACCENT_COLORS[colorIndex % ACCENT_COLORS.size],
            isLoggedIn = stats.loggedIn && !info.sessionExpired,
            avatarBitmap = bitmap,
            rawExtraText = token.extraText,
            tokenCheckedAt = token.checkedAt,
            tokenDiagnostic = token.diagnostic,
            tokenOrigin = token.origin,
            lastReplySnippet = stats.lastReplySnippet,
            lastReplyAt = stats.lastReplyAt,
        )
    }.let { list ->
        // v1.0.5: bar tab hanya menampilkan sesi yang sedang terbuka.
        // Dashboard utama + pusat notifikasi memakai daftar lengkap
        // (onlyOpenSessions = false, default).
        if (openSessions != null) list.filter { it.id in openSessions } else list
    }
}

/** Warna aksen kartu per slot (5 warna, audit §7.3 colorIndex). */
private val ACCENT_COLORS = longArrayOf(
    0xFF22C55E, // hijau
    0xFF3B82F6, // biru
    0xFFA855F7, // ungu
    0xFF06B6D4, // cyan
    0xFFF59E0B, // amber
)

/**
 * Daftar akun RINGAN sinkron untuk render pertama tab bar (v1.0.4).
 * Hanya baca [AccountStore] (SharedPreferences, parse string murah) +
 * satu file JSON kecil [DashboardStore.getAccountInfo] per slot untuk
 * nama terdeteksi — TIDAK menyentuh token / decode bitmap, jadi aman
 * dipanggil di thread UI. R4: nama di sini memakai SATU helper yang
 * sama dengan [loadDashboardAccounts] (nama terdeteksi dari sesi
 * menang) — sebelumnya fungsi ringan ini memakai nama tersimpan saja,
 * sehingga tab bar sempat menampilkan nickname/label lama sementara
 * kartu dashboard menampilkan nama sesi.
 * Daftar lengkap (token, unread, bitmap avatar) menyusul lewat
 * [loadDashboardAccounts] dan mengganti state ini.
 */
fun loadLightAccounts(context: Context, onlyOpenSessions: Boolean = false): List<Account> {
    val store = AccountStore(context)
    val openSessions = if (onlyOpenSessions) DashboardStore.getOpenSessions(context) else null
    return store.accounts().map { entry ->
        val slotIndex = AccountRegistry.slots
            .indexOfFirst { it.id == entry.slotId }.coerceAtLeast(0)
        val info = try {
            DashboardStore.getAccountInfo(context, entry.slotId)
        } catch (e: Exception) {
            null
        }
        Account(
            id = entry.slotId,
            displayName = store.displayName(
                entry.slotId,
                detectedName = info?.detectedName?.ifBlank { null },
                sessionExpired = info?.sessionExpired ?: false,
            ),
            // v1.0.35 (bug 6): sama seperti daftar lengkap — email
            // sesi live menang atas email manual (lihat atas).
            email = MuseAccountBridge.resolveDisplayEmail(
                info?.detectedEmail.orEmpty(),
                store.getEmail(entry.slotId),
            ),
            // -1 / null = belum terbaca; tab bar tidak menampilkan token.
            freeTokenPercent = -1,
            extraTokenUsedPercent = null,
            extraTokenTotalLabel = "",
            unreadCount = 0,
            lastOpenedLabel = "Belum dibuka",
            accentColor = ACCENT_COLORS[slotIndex % ACCENT_COLORS.size],
            isLoggedIn = false,
        )
    }.let { list ->
        if (openSessions != null) list.filter { it.id in openSessions } else list
    }
}

/**
 * Label relatif "Terakhir dibuka": "Baru saja" (< 1 menit),
 * "N menit yang lalu", "N jam yang lalu", "Kemarin", "N hari lalu",
 * lalu tanggal singkat. `0` (belum pernah dibuka) → "Belum dibuka".
 */
fun formatRelativeTime(epochMs: Long): String {
    if (epochMs <= 0L) return "Belum dibuka"
    val diffMin = (System.currentTimeMillis() - epochMs).coerceAtLeast(0L) / 60_000
    return when {
        diffMin < 1 -> "Baru saja"
        diffMin < 60 -> "$diffMin menit yang lalu"
        diffMin < 60 * 24 -> "${diffMin / 60} jam yang lalu"
        diffMin < 60 * 48 -> "Kemarin"
        diffMin < 60 * 24 * 30 -> "${diffMin / (60 * 24)} hari lalu"
        else -> java.text.SimpleDateFormat(
            "d MMM yyyy",
            java.util.Locale("in", "ID"),
        ).format(java.util.Date(epochMs))
    }
}
