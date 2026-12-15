package com.masdien.musehub.core

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import com.masdien.musehub.core.proxy.ProxyRuntime
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Menyimpan byte ke folder Downloads perangkat — dipanen dari
 * audit-harvest.md §5.4 (Circle-Muse v0.36, terbukti jalan).
 *
 * - API 29+: MediaStore.Downloads (tanpa izin penyimpanan).
 * - API 28 ke bawah (minSdk proyek 26): tulis langsung ke
 *   `Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)`.
 *
 * v1.0.5: file hasil download dari Muse Hub masuk subfolder khusus
 * "Muse Hub" di dalam Downloads — menu File Download hanya
 * menampilkan isi subfolder itu, bukan seluruh Downloads.
 */
object DownloadSaver {

    /** Subfolder khusus file hasil download Muse Hub di dalam Downloads. */
    const val MUSE_HUB_SUBDIR = "Muse Hub"

    /** Relative path MediaStore untuk subfolder Muse Hub. */
    const val MUSE_HUB_RELATIVE_PATH = "Download/Muse Hub"

    /**
     * Simpan [bytes] sebagai [filename] di Downloads.
     * Mengembalikan true bila file berhasil ditulis.
     */
    fun saveBytesToDownloads(
        context: Context,
        bytes: ByteArray,
        filename: String,
        mimeType: String,
    ): Boolean {
        val safeName = sanitizeFilename(filename, mimeType)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStore(context, bytes, safeName, mimeType)
        } else {
            saveViaFileApi(bytes, safeName)
        }
    }

    private fun saveViaMediaStore(
        context: Context,
        bytes: ByteArray,
        filename: String,
        mimeType: String,
    ): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            // v1.0.5: masuk subfolder "Muse Hub" di dalam Downloads.
            put(MediaStore.MediaColumns.RELATIVE_PATH, MUSE_HUB_RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values,
        ) ?: return false
        return try {
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: return false
            // Tandai selesai supaya file terlihat aplikasi lain.
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, done, null, null)
            true
        } catch (e: Exception) {
            // Bersihkan baris setengah tertulis.
            runCatching { context.contentResolver.delete(uri, null, null) }
            false
        }
    }

    private fun saveViaFileApi(bytes: ByteArray, filename: String): Boolean {
        return try {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS,
                ),
                MUSE_HUB_SUBDIR,
            )
            if (!dir.exists() && !dir.mkdirs()) return false
            val target = uniqueFile(dir, filename)
            target.writeBytes(bytes)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Batas ukuran unduh tautan jarak jauh (200 MB — jangan sedot video raksasa tanpa sengaja). */
    const val MAX_REMOTE_DOWNLOAD_BYTES = 200L * 1024L * 1024L

    /**
     * Unduh [url] ke subfolder "Muse Hub" di Downloads — STREAMING
     * (tidak memuat seluruh file ke memori), dipakai kartu file jarak
     * jauh di room relay (v1.0.19): tautan file di balasan agen
     * diunduh dulu ke folder ini (jadi ikut masuk menu File Download),
     * baru dibuka via `RealFileRepository.openFile`.
     *
     * Return nama file AKHIR yang tersimpan (sudah disanitasi), atau
     * null bila gagal (HTTP bukan 200 / timeout / dibatalkan /
     * ukuran melebihi [MAX_REMOTE_DOWNLOAD_BYTES]). File setengah
     * jadi dihapus pada segala kegagalan. [onProgress] dipanggil
     * di thread pemanggil (terunduh, total; total -1 bila server
     * tidak mengirim Content-Length).
     */
    suspend fun downloadUrlToDownloads(
        context: Context,
        url: String,
        filename: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): String? {
        var connection: HttpURLConnection? = null
        return try {
            // v1.0.36: lewat proxy bila aktif, sama seperti WebView.
            connection = ProxyRuntime.openConnection(url).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val total = connection.contentLengthLong
            if (total > MAX_REMOTE_DOWNLOAD_BYTES) return null
            val mimeType = RealFileRepository.mimeTypeFor(filename) ?: "*/*"
            val safeName = sanitizeFilename(filename, mimeType)
            // Kedua jalur mengembalikan NAMA AKHIR yang tersimpan
            // (bisa berbeda dari safeName bila nama sudah dipakai —
            // File API meng-uniquify, MediaStore bisa menambah
            // suffix) — pemanggil membuka file dengan nama ini.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                streamToMediaStore(context, connection, safeName, mimeType, onProgress)
            } else {
                streamToFileApi(connection, safeName, onProgress)
            }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /**
     * Simpan isi [stream] ke subfolder "Muse Hub" di Downloads —
     * STREAMING (tidak memuat seluruh file ke memori), dipakai
     * lampiran yang dipilih admin dari [+] room relay (v1.0.20):
     * gambar/file dari photo picker / file picker disalin dulu ke
     * folder ini (jadi ikut masuk menu File Download), baru
     * dilampirkan ke pesan sebagai [RelayRoom.AttachedFile] lokal.
     *
     * Return nama file AKHIR yang tersimpan (sudah disanitasi), atau
     * null bila gagal / ukuran melebihi [MAX_REMOTE_DOWNLOAD_BYTES].
     * File setengah jadi dihapus pada segala kegagalan.
     * [contentLength] = ukuran yang diketahui pemanggil (-1 bila
     * tidak diketahui — pemeriksaan "unduhan tidak lengkap" dilewati).
     */
    suspend fun saveStreamToDownloads(
        context: Context,
        stream: java.io.InputStream,
        filename: String,
        mimeType: String,
        contentLength: Long = -1L,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): String? {
        if (contentLength > MAX_REMOTE_DOWNLOAD_BYTES) return null
        val safeName = sanitizeFilename(filename, mimeType)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                streamToMediaStore(context, stream, contentLength, safeName, mimeType, onProgress)
            } else {
                streamToFileApi(stream, contentLength, safeName, onProgress)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Salin isi koneksi ke MediaStore (API 29+) dengan progres. Return nama akhir yang tersimpan, atau null bila gagal. */
    private suspend fun streamToMediaStore(
        context: Context,
        connection: HttpURLConnection,
        filename: String,
        mimeType: String,
        onProgress: (Long, Long) -> Unit,
    ): String? = streamToMediaStore(
        context,
        connection.inputStream,
        connection.contentLengthLong,
        filename,
        mimeType,
        onProgress,
    )

    /** Salin isi stream ke MediaStore (API 29+) dengan progres. Return nama akhir yang tersimpan, atau null bila gagal. */
    private suspend fun streamToMediaStore(
        context: Context,
        input: java.io.InputStream,
        total: Long,
        filename: String,
        mimeType: String,
        onProgress: (Long, Long) -> Unit,
    ): String? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, MUSE_HUB_RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values,
        ) ?: return null
        return try {
            context.contentResolver.openOutputStream(uri)?.use { output ->
                copyStream(input, output, total, onProgress)
            } ?: return null
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, done, null, null)
            // MediaStore bisa menambah suffix bila nama sudah dipakai
            // — baca kembali DISPLAY_NAME yang sesungguhnya.
            runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                    null, null, null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(0)?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                }
            }.getOrNull() ?: filename
        } catch (e: Exception) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            null
        }
    }

    /** Salin isi koneksi ke file langsung (API < 29) dengan progres. Return nama akhir yang tersimpan, atau null bila gagal. */
    private suspend fun streamToFileApi(
        connection: HttpURLConnection,
        filename: String,
        onProgress: (Long, Long) -> Unit,
    ): String? = streamToFileApi(
        connection.inputStream,
        connection.contentLengthLong,
        filename,
        onProgress,
    )

    /** Salin isi stream ke file langsung (API < 29) dengan progres. Return nama akhir yang tersimpan, atau null bila gagal. */
    private suspend fun streamToFileApi(
        input: java.io.InputStream,
        total: Long,
        filename: String,
        onProgress: (Long, Long) -> Unit,
    ): String? {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS,
            ),
            MUSE_HUB_SUBDIR,
        )
        if (!dir.exists() && !dir.mkdirs()) return null
        val target = uniqueFile(dir, filename)
        return try {
            target.outputStream().use { output ->
                copyStream(input, output, total, onProgress)
            }
            target.name
        } catch (e: Exception) {
            runCatching { target.delete() }
            null
        }
    }

    /** Salin byte stream → output dengan progres (throttle 200 ms). */
    private suspend fun copyStream(
        input: java.io.InputStream,
        output: OutputStream,
        total: Long,
        onProgress: (Long, Long) -> Unit,
    ) {
        val buffer = ByteArray(8 * 1024)
        var downloaded = 0L
        var lastReportAt = 0L
        input.use {
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = it.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                downloaded += read
                if (total > 0 && downloaded > total) {
                    throw IllegalStateException("Unduhan melebihi ukuran yang dijanjikan.")
                }
                val now = System.currentTimeMillis()
                if (now - lastReportAt >= 200L) {
                    lastReportAt = now
                    onProgress(downloaded, total)
                }
            }
        }
        onProgress(downloaded, total)
        if (total > 0 && downloaded != total) {
            throw IllegalStateException("Unduhan tidak lengkap.")
        }
    }

    /** Hindari menimpa file lama dengan nama sama (cabang File API). */
    private fun uniqueFile(dir: File, filename: String): File {
        var candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dot = filename.lastIndexOf('.')
        val base = if (dot > 0) filename.substring(0, dot) else filename
        val ext = if (dot > 0) filename.substring(dot) else ""
        var n = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($n)$ext")
            n++
        }
        return candidate
    }

    /**
     * Bersihkan nama file: ambil bagian sesudah `/` atau `\` terakhir,
     * kosong → `"download"`; buang karakter ilegal filesystem; kalau
     * tidak ada ekstensi, tambahkan dari MIME.
     */
    fun sanitizeFilename(raw: String, mimeType: String): String {
        var name = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        if (name.isEmpty()) name = "download"
        // Karakter yang tidak boleh ada di nama file Android/Windows.
        name = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (!name.contains('.')) {
            extensionForMime(mimeType)?.let { name += it }
        }
        return name
    }

    private fun extensionForMime(mimeType: String): String? {
        val mime = mimeType.substringBefore(';').trim().lowercase()
        return when (mime) {
            "application/vnd.android.package-archive" -> ".apk"
            "image/png" -> ".png"
            "image/jpeg", "image/jpg" -> ".jpg"
            "image/webp" -> ".webp"
            "image/gif" -> ".gif"
            "application/pdf" -> ".pdf"
            "video/mp4" -> ".mp4"
            "audio/mpeg" -> ".mp3"
            "text/plain" -> ".txt"
            "application/zip" -> ".zip"
            else -> null
        }
    }
}
