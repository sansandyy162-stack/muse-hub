package com.masdien.musehub.core

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.masdien.musehub.model.DownloadedFile
import com.masdien.musehub.model.FileCategory
import com.masdien.musehub.model.FileCategoryStat
import java.io.File
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Kontrak repository file download.
 *
 * SUMBER DATA (v1.0.5): HANYA subfolder "Muse Hub" di dalam folder
 * Downloads perangkat — file hasil download dari aplikasi ini.
 * File lain di Downloads (dari aplikasi lain / sebelum v1.0.5)
 * dibiarkan di tempatnya dan TIDAK tampil di menu ini. Kategorisasi
 * dari ekstensi file:
 * - Foto: jpg, jpeg, png, webp, gif, heic
 * - Video: mp4, webm, mkv, mov
 * - File Lainnya: sisanya (zip, pdf, docx, dll.)
 *
 * IZIN (sudah dideklarasikan di AndroidManifest):
 * - API ≤ 32: READ_EXTERNAL_STORAGE
 * - API 33+: READ_MEDIA_IMAGES + READ_MEDIA_VIDEO (foto/video)
 * Minta izin runtime sebelum scan pertama via
 * [FilePermissionHelper.ensurePermission].
 *
 * CATATAN API 33+: izin media di atas hanya membuka foto/video. File
 * lain (zip/pdf/dll.) di Downloads yang dibuat aplikasi lain TIDAK bisa
 * dibaca tanpa Storage Access Framework — entri seperti itu tetap
 * tampil dari MediaStore, tapi [openFile]/[shareFile] bisa gagal dan
 * mengembalikan false. File yang di-download aplikasi ini sendiri
 * selalu bisa dibuka (milik aplikasi).
 */
/**
 * Hasil `openFile` (v1.0.8) — Boolean tidak cukup: untuk .apk yang
 * belum diizinkan "Install aplikasi tak dikenal", UI harus bisa
 * menampilkan toast penjelasan (bukan toast gagal generik) setelah
 * pengguna diarahkan ke Settings.
 */
sealed class OpenFileResult {
    /** Intent ACTION_VIEW / Settings berhasil dibuka. */
    object Opened : OpenFileResult()

    /**
     * File .apk + `canRequestPackageInstalls()` false: pengguna
     * sudah diarahkan ke Settings "Install aplikasi tak dikenal"
     * untuk paket ini — UI menampilkan toast penjelasan.
     */
    object NeedsInstallPermission : OpenFileResult()

    /** File tidak ditemukan / tidak ada aplikasi penangan / gagal. */
    object Failed : OpenFileResult()
}

interface FileRepository {

    /** Statistik 3 kategori (Foto / Video / File Lainnya). */
    suspend fun categoryStats(): List<FileCategoryStat>

    /** Daftar file, terbaru dulu; [category] null = semua kategori. */
    suspend fun listFiles(category: FileCategory? = null): List<DownloadedFile>

    /**
     * Buka file dengan aplikasi sistem (ACTION_VIEW + FileProvider).
     * Khusus .apk (v1.0.8): bila `canRequestPackageInstalls()`
     * false, pengguna diarahkan ke Settings
     * `ACTION_MANAGE_UNKNOWN_APP_SOURCES` untuk paket ini dan
     * hasilnya [OpenFileResult.NeedsInstallPermission]; bila true,
     * ACTION_VIEW installer dengan MIME
     * `application/vnd.android.package-archive`.
     */
    suspend fun openFile(fileId: String): OpenFileResult

    /** Bagikan file (ACTION_SEND + FileProvider). */
    suspend fun shareFile(fileId: String): Boolean

    /** Hapus file dari disk + dari MediaStore. */
    suspend fun deleteFile(fileId: String): Boolean
}

/** Implementasi demo tahap 1 — data statis dari DemoData (fallback). */
class DemoFileRepository : FileRepository {
    override suspend fun categoryStats(): List<FileCategoryStat> =
        com.masdien.musehub.data.DemoData.fileCategoryStats

    override suspend fun listFiles(category: FileCategory?): List<DownloadedFile> {
        val all = com.masdien.musehub.data.DemoData.downloadedFiles
        return if (category == null) all else all.filter { it.category == category }
    }

    override suspend fun openFile(fileId: String): OpenFileResult =
        OpenFileResult.Failed
    override suspend fun shareFile(fileId: String): Boolean = false
    override suspend fun deleteFile(fileId: String): Boolean = false
}

/** Authority FileProvider — HARUS sama dengan entry di AndroidManifest.xml. */
const val FILE_PROVIDER_AUTHORITY = "com.masdien.musehub.fileprovider"

/** Satu baris hasil scan folder Downloads (internal — bukan model UI). */
private data class ScannedFile(
    /** "ms:<rowId>" (MediaStore) atau "file:<absolutePath>" (File API). */
    val id: String,
    val name: String,
    val category: FileCategory,
    val sizeBytes: Long,
    val dateModifiedMs: Long,
    val mimeType: String?,
    /** File langsung, bila bisa diakses lewat File API. */
    val file: File?,
    /** Uri MediaStore, bila baris berasal dari MediaStore. */
    val contentUri: Uri?,
)

/**
 * Implementasi nyata: scan subfolder "Muse Hub" di dalam Downloads
 * (v1.0.5 — bukan seluruh Downloads).
 *
 * - API 29+: MediaStore.Downloads, disaring `RELATIVE_PATH LIKE
 *   'Download/Muse Hub/%'` (tanpa izin penyimpanan untuk file milik
 *   aplikasi; foto/video butuh izin media — lihat
 *   [FilePermissionHelper]).
 * - API 28 ke bawah (minSdk proyek 26): File API langsung ke folder
 *   `Downloads/Muse Hub`. File API juga dipakai sebagai pelengkap di
 *   API 29+ untuk file yang lolos dari MediaStore.
 */
class RealFileRepository(context: Context) : FileRepository {

    private val appContext: Context = context.applicationContext

    override suspend fun categoryStats(): List<FileCategoryStat> =
        withContext(Dispatchers.IO) {
            val files = scanAll()
            FileCategory.values().map { category ->
                val inCategory = files.filter { it.category == category }
                FileCategoryStat(
                    category = category,
                    fileCount = inCategory.size,
                    totalSizeLabel = formatFileSize(inCategory.sumOf { it.sizeBytes }),
                )
            }
        }

    override suspend fun listFiles(category: FileCategory?): List<DownloadedFile> =
        withContext(Dispatchers.IO) {
            scanAll()
                .filter { category == null || it.category == category }
                .map { it.toDownloadedFile() }
        }

    override suspend fun openFile(fileId: String): OpenFileResult =
        withContext(Dispatchers.IO) {
            val entry = findEntry(fileId) ?: return@withContext OpenFileResult.Failed
            val uri = resolveUriForShare(entry) ?: return@withContext OpenFileResult.Failed
            val isApk = isApkFile(entry.name, entry.mimeType)
            // .apk selalu pakai MIME installer eksplisit (bukan
            // tebakan MediaStore) supaya PackageInstaller yang menangani.
            val mime = if (isApk) {
                APK_MIME_TYPE
            } else {
                entry.mimeType ?: mimeTypeFor(entry.name) ?: "*/*"
            }
            // v1.0.8: Android 8+ menolak instalasi APK dari aplikasi
            // tanpa izin "Install aplikasi tak dikenal" — cek dulu;
            // bila belum diizinkan, arahkan ke Settings untuk paket
            // ini (bukan toast gagal generik).
            if (isApk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!appContext.packageManager.canRequestPackageInstalls()) {
                    val settingsIntent =
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                            data = Uri.parse("package:${appContext.packageName}")
                            if (appContext !is Activity) {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        }
                    runCatching { appContext.startActivity(settingsIntent) }
                    return@withContext OpenFileResult.NeedsInstallPermission
                }
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (appContext !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                if (intent.resolveActivity(appContext.packageManager) == null) {
                    return@withContext OpenFileResult.Failed
                }
                appContext.startActivity(intent)
                OpenFileResult.Opened
            } catch (e: Exception) {
                OpenFileResult.Failed
            }
        }

    override suspend fun shareFile(fileId: String): Boolean =
        withContext(Dispatchers.IO) {
            val entry = findEntry(fileId) ?: return@withContext false
            val uri = resolveUriForShare(entry) ?: return@withContext false
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = entry.mimeType ?: mimeTypeFor(entry.name) ?: "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, entry.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (appContext !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                appContext.startActivity(
                    Intent.createChooser(intent, "Bagikan ${entry.name}"),
                )
                true
            } catch (e: Exception) {
                false
            }
        }

    override suspend fun deleteFile(fileId: String): Boolean =
        withContext(Dispatchers.IO) {
            val entry = findEntry(fileId) ?: return@withContext false
            var deleted = false
            entry.file?.let { file ->
                if (file.exists()) {
                    runCatching { if (file.delete()) deleted = true }
                }
            }
            entry.contentUri?.let { uri ->
                runCatching {
                    // File bukan milik aplikasi bisa melempar
                    // SecurityException di API 29+ (butuh persetujuan user).
                    if (appContext.contentResolver.delete(uri, null, null) > 0) deleted = true
                }
            }
            deleted
        }

    // ------------------------------------------------------------------
    // Scan
    // ------------------------------------------------------------------

    private fun findEntry(fileId: String): ScannedFile? {
        val all = scanAll()
        return all.firstOrNull { it.id == fileId }
            ?: all.firstOrNull { it.name == fileId }
    }

    private fun scanAll(): List<ScannedFile> {
        val byName = LinkedHashMap<String, ScannedFile>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            scanMediaStore().forEach { byName.putIfAbsent(it.name.lowercase(Locale.ROOT), it) }
        }
        // File API sebagai fallback (API < 29) / pelengkap (API 29+).
        scanFileApi().forEach { byName.putIfAbsent(it.name.lowercase(Locale.ROOT), it) }
        return byName.values.sortedByDescending { it.dateModifiedMs }
    }

    private fun scanMediaStore(): List<ScannedFile> {
        val out = ArrayList<ScannedFile>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.MIME_TYPE,
        )
        runCatching {
            val cursor = appContext.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                // v1.0.5: hanya file di subfolder "Muse Hub".
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("${DownloadSaver.MUSE_HUB_RELATIVE_PATH}/%"),
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
            )
            cursor?.use {
                val idCol = it.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameCol = it.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = it.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dateCol = it.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val mimeCol = it.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                while (it.moveToNext()) {
                    val name = if (nameCol >= 0) it.getString(nameCol) else null
                    if (name.isNullOrBlank()) continue
                    val rowId = if (idCol >= 0) it.getLong(idCol) else -1L
                    val size = if (sizeCol >= 0) it.getLong(sizeCol) else 0L
                    val dateSec = if (dateCol >= 0) it.getLong(dateCol) else 0L
                    val mime = if (mimeCol >= 0) it.getString(mimeCol) else null
                    val uri = if (rowId >= 0) {
                        Uri.withAppendedPath(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, rowId.toString(),
                        )
                    } else {
                        null
                    }
                    out.add(
                        ScannedFile(
                            id = "ms:$rowId",
                            name = name,
                            category = categoryFor(name, mime),
                            sizeBytes = size,
                            dateModifiedMs = dateSec * 1000L,
                            mimeType = mime,
                            file = null,
                            contentUri = uri,
                        ),
                    )
                }
            }
        }
        return out
    }

    private fun scanFileApi(): List<ScannedFile> {
        // v1.0.5: hanya subfolder "Muse Hub" di dalam Downloads.
        val dir = File(
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS,
            ),
            DownloadSaver.MUSE_HUB_SUBDIR,
        )
        val files = runCatching { dir.listFiles() } .getOrNull() ?: return emptyList()
        return files.filter { it.isFile }.map { file ->
            ScannedFile(
                id = "file:${file.absolutePath}",
                name = file.name,
                category = categoryFor(file.name, mimeTypeFor(file.name)),
                sizeBytes = file.length(),
                dateModifiedMs = file.lastModified(),
                mimeType = mimeTypeFor(file.name),
                file = file,
                contentUri = null,
            )
        }
    }

    // ------------------------------------------------------------------
    // Uri untuk ACTION_VIEW / ACTION_SEND
    // ------------------------------------------------------------------

    /**
     * Uri yang bisa dibagikan ke aplikasi lain. File di bawah folder
     * Downloads dilewatkan FileProvider (butuh entry manifest dengan
     * authority [FILE_PROVIDER_AUTHORITY] + `res/xml/file_paths.xml`).
     * Baris MediaStore tanpa File memakai uri kontennya langsung.
     */
    private fun resolveUriForShare(entry: ScannedFile): Uri? {
        entry.file?.let { file ->
            return runCatching {
                FileProvider.getUriForFile(appContext, FILE_PROVIDER_AUTHORITY, file)
            }.getOrNull()
        }
        return entry.contentUri
    }

    private fun ScannedFile.toDownloadedFile(): DownloadedFile = DownloadedFile(
        id = id,
        name = name,
        category = category,
        sizeLabel = formatFileSize(sizeBytes),
        statusLabel = "Selesai",
        dateLabel = formatRelativeDate(dateModifiedMs),
    )

    companion object {
        private val PHOTO_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic")
        private val VIDEO_EXTS = setOf("mp4", "webm", "mkv", "mov")

        /** MIME installer APK (v1.0.8). */
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        /** Apakah entri ini file APK — dari ekstensi atau MIME (murni, tanpa I/O). */
        fun isApkFile(name: String, mimeType: String?): Boolean =
            name.substringAfterLast('.', "").lowercase(Locale.ROOT) == "apk" ||
                mimeType == APK_MIME_TYPE

        fun categoryFor(name: String, mimeType: String?): FileCategory {
            return when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                in PHOTO_EXTS -> FileCategory.PHOTO
                in VIDEO_EXTS -> FileCategory.VIDEO
                else -> when {
                    mimeType?.startsWith("image/") == true -> FileCategory.PHOTO
                    mimeType?.startsWith("video/") == true -> FileCategory.VIDEO
                    else -> FileCategory.OTHER
                }
            }
        }

        fun mimeTypeFor(name: String): String? {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext.isEmpty()) return null
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        }
    }
}

/**
 * Izin runtime baca Downloads.
 *
 * - API ≤ 32: READ_EXTERNAL_STORAGE
 * - API 33+: READ_MEDIA_IMAGES + READ_MEDIA_VIDEO
 *
 * Pemakaian dari Activity (mis. layar File Download) sebelum scan
 * pertama:
 * ```
 * lifecycleScope.launch {
 *     if (FilePermissionHelper.ensurePermission(this@FileActivity)) {
 *         // panggil RealFileRepository(...).listFiles()
 *     }
 * }
 * // di Activity:
 * override fun onRequestPermissionsResult(...) {
 *     if (!FilePermissionHelper.onRequestPermissionsResult(requestCode, grantResults)) {
 *         super.onRequestPermissionsResult(requestCode, permissions, grantResults)
 *     }
 * }
 * ```
 */
object FilePermissionHelper {

    const val REQUEST_CODE_READ_DOWNLOADS = 1101

    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    fun hasPermission(context: Context): Boolean =
        requiredPermissions().all {
            ContextCompat.checkSelfPermission(context, it) ==
                PackageManager.PERMISSION_GRANTED
        }

    /**
     * Minta izin bila belum ada; mengembalikan true bila izin sudah
     * (atau berhasil) didapat. Mengembalikan false bila ditolak atau
     * tidak ada jawaban dalam 120 detik. Panggilan kedua selagi satu
     * permintaan masih menunggu ikut menunggu hasil yang sama.
     */
    suspend fun ensurePermission(activity: Activity): Boolean {
        if (hasPermission(activity)) return true
        if (activity.isFinishing) return false
        pendingDeferred?.let { existing ->
            if (!existing.isCompleted) {
                return withTimeoutOrNull(120_000L) { existing.await() } ?: false
            }
        }
        val deferred = CompletableDeferred<Boolean>()
        pendingDeferred = deferred
        try {
            withContext(Dispatchers.Main) {
                ActivityCompat.requestPermissions(
                    activity,
                    requiredPermissions(),
                    REQUEST_CODE_READ_DOWNLOADS,
                )
            }
            return withTimeoutOrNull(120_000L) { deferred.await() } ?: false
        } finally {
            if (pendingDeferred === deferred) pendingDeferred = null
        }
    }

    /**
     * Teruskan hasil `onRequestPermissionsResult` Activity ke sini.
     * Mengembalikan true bila request code ini yang ditangani.
     */
    fun onRequestPermissionsResult(
        requestCode: Int,
        @Suppress("UNUSED_PARAMETER") permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean {
        if (requestCode != REQUEST_CODE_READ_DOWNLOADS) return false
        val granted = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        pendingDeferred?.complete(granted)
        pendingDeferred = null
        return true
    }

    @Volatile
    private var pendingDeferred: CompletableDeferred<Boolean>? = null
}

// ----------------------------------------------------------------------
// Format tampilan (Indonesia)
// ----------------------------------------------------------------------

/** Format ukuran Indonesia: "152 KB", "4,2 MB", "2,1 GB" (koma desimal). */
internal fun formatFileSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble() / 1024.0
    var unit = 0
    while (value >= 1024.0 && unit < units.size - 1) {
        value /= 1024.0
        unit++
    }
    val symbols = DecimalFormatSymbols(Locale("in", "ID"))
    return "${DecimalFormat("#,##0.#", symbols).format(value)} ${units[unit]}"
}

/** Format tanggal relatif: "Baru saja" / "Hari ini" / "Kemarin" / "N hari lalu". */
internal fun formatRelativeDate(epochMs: Long): String {
    val now = System.currentTimeMillis()
    val diff = now - epochMs
    if (diff < 0 || diff < 60 * 60 * 1000L) return "Baru saja"
    val startOfToday = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val startOfYesterday = startOfToday - 24 * 60 * 60 * 1000L
    return when {
        epochMs >= startOfToday -> "Hari ini"
        epochMs >= startOfYesterday -> "Kemarin"
        diff < 30L * 24 * 60 * 60 * 1000L -> "${diff / (24 * 60 * 60 * 1000L)} hari lalu"
        else -> SimpleDateFormat("d MMM yyyy", Locale("in", "ID")).format(Date(epochMs))
    }
}
