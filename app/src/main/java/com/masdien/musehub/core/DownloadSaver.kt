package com.masdien.musehub.core

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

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
