package com.masdien.musehub.core

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.webkit.WebView
import java.io.File

/**
 * Probe keadaan sesi nyata — sesuai audit §4.4.
 *
 * Semua fungsi di sini best-effort dan tidak pernah melempar:
 * probe yang gagal mengembalikan nilai "tidak tahu" (list kosong /
 * false / null), bukan crash.
 */
object SessionProbe {

    /** Action broadcast penutup sesi hangat (audit §4.4). */
    const val ACTION_CLOSE_SESSION = "com.masdien.musehub.CLOSE_SESSION"

    /** Extra: id slot yang diminta ditutup. */
    const val EXTRA_SLOT_ID = "slot_id"

    /** Extra: true = tutup SEMUA sesi hangat. */
    const val EXTRA_CLOSE_ALL = "close_all"

    /**
     * Id slot akun yang prosesnya sedang "hangat" di RAM.
     * `ActivityManager.getRunningAppProcesses()` — proses milik aplikasi
     * sendiri selalu terlihat di sini. Kalau Android sudah mematikan
     * prosesnya, akun itu tidak lagi warm.
     */
    fun warmSlotIds(context: Context): List<String> {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            (am.runningAppProcesses ?: emptyList())
                .mapNotNull { it.processName?.substringAfter(":", "") }
                .filter { it.startsWith("acc_") }
                .distinct()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Apakah ada cookie muse.ai tersimpan untuk slot ini.
     * Buka file `app_webview_<slotId>/Default/Cookies` (SQLite)
     * READ-ONLY lalu hitung
     * `SELECT COUNT(*) FROM cookies WHERE host_key LIKE '%muse.ai%'`.
     * Kalau query gagal (mis. DB dikunci proses akun yang hidup) →
     * fallback: file ada dan tidak kosong = cookie tersimpan.
     * Membuka read-only tidak mengubah apa pun dan tidak mengganggu
     * proses akun.
     */
    fun hasCookies(context: Context, slotId: String): Boolean {
        val cookiesFile = File(
            context.applicationInfo.dataDir,
            "app_webview_$slotId/Default/Cookies",
        )
        if (!cookiesFile.exists() || cookiesFile.length() == 0L) return false
        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openDatabase(
                cookiesFile.path,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
            val cursor = db.rawQuery(
                "SELECT COUNT(*) FROM cookies WHERE host_key LIKE '%muse.ai%'",
                null,
            )
            cursor.use {
                it.moveToFirst() && it.getLong(0) > 0
            }
        } catch (e: Exception) {
            // DB terkunci / rusak / tabel tidak ada → fallback file.
            cookiesFile.exists() && cookiesFile.length() > 0
        } finally {
            try { db?.close() } catch (e: Exception) { /* abaikan */ }
        }
    }

    /** Minta activity akun [slotId] menutup sesinya (broadcast). */
    fun requestCloseSession(context: Context, slotId: String) {
        val intent = Intent(ACTION_CLOSE_SESSION).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_SLOT_ID, slotId)
        }
        context.sendBroadcast(intent)
    }

    /** Minta SEMUA activity akun menutup sesinya (broadcast). */
    fun requestCloseAllSessions(context: Context) {
        val intent = Intent(ACTION_CLOSE_SESSION).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_CLOSE_ALL, true)
        }
        context.sendBroadcast(intent)
    }

    /** Versi engine WebView terpasang, atau null bila tidak diketahui. */
    fun webViewVersion(context: Context): String? {
        return try {
            WebView.getCurrentWebViewPackage()?.versionName
        } catch (e: Exception) {
            null
        }
    }
}
