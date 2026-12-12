package com.masdien.musehub.core.store

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.masdien.musehub.core.SessionProbe
import org.json.JSONArray
import org.json.JSONObject
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * Store lintas proses — pola audit §6 + §2.7 + §7.3.
 *
 * Aturan mengikat (pelajaran termahal v0.29–v0.35):
 * 1. JANGAN andalkan cache SharedPreferences lintas proses. State ditulis
 *    ke file JSON kecil per slot di filesDir/dashboard/ (atomik tmp+rename
 *    via [AtomicJsonStore]) dan dibaca segar dari disk tiap kali; prefs
 *    hanya fallback; yang lebih baru (checkedAt / updatedAt) yang menang.
 * 2. Broadcast HARUS membawa nilai baru sebagai extras — jangan broadcast
 *    "ada yang berubah, baca ulang" (penerima akan membaca cache basi).
 * 3. filesDir dipakai bersama semua proses (UID sama).
 * 4. JANGAN pakai MODE_MULTI_PROCESS (deprecated, tidak bisa diandalkan).
 *
 * Slot di sini = slotId akun, mis. "acc_dhy" (lihat AccountRegistry).
 */
object DashboardStore {

    /** Action broadcast perubahan dashboard. Daftar dengan RECEIVER_NOT_EXPORTED. */
    const val ACTION_DASHBOARD_CHANGED = "com.masdien.musehub.DASHBOARD_CHANGED"

    /** Extra: jenis perubahan — "token" / "acct" / "stat" / "session". */
    const val EXTRA_KIND = "kind"
    const val KIND_TOKEN = "token"
    const val KIND_ACCT = "acct"
    const val KIND_STAT = "stat"
    /** Perubahan set sesi terbuka (buka/tutup tab) — v1.0.5. */
    const val KIND_SESSION = "session"

    const val EXTRA_SLOT_ID = "slotId"
    const val EXTRA_REMAINING_PCT = "remainingPct"
    const val EXTRA_RESET_TEXT = "resetText"
    const val EXTRA_EXTRA_TEXT = "extraText"
    const val EXTRA_PLAN_NAME = "planName"
    const val EXTRA_DETECTED_NAME = "detectedName"
    /** Email terdeteksi dari sesi live (v1.0.35, bug 6). */
    const val EXTRA_DETECTED_EMAIL = "detectedEmail"
    const val EXTRA_SESSION_EXPIRED = "sessionExpired"
    const val EXTRA_UNREAD = "unread"
    const val EXTRA_REPLIES_TODAY = "repliesToday"

    private const val PREFS = "muse_dashboard"
    private const val DIR = "dashboard"

    // ------------------------------------------------------------------
    // Token
    // ------------------------------------------------------------------

    /**
     * Info token satu akun. remainingPct = -1 berarti belum pernah terbaca
     * — JANGAN tampilkan angka palsu (audit §2.7).
     */
    data class TokenInfo(
        val remainingPct: Int = -1,
        val resetText: String = "",
        val extraText: String = "",
        val checkedAt: Long = 0L,
        val planName: String = "",
        /** Diagnostik jalur in-page terakhir (v1.0.30) — teks ringkas
         *  nama action + tahap + alasan, tanpa nilai sensitif.
         *  v1.0.32: jejak lengkap cek terakhir (in-page + POST + DOM). */
        val diagnostic: String = "",
        /** Jalur yang berhasil membaca nilai ini (v1.0.32): 'in-page'
         *  / 'post' / 'dom'; "" = tidak diketahui (data lama). */
        val origin: String = "",
    )

    private fun tokenFile(context: Context, slotId: String) =
        AtomicJsonStore.file(context, DIR, "token_$slotId.json")

    private fun tokenToJson(t: TokenInfo): String = JSONObject().apply {
        put("remainingPct", t.remainingPct)
        put("resetText", t.resetText)
        put("extraText", t.extraText)
        put("checkedAt", t.checkedAt)
        put("planName", t.planName)
        put("diagnostic", t.diagnostic)
        put("origin", t.origin)
    }.toString()

    private fun tokenFromJson(s: String): TokenInfo? = try {
        val j = JSONObject(s)
        TokenInfo(
            remainingPct = j.optInt("remainingPct", -1),
            resetText = j.optString("resetText", ""),
            extraText = j.optString("extraText", ""),
            checkedAt = j.optLong("checkedAt", 0L),
            planName = j.optString("planName", ""),
            diagnostic = j.optString("diagnostic", ""),
            origin = j.optString("origin", ""),
        )
    } catch (e: Exception) {
        null
    }

    /** Format pipe lama (prefs) — "remainingPct|resetText|extraText|checkedAt|planName|diagnostic|origin". */
    private fun tokenToPipe(t: TokenInfo): String =
        listOf(
            t.remainingPct.toString(),
            t.resetText.replace("|", "/"),
            t.extraText.replace("|", "/"),
            t.checkedAt.toString(),
            t.planName.replace("|", "/"),
            t.diagnostic.replace("|", "/"),
            t.origin.replace("|", "/"),
        ).joinToString("|")

    private fun tokenFromPipe(s: String): TokenInfo? = try {
        val p = s.split("|")
        if (p.size < 4) null else TokenInfo(
            remainingPct = p[0].toIntOrNull() ?: -1,
            resetText = p[1],
            extraText = p[2],
            checkedAt = p[3].toLongOrNull() ?: 0L,
            planName = if (p.size > 4) p[4] else "",
            diagnostic = if (p.size > 5) p[5] else "",
            origin = if (p.size > 6) p[6] else "",
        )
    } catch (e: Exception) {
        null
    }

    /**
     * Simpan token: tulis ke file JSON (atomik) + prefs fallback.
     * Mengirim broadcast dengan nilai baru sebagai extras.
     */
    fun saveToken(context: Context, slotId: String, info: TokenInfo) {
        AtomicJsonStore.writeAtomic(tokenFile(context, slotId), tokenToJson(info))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("token_$slotId", tokenToPipe(info))
            .commit()
        val intent = Intent(ACTION_DASHBOARD_CHANGED).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_KIND, KIND_TOKEN)
            putExtra(EXTRA_SLOT_ID, slotId)
            putExtra(EXTRA_REMAINING_PCT, info.remainingPct)
            putExtra(EXTRA_RESET_TEXT, info.resetText)
            putExtra(EXTRA_EXTRA_TEXT, info.extraText)
            putExtra(EXTRA_PLAN_NAME, info.planName)
        }
        context.sendBroadcast(intent)
    }

    /** Baca token segar dari disk tiap kali; prefs hanya fallback; yang lebih baru menang. */
    fun getToken(context: Context, slotId: String): TokenInfo {
        val fromJson = AtomicJsonStore.read(tokenFile(context, slotId))?.let(::tokenFromJson)
        val fromPrefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("token_$slotId", null)?.let(::tokenFromPipe)
        return when {
            fromJson != null && fromPrefs != null ->
                if (fromJson.checkedAt >= fromPrefs.checkedAt) fromJson else fromPrefs
            fromJson != null -> fromJson
            fromPrefs != null -> fromPrefs
            else -> TokenInfo()
        }
    }

    // ------------------------------------------------------------------
    // Info akun (nama terdeteksi + status sesi)
    // ------------------------------------------------------------------

    data class AccountInfo(
        val detectedName: String = "",
        val vmState: String = "",
        val vmName: String = "",
        val sessionExpired: Boolean = false,
        val updatedAt: Long = 0L,
        /**
         * Email terdeteksi dari SESI LIVE (v1.0.35, bug 6) — dari
         * respons `/api/session` atau halaman /settings. Menang atas
         * email tersimpan [AccountStore] (yang diketik manual saat
         * tambah akun dan tidak pernah diverifikasi) saat ditampilkan
         * di kartu. "" = belum terdeteksi (jujur kosong, bukan email
         * lama yang dipaksakan).
         */
        val detectedEmail: String = "",
    )

    private fun acctFile(context: Context, slotId: String) =
        AtomicJsonStore.file(context, DIR, "acct_$slotId.json")

    private fun acctToJson(a: AccountInfo): String = JSONObject().apply {
        put("detectedName", a.detectedName)
        put("vmState", a.vmState)
        put("vmName", a.vmName)
        put("sessionExpired", a.sessionExpired)
        put("updatedAt", a.updatedAt)
        put("detectedEmail", a.detectedEmail)
    }.toString()

    private fun acctFromJson(s: String): AccountInfo? = try {
        val j = JSONObject(s)
        AccountInfo(
            detectedName = j.optString("detectedName", ""),
            vmState = j.optString("vmState", ""),
            vmName = j.optString("vmName", ""),
            sessionExpired = j.optBoolean("sessionExpired", false),
            updatedAt = j.optLong("updatedAt", 0L),
            detectedEmail = j.optString("detectedEmail", ""),
        )
    } catch (e: Exception) {
        null
    }

    fun saveAccountInfo(context: Context, slotId: String, info: AccountInfo) {
        AtomicJsonStore.writeAtomic(acctFile(context, slotId), acctToJson(info))
        val intent = Intent(ACTION_DASHBOARD_CHANGED).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_KIND, KIND_ACCT)
            putExtra(EXTRA_SLOT_ID, slotId)
            putExtra(EXTRA_DETECTED_NAME, info.detectedName)
            putExtra(EXTRA_DETECTED_EMAIL, info.detectedEmail)
            putExtra(EXTRA_SESSION_EXPIRED, info.sessionExpired)
        }
        context.sendBroadcast(intent)
    }

    fun getAccountInfo(context: Context, slotId: String): AccountInfo =
        AtomicJsonStore.read(acctFile(context, slotId))?.let(::acctFromJson) ?: AccountInfo()

    /**
     * Set nama terdeteksi; tulis hanya kalau berubah. Return true kalau
     * berubah (pemanggil memakai ini untuk memutuskan broadcast — tapi
     * saveAccountInfo sudah broadcast sendiri, jadi return ini hanya
     * untuk log/keputusan UI).
     */
    fun setDetectedName(context: Context, slotId: String, name: String): Boolean {
        val cur = getAccountInfo(context, slotId)
        if (cur.detectedName == name) return false
        saveAccountInfo(context, slotId, cur.copy(detectedName = name, updatedAt = System.currentTimeMillis()))
        return true
    }

    /**
     * Set email terdeteksi dari sesi live (v1.0.35, bug 6); tulis
     * hanya kalau berubah. "" = bersihkan (mis. sesi kedaluwarsa —
     * email dari sesi lama tidak boleh nyangkut).
     */
    fun setDetectedEmail(context: Context, slotId: String, email: String): Boolean {
        val cur = getAccountInfo(context, slotId)
        if (cur.detectedEmail == email) return false
        saveAccountInfo(context, slotId, cur.copy(detectedEmail = email, updatedAt = System.currentTimeMillis()))
        return true
    }

    /** Set status sesi (401 = kedaluwarsa); tulis hanya kalau berubah. */
    fun setSessionStatus(
        context: Context,
        slotId: String,
        vmState: String,
        vmName: String,
        expired: Boolean,
    ): Boolean {
        val cur = getAccountInfo(context, slotId)
        if (cur.vmState == vmState && cur.vmName == vmName && cur.sessionExpired == expired) return false
        saveAccountInfo(
            context, slotId,
            cur.copy(vmState = vmState, vmName = vmName, sessionExpired = expired, updatedAt = System.currentTimeMillis()),
        )
        return true
    }

    // ------------------------------------------------------------------
    // Statistik per akun
    // ------------------------------------------------------------------

    data class Stats(
        val unread: Int = 0,
        val repliesToday: Int = 0,
        val date: String = today(),
        val lastOpenedAt: Long = 0L,
        val muted: Boolean = false,
        val loggedIn: Boolean = true,
        val colorIndex: Int = -1,
        val openCount: Int = 0,
        val totalSessionSeconds: Long = 0L,
        /** Cuplikan balasan terakhir (max 140 karakter) — pusat notifikasi v1.0.5. */
        val lastReplySnippet: String = "",
        /** Kapan balasan terakhir selesai (epoch ms, 0 = belum ada). */
        val lastReplyAt: Long = 0L,
    )

    private fun statFile(context: Context, slotId: String) =
        AtomicJsonStore.file(context, DIR, "stat_$slotId.json")

    private fun statToJson(s: Stats): String = JSONObject().apply {
        put("unread", s.unread)
        put("repliesToday", s.repliesToday)
        put("date", s.date)
        put("lastOpenedAt", s.lastOpenedAt)
        put("muted", s.muted)
        put("loggedIn", s.loggedIn)
        put("colorIndex", s.colorIndex)
        put("openCount", s.openCount)
        put("totalSessionSeconds", s.totalSessionSeconds)
        put("lastReplySnippet", s.lastReplySnippet)
        put("lastReplyAt", s.lastReplyAt)
    }.toString()

    private fun statFromJson(s: String): Stats? = try {
        val j = JSONObject(s)
        Stats(
            unread = j.optInt("unread", 0),
            repliesToday = j.optInt("repliesToday", 0),
            date = j.optString("date", today()),
            lastOpenedAt = j.optLong("lastOpenedAt", 0L),
            muted = j.optBoolean("muted", false),
            loggedIn = j.optBoolean("loggedIn", true),
            colorIndex = j.optInt("colorIndex", -1),
            openCount = j.optInt("openCount", 0),
            totalSessionSeconds = j.optLong("totalSessionSeconds", 0L),
            lastReplySnippet = j.optString("lastReplySnippet", ""),
            lastReplyAt = j.optLong("lastReplyAt", 0L),
        )
    } catch (e: Exception) {
        null
    }

    fun getStats(context: Context, slotId: String): Stats {
        val s = AtomicJsonStore.read(statFile(context, slotId))?.let(::statFromJson) ?: Stats()
        // Rollover tanggal: repliesToday dihitung per tanggal.
        return if (s.date != today()) s.copy(repliesToday = 0, date = today()) else s
    }

    fun saveStats(context: Context, slotId: String, stats: Stats) {
        AtomicJsonStore.writeAtomic(statFile(context, slotId), statToJson(stats))
        val intent = Intent(ACTION_DASHBOARD_CHANGED).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_KIND, KIND_STAT)
            putExtra(EXTRA_SLOT_ID, slotId)
            putExtra(EXTRA_UNREAD, stats.unread)
            putExtra(EXTRA_REPLIES_TODAY, stats.repliesToday)
        }
        context.sendBroadcast(intent)
    }

    /** Catat satu balasan selesai; unread naik hanya bila markUnread.
     *  [snippet] (bila tidak kosong) disimpan sebagai cuplikan terakhir
     *  untuk pusat notifikasi (v1.0.5). */
    fun recordReply(context: Context, slotId: String, markUnread: Boolean, snippet: String = "") {
        val s = getStats(context, slotId)
        saveStats(
            context, slotId,
            s.copy(
                repliesToday = s.repliesToday + 1,
                unread = if (markUnread) s.unread + 1 else s.unread,
                lastReplySnippet = snippet.take(140).ifBlank { s.lastReplySnippet },
                lastReplyAt = if (snippet.isNotBlank()) System.currentTimeMillis() else s.lastReplyAt,
            ),
        )
    }

    /**
     * Akun dibuka: unread = 0, lastOpenedAt = sekarang, openCount naik
     * hanya bila pembukaan sebelumnya sudah > 60 detik lalu (supaya
     * rotasi layar tidak menggelembungkan hitungan).
     */
    fun markOpened(context: Context, slotId: String) {
        val s = getStats(context, slotId)
        val now = System.currentTimeMillis()
        val bump = if (now - s.lastOpenedAt > 60_000) 1 else 0
        saveStats(context, slotId, s.copy(unread = 0, lastOpenedAt = now, openCount = s.openCount + bump))
    }

    /** Akumulasi durasi sesi (dipanggil di onPause activity akun). */
    fun addSessionSeconds(context: Context, slotId: String, seconds: Long) {
        val s = getStats(context, slotId)
        saveStats(context, slotId, s.copy(totalSessionSeconds = s.totalSessionSeconds + seconds))
    }

    fun setLoggedIn(context: Context, slotId: String, loggedIn: Boolean) {
        val s = getStats(context, slotId)
        if (s.loggedIn != loggedIn) saveStats(context, slotId, s.copy(loggedIn = loggedIn))
    }

    fun setMuted(context: Context, slotId: String, muted: Boolean) {
        val s = getStats(context, slotId)
        if (s.muted != muted) saveStats(context, slotId, s.copy(muted = muted))
    }

    fun clearUnread(context: Context, slotId: String) {
        val s = getStats(context, slotId)
        if (s.unread != 0) saveStats(context, slotId, s.copy(unread = 0))
    }

    fun setColorIndex(context: Context, slotId: String, colorIndex: Int) {
        val s = getStats(context, slotId)
        if (s.colorIndex != colorIndex) saveStats(context, slotId, s.copy(colorIndex = colorIndex))
    }

    /** Hapus semua state satu slot (saat akun dihapus). */
    fun clearSlot(context: Context, slotId: String) {
        AtomicJsonStore.delete(tokenFile(context, slotId))
        AtomicJsonStore.delete(acctFile(context, slotId))
        AtomicJsonStore.delete(statFile(context, slotId))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("token_$slotId")
            .commit()
        // v1.0.6: hapus catatan last-active slot ini.
        try {
            val map = getLastActiveMap(context).toMutableMap()
            if (map.remove(slotId) != null) {
                val obj = JSONObject()
                map.forEach { (k, v) -> obj.put(k, v) }
                AtomicJsonStore.writeAtomic(lastActiveFile(context), obj.toString())
            }
        } catch (e: Exception) { /* abaikan */ }
        markSessionClosed(context, slotId)
    }

    // ------------------------------------------------------------------
    // Sesi terbuka (tab yang tampil di bar tab) — v1.0.5
    // ------------------------------------------------------------------

    private fun openSessionsFile(context: Context) =
        AtomicJsonStore.file(context, DIR, "open_sessions.json")

    private fun broadcastSessionChanged(context: Context) {
        val intent = Intent(ACTION_DASHBOARD_CHANGED).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_KIND, KIND_SESSION)
        }
        context.sendBroadcast(intent)
    }

    /**
     * Baca set sesi terbuka MENTAH dari file — tanpa filter apa pun.
     * Satu-satunya sumber kebenaran untuk daftar tab dan untuk semua
     * jalur tulis (baca-modifikasi-tulis harus memakai ini, bukan
     * [getOpenSessions] versi lama yang terfilter warm).
     */
    fun getOpenSessionsRaw(context: Context): Set<String> = try {
        val raw = AtomicJsonStore.read(openSessionsFile(context)) ?: return emptySet()
        val arr = JSONArray(raw)
        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.toSet()
    } catch (e: Exception) {
        emptySet()
    }

    /**
     * Sesi yang sedang terbuka = sesi yang dibuka secara eksplisit dan
     * belum ditutup (tombol × / auto-sleep / hapus akun). v1.0.6:
     * TIDAK LAGI disaring proses warm — itulah bug tab hilang v1.0.5:
     * proses :acc_* di background yang dimatikan Android karena
     * tekanan memori (atau tidak masuk snapshot runningAppProcesses)
     * ikut terfilter, padahal sesinya masih sah (activity di back
     * stack, cookie utuh). Ketuk tab yang prosesnya sudah mati membuat
     * ulang sesinya (startActivity REORDER_TO_FRONT → instance baru).
     * Cek warm hanya untuk diagnostik / Monitor ([getWarmOpenSessions]).
     */
    fun getOpenSessions(context: Context): Set<String> = getOpenSessionsRaw(context)

    /** Sesi terbuka yang prosesnya masih warm di RAM — diagnostik / Monitor saja. */
    fun getWarmOpenSessions(context: Context): Set<String> {
        val tracked = getOpenSessionsRaw(context)
        if (tracked.isEmpty()) return tracked
        val warm = try {
            SessionProbe.warmSlotIds(context)
        } catch (e: Exception) {
            emptyList()
        }
        return tracked.intersect(warm.toSet())
    }

    /**
     * Kunci tulis lintas proses (best-effort): satu file lock di
     * sebelah file store. Dua proses yang menandai buka/tutup hampir
     * bersamaan tidak boleh saling menimpa (lost-update). Timeout
     * singkat (maks ~150 ms) — fungsi ini kadang dipanggil di thread
     * utama (onCreate/onDestroy activity akun); bila kunci tidak dapat
     * diraih, tulis tetap jalan tanpa kunci (fallback) dan verifikasi
     * baca-ulang di [updateOpenSessions] yang memutuskan perlu retry.
     */
    private fun <T> withStoreLock(context: Context, lockName: String, block: () -> T): T {
        val lockFile = AtomicJsonStore.file(context, DIR, lockName)
        var raf: RandomAccessFile? = null
        var channel: FileChannel? = null
        var lock: FileLock? = null
        try {
            raf = RandomAccessFile(lockFile, "rw")
            channel = raf.channel
            val deadline = SystemClock.uptimeMillis() + 150
            while (lock == null && SystemClock.uptimeMillis() < deadline) {
                lock = try {
                    channel?.tryLock()
                } catch (e: OverlappingFileLockException) {
                    null
                } catch (e: Exception) {
                    null
                }
                if (lock == null) {
                    try {
                        Thread.sleep(10)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            }
            return block()
        } catch (e: Exception) {
            return block()
        } finally {
            try {
                lock?.release()
            } catch (e: Exception) { /* abaikan */ }
            try {
                channel?.close()
            } catch (e: Exception) { /* abaikan */ }
            try {
                raf?.close()
            } catch (e: Exception) { /* abaikan */ }
        }
    }

    /**
     * Tulis set sesi terbuka dengan kunci lintas proses + verifikasi
     * baca-ulang (retry maks 3x). Bila proses lain menimpa di antara
     * baca dan tulis, verifikasi gagal dan penulisan diulang dari baca
     * segar — menutup celah lost-update. Return true bila set akhir
     * sudah sesuai harapan (slot ada/tidak ada sesuai [open]).
     */
    private fun updateOpenSessions(context: Context, slotId: String, open: Boolean): Boolean {
        repeat(3) {
            val ok = withStoreLock(context, "open_sessions.lock") {
                val cur = getOpenSessionsRaw(context)
                val next = if (open) cur + slotId else cur - slotId
                if (next == cur) return@withStoreLock true // Sudah sesuai, tanpa tulis.
                writeOpenSessions(context, next)
                // Verifikasi baca-ulang (di dalam kunci bila dapat).
                val check = getOpenSessionsRaw(context)
                (slotId in check) == open
            }
            if (ok) return true
        }
        return false
    }

    /** Tandai sesi terbuka; broadcast hanya bila set berubah. */
    fun markSessionOpen(context: Context, slotId: String) {
        if (getOpenSessionsRaw(context).contains(slotId)) return
        if (updateOpenSessions(context, slotId, true)) broadcastSessionChanged(context)
    }

    /** Cabut tanda sesi terbuka; broadcast hanya bila set berubah. */
    fun markSessionClosed(context: Context, slotId: String) {
        if (!getOpenSessionsRaw(context).contains(slotId)) return
        if (updateOpenSessions(context, slotId, false)) broadcastSessionChanged(context)
    }

    private fun writeOpenSessions(context: Context, sessions: Set<String>) {
        val arr = JSONArray()
        sessions.sorted().forEach { arr.put(it) }
        AtomicJsonStore.writeAtomic(openSessionsFile(context), arr.toString())
    }

    // ------------------------------------------------------------------
    // Auto-sleep sesi nganggur (v1.0.6)
    // ------------------------------------------------------------------

    private const val KEY_AUTO_SLEEP_MINUTES = "auto_sleep_minutes"

    /** Ambang idle auto-sleep (menit). 0 = mati. Default 30 menit. */
    fun getAutoSleepMinutes(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_AUTO_SLEEP_MINUTES, 30)

    fun setAutoSleepMinutes(context: Context, minutes: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_AUTO_SLEEP_MINUTES, minutes.coerceIn(0, 24 * 60)).apply()
    }

    private fun lastActiveFile(context: Context) =
        AtomicJsonStore.file(context, DIR, "last_active.json")

    /**
     * Catat kapan sesi ini terakhir aktif (foreground). Dipanggil di
     * onResume/onPause ChatActivity. Tulis di dalam kunci lintas proses
     * supaya dua proses yang mencatat bersamaan tidak saling menimpa.
     */
    fun recordLastActive(context: Context, slotId: String) {
        try {
            withStoreLock(context, "last_active.lock") {
                val now = System.currentTimeMillis()
                val map = getLastActiveMap(context).toMutableMap()
                map[slotId] = now
                val obj = JSONObject()
                map.forEach { (k, v) -> obj.put(k, v) }
                AtomicJsonStore.writeAtomic(lastActiveFile(context), obj.toString())
            }
        } catch (e: Exception) {
            // Abaikan — auto-sleep best-effort, jangan ganggu aplikasi.
        }
    }

    /** Epoch ms terakhir aktif; 0 = belum pernah tercatat (jangan tidurkan). */
    fun getLastActive(context: Context, slotId: String): Long =
        getLastActiveMap(context)[slotId] ?: 0L

    fun getLastActiveMap(context: Context): Map<String, Long> = try {
        val raw = AtomicJsonStore.read(lastActiveFile(context)) ?: return emptyMap()
        val obj = JSONObject(raw)
        val out = mutableMapOf<String, Long>()
        obj.keys().forEach { k -> out[k] = obj.optLong(k, 0L) }
        out
    } catch (e: Exception) {
        emptyMap()
    }

    private fun today(): String =
        LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
}
