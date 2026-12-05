package com.masdien.musehub.core

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.URLDecoder
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Bridge download WebView → folder Downloads — dipanen dari
 * audit-harvest.md §5 (Circle-Muse v0.36, terbukti jalan).
 *
 * Tiga jalur (audit §5.1):
 * - `blob:` → ambil isi lewat JS di halaman ([DownloadJs]) → base64
 *   lewat bridge ini → [DownloadSaver]. DownloadManager tidak bisa
 *   mengambil URL `blob:`.
 * - `data:` → isi sudah ada di URL (base64) → decode langsung di
 *   Kotlin, simpan via [DownloadSaver].
 * - `http(s):` → [DownloadManager] (§5.3) dengan header User-Agent +
 *   Cookie sesi dari CookieManager proses ini.
 * - Selain itu → Toast "File ini tidak bisa di-download dari aplikasi".
 *
 * Pemakaian dari ChatActivity (pekerja lain):
 * ```
 * val downloadBridge = DownloadBridge(this,
 *     onDownloaded = { name -> /* refresh daftar file */ },
 *     onError = { msg -> /* log / tampilkan */ })
 * downloadBridge.inject(webView)
 * // di onPageFinished: webView.evaluateJavascript(DownloadJs.DOWNLOAD_BRIDGE_JS, null)
 * // di onRequestPermissionsResult: downloadBridge.onRequestPermissionsResult(requestCode, grantResults)
 * ```
 *
 * CATATAN: [inject] hanya mendaftarkan bridge + DownloadListener.
 * [DownloadJs.DOWNLOAD_BRIDGE_JS] harus dievaluasi ulang di setiap
 * `onPageFinished` (guard JS menjaganya sekali per dokumen).
 *
 * TIDAK ADA kode relay di file ini — relay v1 memang tidak ada.
 */
class DownloadBridge(
    context: Context,
    private val onDownloaded: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    /** Download http(s) yang menunggu izin WRITE_EXTERNAL_STORAGE (API ≤ 28). */
    private var pendingDownload: PendingHttpDownload? = null

    private data class PendingHttpDownload(
        val url: String,
        val userAgent: String?,
        val contentDisposition: String?,
        val mimeType: String?,
    )

    companion object {
        /** Request code izin penyimpanan untuk jalur DownloadManager (API ≤ 28). */
        const val REQUEST_CODE_STORAGE = 1102
    }

    // ------------------------------------------------------------------
    // Pendaftaran di WebView
    // ------------------------------------------------------------------

    /**
     * Daftarkan bridge JS (`MuseDownloadBridge` — nama persis, dipakai
     * [DownloadJs]) + DownloadListener yang memanggil
     * [handleDownloadRequest].
     */
    fun inject(webView: WebView) {
        webView.addJavascriptInterface(this, "MuseDownloadBridge")
        webView.setDownloadListener(
            DownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
                handleDownloadRequest(
                    webView.context, webView, url, userAgent,
                    contentDisposition, mimetype, contentLength,
                )
            },
        )
    }

    // ------------------------------------------------------------------
    // Sisi JS → Kotlin (@JavascriptInterface jalan di thread background,
    // jadi Toast harus lewat main thread)
    // ------------------------------------------------------------------

    /** Dipanggil JS setelah FileReader selesai membaca blob:. */
    @JavascriptInterface
    fun onFileData(base64Data: String, filename: String, mimeType: String) {
        ioExecutor.execute {
            val bytes = try {
                Base64.decode(base64Data, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                toast("Download gagal")
                onError("base64 tidak valid")
                return@execute
            }
            saveAndNotify(bytes, filename, mimeType)
        }
    }

    /** Dipanggil JS bila fetch/read blob: gagal. */
    @JavascriptInterface
    fun onFileError(message: String) {
        toast("Download gagal: $message")
        onError(message)
    }

    // ------------------------------------------------------------------
    // Tiga jalur download (audit §5.1)
    // ------------------------------------------------------------------

    /**
     * Tangani satu permintaan download dari WebView.
     * Mengembalikan true bila URL ditangani (atau ditolak dengan Toast
     * yang jelas), false hanya bila skema tidak didukung sama sekali.
     */
    fun handleDownloadRequest(
        context: Context,
        webView: WebView,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
        contentLength: Long,
    ): Boolean {
        return when {
            url.startsWith("blob:") -> {
                requestBlobDownload(webView, url)
                true
            }
            url.startsWith("data:") -> {
                ioExecutor.execute { handleDataUrl(url, contentDisposition, mimetype) }
                true
            }
            url.startsWith("http://") || url.startsWith("https://") -> {
                startHttpDownload(context, url, userAgent, contentDisposition, mimetype)
            }
            else -> {
                toast("File ini tidak bisa di-download dari aplikasi")
                onError("skema tidak didukung: ${url.substringBefore(':')}")
                false
            }
        }
    }

    /**
     * Jalur `blob:` dari `setDownloadListener` (bukan dari klik yang
     * ditangkap JS): minta nama file dari `__lastAnchor` bila href-nya
     * cocok, kalau tidak 'download', lalu panggil `__museFetchAndSend`
     * lewat `evaluateJavascript`.
     */
    private fun requestBlobDownload(webView: WebView, url: String) {
        val quotedUrl = JSONObject.quote(url)
        val js = "(function(){" +
            "if(typeof window.__museFetchAndSend!=='function')return 'NO_BRIDGE';" +
            "var a=window.__lastAnchor||{};" +
            "var fn=(a.href===$quotedUrl)?(a.download||'download'):'download';" +
            "window.__museFetchAndSend($quotedUrl,fn);" +
            "return 'OK';})()"
        webView.evaluateJavascript(js) { result ->
            if (result == "\"NO_BRIDGE\"") {
                toast("Download gagal: halaman belum siap, coba lagi")
                onError("DownloadJs belum ter-inject saat blob: diminta")
            }
        }
    }

    /** Jalur `data:` — decode langsung, tanpa lewat WebView lagi. */
    private fun handleDataUrl(url: String, contentDisposition: String?, mimetype: String?) {
        try {
            val comma = url.indexOf(',')
            if (comma < 0) {
                toast("Download gagal")
                onError("tautan data tidak valid")
                return
            }
            val meta = url.substring("data:".length, comma)
            val payload = url.substring(comma + 1)
            val mime = meta.substringBefore(';').ifBlank { mimetype ?: "application/octet-stream" }
            val bytes = if (meta.contains(";base64", ignoreCase = true)) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
            }
            val filename = URLUtil.guessFileName(url, contentDisposition, mime)
            saveAndNotify(bytes, filename, mime)
        } catch (e: Exception) {
            toast("Download gagal")
            onError("gagal membaca tautan data: ${e.message}")
        }
    }

    /**
     * Jalur `http(s):` — DownloadManager (audit §5.3). Kunci: header
     * Cookie diambil dari CookieManager proses ini — tiap proses hanya
     * melihat cookie akunnya sendiri, jadi file yang butuh login tetap
     * bisa diunduh dari akun yang benar.
     */
    private fun startHttpDownload(
        context: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
    ): Boolean {
        val filename = DownloadSaver.sanitizeFilename(
            URLUtil.guessFileName(url, contentDisposition, mimetype),
            mimetype ?: "application/octet-stream",
        )
        // Android 9 (API 28) ke bawah butuh izin runtime
        // WRITE_EXTERNAL_STORAGE untuk folder publik (audit §5.3).
        // Android 10+ tidak butuh izin ini.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownload = PendingHttpDownload(url, userAgent, contentDisposition, mimetype)
            (context as? Activity)?.let {
                ActivityCompat.requestPermissions(
                    it,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    REQUEST_CODE_STORAGE,
                )
            } ?: run {
                toast("Izin penyimpanan ditolak — download dibatalkan")
                pendingDownload = null
            }
            return true
        }
        enqueueHttpDownload(context, url, userAgent, contentDisposition, mimetype, filename)
        return true
    }

    private fun enqueueHttpDownload(
        context: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
        filename: String,
    ) {
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setMimeType(mimetype)
            userAgent?.let { addRequestHeader("User-Agent", it) }
            // Cookie sesi akun yang sedang dibuka.
            CookieManager.getInstance().getCookie(url)?.let {
                addRequestHeader("Cookie", it)
            }
            setTitle(filename) // URLUtil.guessFileName(url, contentDisposition, mimetype)
            setDescription("Download dari Muse")
            setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED,
            )
            // v1.0.5: masuk subfolder "Muse Hub" di dalam Downloads
            // (DownloadManager membuat subfoldernya bila belum ada).
            setDestinationInExternalPublicDir(
                Environment.DIRECTORY_DOWNLOADS,
                "${DownloadSaver.MUSE_HUB_SUBDIR}/$filename",
            )
            setAllowedOverMetered(true)
            setAllowedOverRoaming(true)
        }
        (context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
        // Sengaja TIDAK memanggil onDownloaded di sini: DownloadManager
        // berjalan async — file belum ada saat enqueue. Notifikasi
        // "selesai" ditampilkan DownloadManager sendiri.
        toast("Download dimulai: $filename")
    }

    /**
     * Teruskan hasil `onRequestPermissionsResult` Activity ke sini.
     * Mengembalikan true bila request code ini yang ditangani.
     * Melanjutkan download http(s) yang tertunda (API ≤ 28).
     */
    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray): Boolean {
        if (requestCode != REQUEST_CODE_STORAGE) return false
        val pending = pendingDownload
        pendingDownload = null
        if (pending == null) return true
        if (grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            val filename = DownloadSaver.sanitizeFilename(
                URLUtil.guessFileName(pending.url, pending.contentDisposition, pending.mimeType),
                pending.mimeType ?: "application/octet-stream",
            )
            enqueueHttpDownload(
                appContext, pending.url, pending.userAgent,
                pending.contentDisposition, pending.mimeType, filename,
            )
        } else {
            toast("Izin penyimpanan ditolak — download dibatalkan")
            onError("izin penyimpanan ditolak")
        }
        return true
    }

    // ------------------------------------------------------------------
    // Pembantu
    // ------------------------------------------------------------------

    private fun saveAndNotify(bytes: ByteArray, filename: String, mimeType: String) {
        val safeName = DownloadSaver.sanitizeFilename(filename, mimeType)
        val ok = DownloadSaver.saveBytesToDownloads(appContext, bytes, safeName, mimeType)
        if (ok) {
            toast("Download selesai: $safeName")
            mainHandler.post { onDownloaded(safeName) }
        } else {
            toast("Download gagal")
            onError("gagal menyimpan $safeName")
        }
    }

    private fun toast(message: String) {
        mainHandler.post {
            Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
        }
    }
}
