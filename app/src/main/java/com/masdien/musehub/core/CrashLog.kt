package com.masdien.musehub.core

import android.content.Context
import com.masdien.musehub.core.store.AtomicJsonStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pencatat crash terakhir (v1.0.10 — tindak lanjut crash live saat
 * buat relay, 6 Des 2026 05:40 WIB).
 *
 * MASALAH: penyebab crash v1.0.9 tidak bisa dibuktikan dari kode
 * saja — alur buat room (`previewMembers`/`createRoom`) sudah
 * dibungkus `runCatching` di UI, dan JSON store sudah try/catch.
 * Jalur TANPA guard yang tersisa dan terbukti dari kode: polling
 * `refresh()` di RoomChatScreen (tiap 2 detik, tanpa try/catch —
 * exception apa pun di sana = crash), LaunchedEffect muat akun di
 * CreateRoomScreen, dan `rememberRooms()` di MainActivity. Ketiganya
 * ditutup guard di v1.0.10 — TAPI tanpa jejak, crash berikutnya tetap
 * tidak bisa dipinpoint. Maka modul ini:
 *
 * - Pasang `Thread.UncaughtExceptionHandler` per proses (main +
 *   `:acc_*`): tulis jejak crash ke `filesDir/crash/last-crash.txt`
 *   (tulis atomik, hanya crash TERAKHIR yang disimpan), lalu teruskan
 *   ke handler sebelumnya supaya dialog sistem "terus berhenti"
 *   tetap muncul seperti biasa.
 * - Jejak DIREDAKSI sebelum disimpan: nilai `token=...` /
 *   `cookie=...` / `password=...` / `secret=...` / `auth=...` (di
 *   pesan exception maupun query URL) diganti `[redacted]` — stack
 *   trace tidak boleh membawa secret (lihat [redact]).
 * - Pembaca jejak dipakai RoomListScreen ("Crash terakhir terdeteksi"
 *   + salin + hapus) supaya user bisa mengirim ringkasannya tanpa
 *   adb/logcat.
 *
 * `formatCrash` / `redact` murni JVM (bisa di-unit-test tanpa
 * Android); `install` / `readLastCrash` / `clear` butuh Context.
 * Semua operasi di sini dibungkus try/catch — pencatat crash tidak
 * boleh menjadi penyebab crash baru.
 */
object CrashLog {

    private const val DIR = "crash"
    private const val FILE_NAME = "last-crash.txt"

    /** Batas panjang jejak yang disimpan (karakter). */
    const val MAX_CHARS = 8_000

    /** Pola nilai rahasia `kunci=nilai` di pesan exception / URL. */
    private val SECRET_KV = Regex(
        "(?i)(token|cookie|auth[_-]?token|password|passwd|secret|api[_-]?key)\\s*[:=]\\s*[^\\s,;\"'&]+",
    )

    /** Pola parameter rahasia di query URL (`?token=...&...`). */
    private val SECRET_QUERY = Regex(
        "(?i)([?&](token|auth|key|session)=)[^&\\s\"']+",
    )

    /**
     * Pasang handler crash untuk proses ini (idempotent per proses —
     * pasang dua kali = no-op). Dipanggil dari `MainActivity.onCreate`
     * (proses utama — alur relay) dan `ChatActivity.onCreate`
     * (proses `:acc_*` — dialog crash v1.0.9 tampil di atas WebView,
     * jadi jejak dari proses akun juga harus tertangkap).
     */
    fun install(context: Context) {
        try {
            val appContext = context.applicationContext
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            if (prev is CrashHandler) return
            Thread.setDefaultUncaughtExceptionHandler(CrashHandler(appContext, prev))
        } catch (_: Exception) {
            // Pasang handler tidak boleh mengganggu startup.
        }
    }

    /** Jejak crash terakhir, atau null bila belum pernah ada crash. */
    fun readLastCrash(context: Context): String? = try {
        AtomicJsonStore.read(crashFile(context))?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    /** Hapus jejak crash terakhir (tombol "Hapus" di dialog). */
    fun clear(context: Context) {
        try {
            AtomicJsonStore.delete(crashFile(context))
        } catch (_: Exception) {
            // Abaikan.
        }
    }

    /**
     * Format satu jejak crash (murni JVM): waktu + thread + rantai
     * exception (kelas + pesan) + stack trace, lalu [redact].
     */
    fun formatCrash(e: Throwable, threadName: String, now: Long): String {
        val stamp = try {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(now))
        } catch (_: Exception) {
            now.toString()
        }
        val body = buildString {
            append("Crash $stamp (thread $threadName)\n")
            var cur: Throwable? = e
            var depth = 0
            while (cur != null && depth < 5) {
                append(if (depth == 0) "" else "Caused by: ")
                append(cur.javaClass.name)
                val msg = cur.message
                if (!msg.isNullOrBlank()) append(": ").append(msg)
                append("\n")
                cur = cur.cause
                depth++
            }
            append(e.stackTraceToString())
        }
        return redact(body.take(MAX_CHARS))
    }

    /**
     * Samarkan nilai rahasia di jejak (murni JVM, di-unit-test):
     * `token=...` / `cookie: ...` / `?auth=...` dan sejenisnya menjadi
     * `[redacted]`; nama kelas/metode/file/baris TIDAK disentuh supaya
     * jejak tetap bisa dipinpoint.
     */
    fun redact(text: String): String {
        var out = SECRET_KV.replace(text, "$1=[redacted]")
        out = SECRET_QUERY.replace(out, "$1[redacted]")
        return out
    }

    private fun crashFile(context: Context): File =
        AtomicJsonStore.file(context, DIR, FILE_NAME)

    private class CrashHandler(
        private val appContext: Context,
        private val prev: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            try {
                val report = formatCrash(e, t.name, System.currentTimeMillis())
                AtomicJsonStore.writeAtomic(crashFile(appContext), report)
            } catch (_: Exception) {
                // Menulis jejak tidak boleh menghalangi handler sistem.
            }
            try {
                prev?.uncaughtException(t, e)
            } catch (_: Exception) {
                // Handler sebelumnya gagal — jangan gantung proses.
            }
            if (prev == null) {
                try {
                    android.os.Process.killProcess(android.os.Process.myPid())
                } catch (_: Exception) {
                    // Abaikan.
                }
            }
        }
    }
}
