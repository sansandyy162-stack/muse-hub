package com.masdien.musehub.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.masdien.musehub.core.RealFileRepository.Companion.APK_MIME_TYPE
import com.masdien.musehub.core.proxy.ProxyRuntime
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Hasil unduh APK update (v1.0.17).
 */
sealed interface DownloadResult {
    /** Unduhan selesai — file APK siap di-install. */
    data class Success(val file: File) : DownloadResult

    /** Unduhan gagal — [message] sudah berbahasa Indonesia, tampil di dialog. */
    data class Failed(val message: String) : DownloadResult
}

/**
 * Alur update APK (v1.0.17) — "auto-update" sejauh yang diizinkan
 * Android untuk aplikasi biasa.
 *
 * BATAS JUJUR: install senyap total TIDAK MUNGKIN — PackageInstaller
 * sistem selalu meminta konfirmasi user. Alur yang dibangun:
 * dialog "Versi baru tersedia" → [Update] → unduh APK (progres
 * terlihat) → installer sistem terbuka otomatis → user ketuk
 * "Install" di sana. Itulah yang dimaksud user ("klik cek update
 * muncul pop up install update").
 *
 * Unduh memakai HttpURLConnection langsung ke `filesDir/update/`
 * (bukan DownloadManager): progres + pembatalan terkendali, tanpa
 * receiver/broadcast tambahan, dan file langsung bisa dibuka lewat
 * FileProvider yang sudah ada (`files-path` di `file_paths.xml`
 * mencakup filesDir). URL unduh adalah `browser_download_url` dari
 * `UpdateChecker` — repo kini publik, jadi URL itu bisa diakses
 * tanpa login (sejak 6 Des 2026).
 */
object AppUpdater {

    /** Nama file APK update untuk [version]: "MuseHub-1.0.17.apk". */
    fun apkFileName(version: String): String {
        val safe = version.trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .ifBlank { "latest" }
        return "MuseHub-$safe.apk"
    }

    /**
     * Keputusan tampil dialog otomatis (murni, tanpa Context).
     * Dialog hanya muncul bila versinya belum pernah ditolak user
     * lewat tombol [Nanti] — "sekali per jendela cek, jangan nagih
     * tiap buka". Cek manual di Setting mengabaikan penanda ini.
     */
    fun shouldShowAutoUpdateDialog(
        dismissedVersion: String?,
        info: UpdateChecker.UpdateInfo,
    ): Boolean = dismissedVersion != info.version

    /** File tujuan unduh APK update (filesDir/update/). */
    fun updateApkFile(context: Context, version: String): File {
        val dir = File(context.applicationContext.filesDir, "update")
        return File(dir, apkFileName(version))
    }

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUFFER_SIZE = 8 * 1024

    /**
     * Jeda minimum antar laporan progres (ms) — supaya dialog tidak
     * recompose berkali-kali per detik di koneksi cepat. Laporan
     * terakhir (selesai) selalu dikirim apa pun jedanya.
     */
    private const val PROGRESS_THROTTLE_MS = 200L

    /**
     * Unduh file dari [url] ke [destFile] dengan progres.
     * [onProgress] dipanggil di thread pemanggil dengan
     * (terunduh, total); total -1 bila server tidak mengirim
     * Content-Length. Fungsi suspend murni java.net — bisa
     * di-unit-test dengan server HTTP lokal.
     *
     * Pembatalan coroutine menghentikan unduh dan menghapus file
     * setengah jadi. File setengah jadi juga dihapus pada segala
     * kegagalan lain.
     */
    suspend fun downloadApk(
        url: String,
        destFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): DownloadResult {
        var connection: HttpURLConnection? = null
        return try {
            // v1.0.36: lewat proxy bila aktif — konsisten, tanpa jalur langsung diam-diam.
            connection = ProxyRuntime.openConnection(url).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.android.package-archive, */*")
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return DownloadResult.Failed(
                    "Server menjawab HTTP ${connection.responseCode} — coba lagi.",
                )
            }
            val total = connection.contentLengthLong // -1 bila tidak diketahui
            destFile.parentFile?.mkdirs()
            val buffer = ByteArray(BUFFER_SIZE)
            var downloaded = 0L
            var lastReportAt = 0L
            connection.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReportAt >= PROGRESS_THROTTLE_MS) {
                            lastReportAt = now
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
            onProgress(downloaded, total)
            if (total > 0 && downloaded != total) {
                runCatching { destFile.delete() }
                return DownloadResult.Failed(
                    "Unduhan tidak lengkap — coba lagi.",
                )
            }
            DownloadResult.Success(destFile)
        } catch (e: CancellationException) {
            runCatching { destFile.delete() }
            throw e
        } catch (e: Exception) {
            runCatching { destFile.delete() }
            DownloadResult.Failed(
                "Tidak bisa mengunduh — periksa koneksi internet, lalu coba lagi.",
            )
        } finally {
            try {
                connection?.disconnect()
            } catch (e: Exception) {
                // Abaikan — koneksi sudah selesai dipakai.
            }
        }
    }

    /**
     * Buka installer sistem untuk [apkFile] — pola yang sama dengan
     * `RealFileRepository.openFile` untuk .apk (v1.0.8, terbukti jalan):
     * bila `canRequestPackageInstalls()` false, pengguna diarahkan ke
     * Settings "Install aplikasi tak dikenal" untuk paket ini dan
     * hasilnya [OpenFileResult.NeedsInstallPermission]; bila true,
     * ACTION_VIEW installer dengan MIME APK via FileProvider.
     */
    fun openInstaller(context: Context, apkFile: File): OpenFileResult {
        val appContext = context.applicationContext
        if (!apkFile.exists()) return OpenFileResult.Failed
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!appContext.packageManager.canRequestPackageInstalls()) {
                val settingsIntent =
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${appContext.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                runCatching { appContext.startActivity(settingsIntent) }
                return OpenFileResult.NeedsInstallPermission
            }
        }
        val uri = runCatching {
            FileProvider.getUriForFile(appContext, FILE_PROVIDER_AUTHORITY, apkFile)
        }.getOrNull() ?: return OpenFileResult.Failed
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            if (intent.resolveActivity(appContext.packageManager) == null) {
                return OpenFileResult.Failed
            }
            appContext.startActivity(intent)
            OpenFileResult.Opened
        } catch (e: Exception) {
            OpenFileResult.Failed
        }
    }
}
