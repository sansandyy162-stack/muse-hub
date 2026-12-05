package com.masdien.musehub.core

import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.masdien.musehub.MainActivity
import com.masdien.musehub.core.store.DashboardStore

/**
 * Bridge Kotlin untuk [NotifyJs.NOTIFY_JS] — dipanen dari audit
 * `docs/audit-harvest.md` §3.2 (Circle-Muse `NotifyBridge`).
 *
 * BUKAN relay: bridge ini hanya menerima sinyal "Muse mulai / selesai
 * menjawab" dari halaman dan mengubahnya menjadi statistik + notifikasi.
 * Tidak ada pengiriman pesan, tidak ada klik, tidak ada broadcast relay.
 *
 * Alur `onReplyFinished` (audit §3.2, urutan dipertahankan):
 * 1. Statistik SELALU dicatat via [DashboardStore.recordReply] —
 *    `unread` naik hanya bila user TIDAK sedang melihat sesi ini.
 * 2. [BadgeHelper.syncBadge] — badge launcher ikut diperbarui.
 * 3. Callback [onReplyFinished] milik pemilik WebView dipanggil
 *    (mis. untuk menyegarkan UI chat) — selalu, baik foreground
 *    maupun background.
 * 4. Bila user sedang melihat sesi ini (`isForeground`) → return,
 *    tidak ada notifikasi sistem.
 * 5. Bila akun dibisukan (`Stats.muted`) → return, statistik tetap
 *    tercatat tapi tidak ada notifikasi sistem.
 * 6. Selain itu → [NotificationHelper.notifyReplyDone].
 *
 * CATATAN THREAD: metode `@JavascriptInterface` dipanggil dari thread
 * bridge WebView (bukan main thread). Semua yang dilakukan di sini
 * (baca/tulis file JSON, broadcast, NotificationManager) aman dari
 * thread mana pun; tidak ada sentuhan UI langsung.
 *
 * Cara pakai (pemilik WebView, mis. ChatActivity / ChatScreen):
 * ```kotlin
 * val bridge = NotifyBridge(context, slotId, isForeground = { /* sedang dilihat */ }) { snippet ->
 *     // Opsional: reaksi UI saat balasan selesai.
 * }
 * bridge.inject(webView)                       // daftarkan interface
 * // ... di onPageFinished:
 * webView.evaluateJavascript(NotifyJs.NOTIFY_JS, null)
 * ```
 * [inject] HANYA mendaftarkan interface; evaluasi [NotifyJs.NOTIFY_JS]
 * dilakukan pemilik WebView di `onPageFinished` (pola inject di
 * `onPageFinished` — audit §7.4).
 *
 * @param context Context apa pun (disimpan sebagai applicationContext).
 * @param slotId Id slot akun, mis. "acc_dhy".
 * @param isForeground True bila user sedang melihat sesi akun ini.
 * @param onReplyFinished Callback saat satu balasan selesai, membawa
 *   cuplikan teks (bisa string kosong — lihat [NotifyJs]).
 */
class NotifyBridge(
    context: Context,
    private val slotId: String,
    private val isForeground: () -> Boolean,
    onReplyFinished: (String) -> Unit,
) {
    // Disimpan dengan nama berbeda dari metode @JavascriptInterface
    // onReplyFinished(String) di bawah — supaya pemanggilan callback
    // dari dalam metode itu tidak menjadi rekursi ke dirinya sendiri.
    private val replyFinishedCallback = onReplyFinished
    private val appContext: Context = context.applicationContext

    /**
     * Daftarkan bridge ini ke WebView dengan nama `MuseNotifyBridge`
     * (nama persis — dipakai [NotifyJs.NOTIFY_JS]; jangan diubah tanpa
     * alasan, lihat audit §7.4).
     */
    fun inject(webView: WebView) {
        webView.addJavascriptInterface(this, "MuseNotifyBridge")
    }

    /**
     * Dipanggil JS sekali saat satu balasan mulai terdeteksi
     * (tombol Stop muncul / teks mulai streaming).
     *
     * Dipakai untuk menyingkirkan notifikasi "selesai menjawab" yang
     * sudah basi dari balasan sebelumnya — balasan baru sedang jalan,
     * jadi notifikasi lama tidak lagi relevan.
     */
    @JavascriptInterface
    fun onReplyStarted() {
        try {
            NotificationHelper.cancelForSlot(appContext, slotId)
        } catch (e: Exception) {
            // Notifikasi basi yang gagal dibatalkan bukan kesalahan fatal.
        }
    }

    /** Dipanggil JS saat Muse selesai menjawab; [snippet] max 140 karakter. */
    @JavascriptInterface
    fun onReplyFinished(snippet: String) {
        val foreground = try {
            isForeground()
        } catch (e: Exception) {
            false
        }
        try {
            // 1. Statistik selalu dicatat; unread hanya bila background.
            // Cuplikan + waktu disimpan untuk pusat notifikasi (v1.0.5).
            DashboardStore.recordReply(appContext, slotId, markUnread = !foreground, snippet = snippet)
            // 2. Badge launcher.
            BadgeHelper.syncBadge(appContext)
        } catch (e: Exception) {
            // Statistik/badge gagal -> notifikasi tetap diusahakan di bawah.
        }
        // 3. Callback pemilik WebView — selalu dipanggil.
        try {
            replyFinishedCallback(snippet)
        } catch (e: Exception) {
            // Callback milik pemanggil; kegagalannya bukan urusan bridge.
        }
        // 4. User sedang melihat sesi ini -> tanpa notifikasi sistem.
        if (foreground) return
        // 5. Akun dibisukan -> tanpa notifikasi sistem (statistik tetap tercatat).
        val muted = try {
            DashboardStore.getStats(appContext, slotId).muted
        } catch (e: Exception) {
            false
        }
        if (muted) return
        // 6. Notifikasi sistem per akun. Ketuk → activity Chat slot itu
        // (proses :acc_*), bukan dashboard.
        try {
            NotificationHelper.notifyReplyDone(
                appContext,
                slotId = slotId,
                displayName = displayNameFor(slotId),
                snippet = snippet,
                activityClass = AccountRegistry.slotById(slotId)?.activity
                    ?: MainActivity::class.java,
            )
        } catch (e: Exception) {
            // Notifikasi gagal (mis. channel dimatikan user) -> diam saja.
        }
    }

    /**
     * Nama tampil akun untuk judul notifikasi — SATU helper yang sama
     * dengan dashboard/monitor (R4): [AccountStore.displayName]
     * dengan nama terdeteksi dari sesi. Map hardcode slot→nama lama
     * ("acc_dhy" → "Dhy" dst.) DIHAPUS — map itu menebak identitas
     * dari suffix kursi, padahal kursi tetap dan penghuninya
     * bergeser (Myong→acc_dhy, dst.). Bila belum ada nama apa pun,
     * tampilkan label kursi netral ("Slot N"), bukan suffix mentah.
     */
    private fun displayNameFor(slotId: String): String {
        val store = AccountStore(appContext)
        val info = try {
            DashboardStore.getAccountInfo(appContext, slotId)
        } catch (e: Exception) {
            null
        }
        val name = store.displayName(
            slotId,
            detectedName = info?.detectedName,
            sessionExpired = info?.sessionExpired ?: false,
        )
        return if (name == AccountStore.DETECTING_LABEL) {
            AccountRegistry.slotLabel(slotId)
        } else {
            name
        }
    }
}
