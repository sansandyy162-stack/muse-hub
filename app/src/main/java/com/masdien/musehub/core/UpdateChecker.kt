package com.masdien.musehub.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.masdien.musehub.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import com.masdien.musehub.core.proxy.ProxyRuntime

/**
 * Cek update otomatis — dipanen dari Circle-Muse (audit-harvest.md §7.6).
 *
 * Membandingkan [BuildConfig.VERSION_NAME] dengan release terbaru
 * GitHub lewat API publik (tanpa auth):
 * `GET https://api.github.com/repos/<owner>/<repo>/releases/latest`,
 * [HttpURLConnection] + `org.json` (bawaan Android, tanpa dependensi
 * baru), timeout 8 dtk.
 *
 * API_URL di bawah ini menunjuk repo GitHub Muse Hub:
 * ```
 * https://api.github.com/repos/sansandyy162-stack/muse-hub/releases/latest
 * ```
 * JANGAN arahkan ke repo Circle-Muse — itu temuan audit §7.6
 * (kode sumber lama menunjuk `sansandyy162-stack/Circle-Muse` dan
 * wajib diganti saat menyalin).
 *
 * Perilaku lain (audit §7.6):
 * - Ambil `tag_name` + URL asset `.apk` pertama (`browser_download_url`);
 *   kalau tidak ada asset APK → pakai `html_url`.
 * - Perbandingan versi per segmen angka (`"0.9" < "0.10"`), normalisasi
 *   buang prefix `v` dan suffix `-debug` (juga `-tahap1` dan semacamnya).
 * - Cache: hasil cek terakhir di prefs `"muse_update_check"`; cek
 *   otomatis max 1x/24 jam, cek manual (`force = true`) selalu
 *   memaksa jaringan; offline / error API = [UpdateCheckResult.CheckFailed]
 *   (v1.0.17 — dulu gagal diam-diam sebagai null, yang membuat Setting
 *   menampilkan "sudah terbaru" saat cek gagal; pelajaran bug repo privat).
 * - Dijalankan di thread background — tidak pernah memblokir start
 *   aplikasi. Callback selalu dipanggil di main thread.
 */
object UpdateChecker {

    /** Repo GitHub Muse Hub — jangan pakai Circle-Muse (temuan audit §7.6). */
    const val API_URL = "https://api.github.com/repos/sansandyy162-stack/muse-hub/releases/latest"

    private const val PREFS = "muse_update_check"
    private const val KEY_LAST_CHECKED_AT = "lastCheckedAt"
    private const val KEY_LAST_VERSION = "lastVersion"
    private const val KEY_LAST_DOWNLOAD_URL = "lastDownloadUrl"

    /**
     * Toggle notifikasi update APK (v1.0.13, di Setting).
     * Default nyala. Saat mati, [checkForUpdate] tidak menyentuh
     * jaringan dan selalu mengembalikan null — tidak ada update
     * yang bisa ditampilkan sebagai notifikasi.
     */
    private const val KEY_UPDATE_NOTIFICATIONS_ENABLED = "updateNotificationsEnabled"

    /** True bila pemberitahuan update APK diizinkan (default true). */
    fun isUpdateNotificationsEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_UPDATE_NOTIFICATIONS_ENABLED, true)

    fun setUpdateNotificationsEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_UPDATE_NOTIFICATIONS_ENABLED, enabled).apply()
    }

    /** Cek otomatis max 1x/24 jam (audit §7.6). */
    const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 8_000

    // Lazy: Handler butuh Looper Android — jangan dibuat saat objek
    // diinisialisasi, supaya fungsi murni (mis. compareVersions)
    // tetap bisa dipakai dari unit test JVM.
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** Release terbaru yang lebih baru dari versi terpasang. */
    data class UpdateInfo(
        /** Versi release (tag tanpa prefix `v`), mis. `"0.37"`. */
        val version: String,
        /** URL download: asset `.apk` pertama, atau `html_url` release. */
        val downloadUrl: String,
    )

    /**
     * Bandingkan dua string versi per segmen angka.
     * @return negatif bila [a] < [b], 0 bila sama, positif bila [a] > [b].
     * Normalisasi: buang prefix `v`, buang suffix `-...` (mis. `-debug`,
     * `-tahap1`) dan metadata `+...`; segmen non-angka diabaikan.
     */
    fun compareVersions(a: String, b: String): Int {
        fun normalize(v: String): List<Int> {
            var s = v.trim().removePrefix("v").removePrefix("V")
            val dash = s.indexOf('-')
            if (dash >= 0) s = s.substring(0, dash)
            val plus = s.indexOf('+')
            if (plus >= 0) s = s.substring(0, plus)
            if (s.isEmpty()) return emptyList()
            return s.split('.').map { seg -> seg.filter { it.isDigit() }.toIntOrNull() ?: 0 }
        }
        val x = normalize(a)
        val y = normalize(b)
        val n = maxOf(x.size, y.size)
        for (i in 0 until n) {
            val diff = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (diff != 0) return diff
        }
        return 0
    }

    /** Hasil cek terakhir yang tersimpan di cache (null bila belum pernah berhasil). */
    fun getCachedUpdate(context: Context): UpdateInfo? {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val version = prefs.getString(KEY_LAST_VERSION, null).orEmpty()
        val url = prefs.getString(KEY_LAST_DOWNLOAD_URL, null).orEmpty()
        if (version.isBlank() || url.isBlank()) return null
        return UpdateInfo(version = version, downloadUrl = url)
    }

    /**
     * Hasil cek update yang jujur (v1.0.17) — bedakan "tidak ada
     * update" dari "cek gagal".
     *
     * Pelajaran bug repo privat (6 Des 2026): [checkForUpdate] lama
     * mengembalikan null untuk kedua kasus itu, dan Setting
     * menerjemahkan null sebagai "Sudah memakai versi terbaru" —
     * padahal ceknya gagal (API 404 karena repo privat). Sejak
     * v1.0.17 pemanggil memakai [UpdateCheckResult] supaya kegagalan
     * ditampilkan sebagai kegagalan, bukan sebagai "sudah terbaru".
     */
    sealed interface UpdateCheckResult {
        /** Ada release yang lebih baru dari versi terpasang. */
        data class UpdateAvailable(val info: UpdateInfo) : UpdateCheckResult

        /** Release terbaru sama / lebih lama dari versi terpasang. */
        object UpToDate : UpdateCheckResult

        /** Cek gagal (offline / error API / timeout) — bukan "sudah terbaru". */
        object CheckFailed : UpdateCheckResult

        /** Toggle notifikasi update dimatikan — cek tidak dijalankan. */
        object Disabled : UpdateCheckResult
    }

    /**
     * Putuskan hasil cek dari temuan jaringan (murni, tanpa Context —
     * bisa di-unit-test). [found] null = fetch gagal.
     */
    fun resolveCheckResult(
        found: UpdateInfo?,
        currentVersion: String,
    ): UpdateCheckResult {
        if (found == null) return UpdateCheckResult.CheckFailed
        return if (compareVersions(found.version, currentVersion) > 0) {
            UpdateCheckResult.UpdateAvailable(found)
        } else {
            UpdateCheckResult.UpToDate
        }
    }

    /**
     * Versi update yang sudah ditolak user lewat dialog otomatis
     * (v1.0.17) — supaya dialog tidak nagih tiap buka aplikasi.
     * Cek manual di Setting mengabaikan penanda ini.
     */
    private const val KEY_DISMISSED_VERSION = "dismissedVersion"

    /** Versi yang terakhir ditolak di dialog otomatis (null bila belum pernah). */
    fun getDismissedVersion(context: Context): String? =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DISMISSED_VERSION, null)

    /** Catat versi yang ditolak di dialog otomatis. */
    fun setDismissedVersion(context: Context, version: String) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_DISMISSED_VERSION, version).apply()
    }

    /**
     * Cek update (lama) — dipertahankan untuk kompatibilitas:
     * [callback] dipanggil dengan [UpdateInfo] bila ada release yang
     * lebih baru, atau null bila tidak ada update / cek gagal /
     * toggle mati. Pemanggil baru sebaiknya memakai
     * [checkForUpdateDetailed] yang membedakan ketiganya.
     */
    fun checkForUpdate(
        context: Context,
        force: Boolean = false,
        callback: (UpdateInfo?) -> Unit,
    ) {
        checkForUpdateDetailed(context, force) { result ->
            callback(
                if (result is UpdateCheckResult.UpdateAvailable) result.info else null,
            )
        }
    }

    /**
     * Cek update rinci (v1.0.17). [callback] dipanggil di main thread
     * dengan [UpdateCheckResult]:
     *
     * v1.0.13: bila toggle notifikasi update dimatikan di Setting,
     * callback langsung dipanggil dengan [UpdateCheckResult.Disabled]
     * tanpa menyentuh jaringan.
     *
     * Bila [force] false dan cek terakhir masih dalam 24 jam, jaringan
     * tidak disentuh dan hasil cache dipakai. Bila [force] true, jaringan
     * selalu dipakai. Kegagalan jaringan tidak dicache (cek berikutnya
     * boleh mencoba lagi).
     */
    fun checkForUpdateDetailed(
        context: Context,
        force: Boolean = false,
        callback: (UpdateCheckResult) -> Unit,
    ) {
        val appContext = context.applicationContext
        if (!isUpdateNotificationsEnabled(appContext)) {
            postResultDetailed(callback, UpdateCheckResult.Disabled)
            return
        }
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!force) {
            val lastCheckedAt = prefs.getLong(KEY_LAST_CHECKED_AT, 0L)
            if (lastCheckedAt > 0L &&
                System.currentTimeMillis() - lastCheckedAt < CHECK_INTERVAL_MS
            ) {
                val cached = getCachedUpdate(appContext)
                val result = resolveCheckResult(cached, BuildConfig.VERSION_NAME)
                postResultDetailed(callback, result)
                return
            }
        }
        Thread {
            val found = fetchLatest()
            if (found != null) {
                prefs.edit()
                    .putLong(KEY_LAST_CHECKED_AT, System.currentTimeMillis())
                    .putString(KEY_LAST_VERSION, found.version)
                    .putString(KEY_LAST_DOWNLOAD_URL, found.downloadUrl)
                    .apply()
            }
            val result = resolveCheckResult(found, BuildConfig.VERSION_NAME)
            postResultDetailed(callback, result)
        }.start()
    }

    /** Satu panggilan jaringan ke API GitHub. Null untuk segala kegagalan. */
    private fun fetchLatest(): UpdateInfo? {
        var connection: HttpURLConnection? = null
        return try {
            // v1.0.36: lewat proxy bila aktif — konsisten, tanpa jalur langsung diam-diam.
            connection = ProxyRuntime.openConnection(API_URL).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val rawTag = json.optString("tag_name", "")
            if (rawTag.isBlank()) return null
            val version = rawTag.trim().removePrefix("v").removePrefix("V")
            var downloadUrl = ""
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        downloadUrl = asset.optString("browser_download_url", "")
                        break
                    }
                }
            }
            if (downloadUrl.isBlank()) downloadUrl = json.optString("html_url", "")
            if (downloadUrl.isBlank()) return null
            UpdateInfo(version = version, downloadUrl = downloadUrl)
        } catch (e: Exception) {
            null
        } finally {
            try {
                connection?.disconnect()
            } catch (e: Exception) {
                // Abaikan — koneksi sudah selesai dipakai.
            }
        }
    }

    private fun postResultDetailed(
        callback: (UpdateCheckResult) -> Unit,
        result: UpdateCheckResult,
    ) {
        mainHandler.post { callback(result) }
    }
}
