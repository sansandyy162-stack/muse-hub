package com.masdien.musehub.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.util.LruCache
import android.webkit.CookieManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import com.masdien.musehub.core.proxy.ProxyRuntime

/**
 * Simpan/muat avatar akun — sesuai audit §7.2.
 *
 * Alur: JS di halaman menemukan URL avatar → Kotlin mengunduh dengan
 * [HttpURLConnection] memakai **cookie sesi akun itu**
 * (`CookieManager.getInstance().getCookie(url)`), timeout 15 dtk,
 * tolak kalau > 2 MB atau respons bukan 2xx → simpan atomik
 * tmp+rename ke `filesDir/avatars/<slotId>.jpg`, dengan probe
 * `BitmapFactory.decodeByteArray` (tolak byte kosong / > 2 MB /
 * bukan gambar).
 *
 * - URL yang sudah BERHASIL disimpan tidak diunduh ulang.
 * - Percobaan yang GAGAL boleh dicoba lagi sesudah 60 detik (jangan
 *   kunci selamanya pada kandidat pertama yang salah — BUG 9, v0.35).
 * - [loadAvatarBitmap]: downsample + potong lingkaran
 *   (`PorterDuff.Mode.SRC_IN`), cache `LruCache` 8 entri. Fallback UI:
 *   huruf awal nama. Foto dihapus saat akun dihapus ([deleteAvatar]).
 *
 * PENTING: panggil [downloadAvatar] dari thread background (bukan
 * main thread) — network di main thread melempar
 * NetworkOnMainThreadException. Panggil dari PROSES AKUN yang
 * bersangkutan supaya `CookieManager` melihat cookie akun itu.
 */
object AvatarStore {

    const val MAX_BYTES = 2 * 1024 * 1024 // 2 MB
    const val TIMEOUT_MS = 15_000 // 15 detik
    const val RETRY_AFTER_MS = 60_000 // gagal boleh dicoba lagi sesudah 60 dtk

    private const val PREFS_NAME = "muse_avatars"
    private const val DIR = "avatars"

    /** Cache bitmap lingkaran: 8 entri. Key `"avatar:<slotId>:<targetPx>"`. */
    private val bitmapCache = object : LruCache<String, Bitmap>(8) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    // ------------------------------------------------------------------
    // Download
    // ------------------------------------------------------------------

    /**
     * Unduh avatar dari [url] memakai cookie sesi akun ini.
     * Return true bila avatar tersimpan (atau URL yang sama sudah
     * berhasil disimpan sebelumnya — tidak diunduh ulang).
     * Return false bila gagal (boleh dicoba lagi sesudah 60 dtk).
     */
    fun downloadAvatar(context: Context, slotId: String, url: String): Boolean {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return false

        // Sudah berhasil untuk URL ini → jangan unduh ulang.
        if (prefs.getString(keyOkUrl(slotId), null) == cleanUrl &&
            avatarFile(appContext, slotId).exists()
        ) return true

        // Gagal untuk URL ini < 60 dtk lalu → jangan coba lagi dulu.
        val lastFailUrl = prefs.getString(keyFailUrl(slotId), null)
        val lastFailAt = prefs.getLong(keyFailAt(slotId), 0L)
        if (lastFailUrl == cleanUrl &&
            System.currentTimeMillis() - lastFailAt < RETRY_AFTER_MS
        ) return false

        val bytes = fetchBytes(cleanUrl)
        if (bytes == null) {
            markFailed(prefs, slotId, cleanUrl)
            return false
        }
        if (!saveAvatar(appContext, slotId, bytes)) {
            markFailed(prefs, slotId, cleanUrl)
            return false
        }
        prefs.edit()
            .putString(keyOkUrl(slotId), cleanUrl)
            .remove(keyFailUrl(slotId))
            .remove(keyFailAt(slotId))
            .commit()
        return true
    }

    /** GET [url] dengan cookie sesi; null bila gagal / bukan 2xx / > 2 MB / bukan gambar. */
    private fun fetchBytes(url: String): ByteArray? {
        var connection: HttpURLConnection? = null
        return try {
            // v1.0.36: lewat proxy bila aktif (cookie sesi akun — IP asli jangan bocor).
            connection = ProxyRuntime.openConnection(url).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                // Cookie sesi akun yang sedang dibuka — penting supaya
                // avatar yang butuh login tetap bisa diunduh.
                CookieManager.getInstance().getCookie(url)?.let {
                    setRequestProperty("Cookie", it)
                }
            }
            val code = connection.responseCode
            if (code !in 200..299) return null
            val contentLength = connection.contentLength
            if (contentLength > MAX_BYTES) return null
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            connection.inputStream.use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_BYTES) return null
                }
            }
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) return null
            // Probe: harus benar-benar gambar yang bisa di-decode.
            if (BitmapFactory.decodeByteArray(bytes, 0, bytes.size) == null) return null
            bytes
        } catch (e: Exception) {
            null
        } finally {
            try { connection?.disconnect() } catch (e: Exception) { /* abaikan */ }
        }
    }

    // ------------------------------------------------------------------
    // Simpan / muat / hapus
    // ------------------------------------------------------------------

    /** Simpan byte avatar (sudah tervalidasi) secara atomik tmp+rename. */
    fun saveAvatar(context: Context, slotId: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return false
        if (BitmapFactory.decodeByteArray(bytes, 0, bytes.size) == null) return false
        val target = avatarFile(context.applicationContext, slotId)
        return try {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeBytes(bytes)
            val ok = if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
                true
            } else true
            if (ok) evict("avatar:$slotId")
            ok
        } catch (e: Exception) {
            false
        }
    }

    /** File avatar satu slot (apa adanya, belum dipotong lingkaran). */
    fun avatarFile(context: Context, slotId: String): File =
        File(File(context.applicationContext.filesDir, DIR), "$slotId.jpg")

    fun hasAvatar(context: Context, slotId: String): Boolean =
        avatarFile(context, slotId).exists()

    /**
     * Muat avatar sebagai bitmap lingkaran [targetPx]×[targetPx]
     * (downsample + potong lingkaran, cache 8 entri).
     * Return null bila tidak ada avatar / file rusak.
     */
    fun loadAvatarBitmap(context: Context, slotId: String, targetPx: Int = 128): Bitmap? {
        val key = "avatar:$slotId:$targetPx"
        bitmapCache.get(key)?.let { return it }
        val bitmap = loadBitmapFile(avatarFile(context, slotId), targetPx) ?: return null
        bitmapCache.put(key, bitmap)
        return bitmap
    }

    /** Muat file gambar apa pun sebagai bitmap lingkaran (dipakai juga ProfileStore). */
    fun loadBitmapFile(file: File, targetPx: Int = 128): Bitmap? {
        if (!file.exists()) return null
        return try {
            // 1) Downsample: baca ukuran dulu, hitung inSampleSize.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            val minSide = minOf(bounds.outWidth, bounds.outHeight)
            while (minSide / sample > targetPx * 2) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeFile(file.path, opts) ?: return null
            // 2) Potong kotak tengah → skala ke targetPx → mask lingkaran.
            val square = cropCenterSquare(decoded)
            if (square != decoded) decoded.recycle()
            val scaled = Bitmap.createScaledBitmap(square, targetPx, targetPx, true)
            if (scaled != square) square.recycle()
            circularBitmap(scaled).also { scaled.recycle() }
        } catch (e: Exception) {
            null
        }
    }

    /** Hapus foto avatar satu slot (dipanggil saat akun dihapus). */
    fun deleteAvatar(context: Context, slotId: String): Boolean {
        val appContext = context.applicationContext
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove(keyOkUrl(slotId))
            .remove(keyFailUrl(slotId))
            .remove(keyFailAt(slotId))
            .commit()
        evict("avatar:$slotId")
        return try {
            val file = avatarFile(appContext, slotId)
            if (!file.exists()) true else file.delete()
        } catch (e: Exception) {
            false
        }
    }

    /** Buang entri cache yang key-nya diawali [key] (mis. `"owner-photo"`). */
    fun evict(key: String) {
        val snapshot = bitmapCache.snapshot()
        for (k in snapshot.keys) {
            if (k.startsWith(key)) bitmapCache.remove(k)
        }
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    private fun cropCenterSquare(src: Bitmap): Bitmap {
        val size = minOf(src.width, src.height)
        val x = (src.width - size) / 2
        val y = (src.height - size) / 2
        return Bitmap.createBitmap(src, x, y, size, size)
    }

    /** Potong bitmap persegi menjadi lingkaran (PorterDuff SRC_IN). */
    private fun circularBitmap(src: Bitmap): Bitmap {
        val size = src.width
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    private fun markFailed(
        prefs: android.content.SharedPreferences,
        slotId: String,
        url: String,
    ) {
        prefs.edit()
            .putString(keyFailUrl(slotId), url)
            .putLong(keyFailAt(slotId), System.currentTimeMillis())
            .commit()
    }

    private fun keyOkUrl(slotId: String) = "ok_url_$slotId"
    private fun keyFailUrl(slotId: String) = "fail_url_$slotId"
    private fun keyFailAt(slotId: String) = "fail_at_$slotId"
}
