package com.masdien.musehub.core.proxy

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URL
import java.util.concurrent.Executor

/**
 * Runtime proxy per proses (v1.0.36).
 *
 * Satu instance per proses (proses utama + tiap `:acc_*`):
 * - membaca setting global dari [ProxySettingsStore] (file bersama),
 * - menjalankan [LocalProxyForwarder] di proses ini bila proxy aktif,
 * - memasang override proxy WebView (`ProxyController` AndroidX
 *   WebKit — berlaku per proses, jadi di proses akun hanya akun itu
 *   yang terpengaruh; proses utama tidak pernah membuat WebView dan
 *   tidak memasang override),
 * - menyediakan jalur jaringan native yang SELALU konsisten dengan
 *   setting: [proxySelector] untuk OkHttp dan [openConnection]
 *   untuk HttpURLConnection.
 *
 * Aturan anti-bocor (inti fitur ini): selama proxy AKTIF, tidak ada
 * jalur yang jatuh ke koneksi langsung. Bila penerus lokal gagal
 * jalan, jalur native diarahkan ke port mati (gagal terlihat:
 * connection refused) dan WebView diblokir dengan halaman error —
 * IP asli tidak pernah bocor diam-diam.
 */
object ProxyRuntime {

    /** Gerbang muat WebView akun berdasarkan keadaan proxy. */
    enum class WebViewGate {
        /** Proxy nonaktif — muat langsung seperti biasa. */
        ALLOWED_DIRECT,

        /** Proxy aktif dan override WebView sudah terpasang. */
        ALLOWED_PROXY,

        /** Override sedang dipasang (async) — tunda muat sampai selesai. */
        PENDING,

        /** Proxy aktif tapi provider WebView tidak mendukung override. */
        BLOCKED_UNSUPPORTED,

        /** Proxy aktif tapi konfigurasi tidak valid / penerus gagal. */
        BLOCKED_INVALID,
    }

    private val lock = Any()
    private var appContext: Context? = null
    private var accountProcess = false

    @Volatile
    private var settings: ProxySettings = ProxySettings.DISABLED

    private var forwarder: LocalProxyForwarder? = null
    private var forwarderFingerprint: String? = null
    private var forwarderError: String? = null

    private var overrideAppliedFingerprint: String? = null
    private var overrideApplying = false

    /** Callback yang menunggu pemasangan override selesai. */
    private val pendingOverrideCallbacks = mutableListOf<(WebViewGate) -> Unit>()

    /**
     * Inisialisasi per proses — dipanggil dari
     * [com.masdien.musehub.MuseHubApp.onCreate] di SEMUA proses.
     * [isAccountProcess] true hanya untuk proses `:acc_*` (satu-
     * satunya yang membuat WebView).
     */
    fun init(context: Context, isAccountProcess: Boolean) {
        synchronized(lock) {
            appContext = context.applicationContext
            accountProcess = isAccountProcess
        }
        reload()
    }

    /** Baca ulang setting dari disk + sesuaikan penerus/override. */
    fun reload() {
        val context = appContext ?: return
        val fresh = ProxySettingsStore.load(context)
        synchronized(lock) {
            settings = fresh
        }
        ensureForwarder()
        if (accountProcess) {
            applyWebViewOverride { /* keadaan dibaca lewat webViewGate() */ }
        }
    }

    fun currentSettings(): ProxySettings = settings

    fun isProxyEnabled(): Boolean = settings.enabled

    /** True bila provider WebView HP ini mendukung PROXY_OVERRIDE. */
    fun isProxyOverrideSupported(): Boolean = try {
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
    } catch (e: Exception) {
        false
    }

    // ------------------------------------------------------------------
    // Penerus lokal
    // ------------------------------------------------------------------

    /**
     * Pastikan penerus lokal sesuai setting sekarang. Dipanggil
     * sebelum jalur native/WebView dipakai; aman dipanggil berulang.
     */
    fun ensureForwarder() {
        synchronized(lock) {
            val current = settings
            if (!current.isUsable) {
                stopForwarderLocked()
                return
            }
            val fingerprint = current.fingerprint()
            if (forwarder?.isRunning == true && forwarderFingerprint == fingerprint) {
                return
            }
            stopForwarderLocked()
            val candidate = LocalProxyForwarder(current)
            try {
                candidate.start()
                forwarder = candidate
                forwarderFingerprint = fingerprint
                forwarderError = null
            } catch (e: IOException) {
                forwarder = null
                forwarderFingerprint = null
                forwarderError = "Penerus proxy lokal gagal jalan: ${e.message}"
            }
        }
    }

    private fun stopForwarderLocked() {
        forwarder?.stop()
        forwarder = null
        forwarderFingerprint = null
        // overrideAppliedFingerprint sengaja TIDAK dibersihkan di
        // sini: override lama menunjuk port penerus lama yang kini
        // mati → koneksi WebView gagal terlihat, bukan langsung.
        // applyWebViewOverride yang memutuskan pasang ulang/clear.
    }

    /** Port penerus lokal yang sedang jalan; -1 bila tidak jalan. */
    fun localForwarderPort(): Int = synchronized(lock) {
        if (forwarder?.isRunning == true) forwarder?.localPort ?: -1 else -1
    }

    // ------------------------------------------------------------------
    // Jalur jaringan native (OkHttp + HttpURLConnection)
    // ------------------------------------------------------------------

    /**
     * Proxy untuk jalur native: null = langsung (hanya saat proxy
     * NONAKTIF). Saat proxy aktif selalu mengembalikan proxy ke
     * penerus lokal — atau ke port mati bila penerus gagal jalan,
     * supaya kegagalan terlihat dan IP asli tidak bocor.
     */
    fun nativeProxy(): Proxy? {
        if (!settings.enabled) return null
        ensureForwarder()
        val port = localForwarderPort()
        val targetPort = if (port > 0) port else DEAD_PORT
        return Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", targetPort))
    }

    /**
     * [ProxySelector] dinamis untuk OkHttp: dibaca ulang tiap
     * koneksi, jadi ganti setting tidak perlu membangun ulang
     * client. Hanya SATU entri dikembalikan — OkHttp tidak punya
     * proxy cadangan untuk jatuh ke koneksi langsung.
     */
    fun proxySelector(): ProxySelector = selector

    private val selector = object : ProxySelector() {
        override fun select(uri: URI?): MutableList<Proxy> {
            val proxy = nativeProxy()
            return if (proxy != null) {
                mutableListOf(proxy)
            } else {
                mutableListOf(Proxy.NO_PROXY)
            }
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            // Sengaja kosong: kegagalan proxy harus terlihat sebagai
            // kegagalan request, bukan pemicu fallback diam-diam.
        }
    }

    /**
     * Buka [HttpURLConnection] yang konsisten dengan setting proxy
     * (lewat penerus lokal saat proxy aktif, langsung saat nonaktif).
     * Semua pemakai HttpURLConnection aplikasi wajib lewat sini.
     */
    @Throws(IOException::class)
    fun openConnection(url: String): HttpURLConnection {
        val proxy = nativeProxy()
        val connection = if (proxy != null) {
            URL(url).openConnection(proxy)
        } else {
            URL(url).openConnection()
        }
        return connection as HttpURLConnection
    }

    // ------------------------------------------------------------------
    // Override proxy WebView (hanya proses akun)
    // ------------------------------------------------------------------

    /**
     * Keadaan gerbang WebView SAAT INI (tanpa menunggu async).
     * Panggil [applyWebViewOverride] untuk mendorong PENDING →
     * ALLOWED_PROXY/BLOCKED_*.
     */
    fun webViewGate(): WebViewGate {
        val current = settings
        if (!current.enabled) return WebViewGate.ALLOWED_DIRECT
        if (current.validationErrors().isNotEmpty()) return WebViewGate.BLOCKED_INVALID
        ensureForwarder()
        if (localForwarderPort() <= 0) return WebViewGate.BLOCKED_INVALID
        if (!isProxyOverrideSupported()) return WebViewGate.BLOCKED_UNSUPPORTED
        return if (overrideAppliedFingerprint == current.fingerprint()) {
            WebViewGate.ALLOWED_PROXY
        } else {
            WebViewGate.PENDING
        }
    }

    /** Penjelasan blokir untuk halaman error WebView (tanpa kredensial). */
    fun blockReason(): String {
        val current = settings
        return when {
            current.validationErrors().isNotEmpty() ->
                "Setting proxy tidak valid: " +
                    current.validationErrors().joinToString(" ") +
                    " Perbaiki di Setting, atau matikan proxy untuk koneksi langsung."
            forwarderError != null ->
                "$forwarderError Matikan proxy di Setting untuk koneksi langsung."
            !isProxyOverrideSupported() ->
                "Provider WebView di HP ini tidak mendukung proxy override, " +
                    "jadi tab akun diblokir selama proxy aktif supaya IP asli " +
                    "tidak bocor. Matikan proxy di Setting untuk koneksi langsung."
            else -> "Proxy aktif tapi belum siap. Coba buka ulang tab ini."
        }
    }

    /**
     * Pasang/perbarui/cabut override proxy WebView sesuai setting.
     * [onDone] dipanggil di main thread dengan gerbang hasil akhir.
     * Di proses utama ini no-op (tidak ada WebView di sana).
     */
    fun applyWebViewOverride(onDone: (WebViewGate) -> Unit) {
        if (!accountProcess) {
            onDone(webViewGate())
            return
        }
        val current = settings
        val mainExecutor = Executor { runnable ->
            Handler(Looper.getMainLooper()).post(runnable)
        }
        if (!current.enabled) {
            synchronized(lock) {
                overrideAppliedFingerprint = null
                overrideApplying = false
            }
            if (isProxyOverrideSupported()) {
                try {
                    ProxyController.getInstance()
                        .clearProxyOverride(mainExecutor) {
                            onDone(WebViewGate.ALLOWED_DIRECT)
                        }
                } catch (e: Exception) {
                    onDone(WebViewGate.ALLOWED_DIRECT)
                }
            } else {
                onDone(WebViewGate.ALLOWED_DIRECT)
            }
            return
        }
        val gate = webViewGate()
        if (gate != WebViewGate.PENDING) {
            onDone(gate)
            return
        }
        synchronized(lock) {
            if (overrideApplying) {
                // Pemasangan sebelumnya masih jalan — antrekan
                // callback ini, dipanggil saat pemasangan selesai.
                pendingOverrideCallbacks += onDone
                return
            }
            overrideApplying = true
            pendingOverrideCallbacks += onDone
        }
        val port = localForwarderPort()
        val fingerprint = current.fingerprint()
        val config = ProxyConfig.Builder()
            .addProxyRule("http://127.0.0.1:$port")
            .addBypassRule("localhost")
            .addBypassRule("127.0.0.1")
            .build()
        try {
            ProxyController.getInstance().setProxyOverride(config, mainExecutor) {
                val callbacks: List<(WebViewGate) -> Unit>
                synchronized(lock) {
                    overrideApplying = false
                    // Hanya tandai terpasang bila setting tidak
                    // berubah selagi pemasangan berjalan.
                    if (settings.fingerprint() == fingerprint) {
                        overrideAppliedFingerprint = fingerprint
                    }
                    callbacks = pendingOverrideCallbacks.toList()
                    pendingOverrideCallbacks.clear()
                }
                val result = webViewGate()
                callbacks.forEach { it(result) }
                // Setting berubah selagi pemasangan: pasang ulang
                // dengan konfigurasi terbaru.
                if (result == WebViewGate.PENDING) {
                    applyWebViewOverride { /* pemanggil berikutnya memeriksa gerbang */ }
                }
            }
        } catch (e: Exception) {
            val callbacks: List<(WebViewGate) -> Unit>
            synchronized(lock) {
                overrideApplying = false
                callbacks = pendingOverrideCallbacks.toList()
                pendingOverrideCallbacks.clear()
            }
            callbacks.forEach { it(WebViewGate.BLOCKED_UNSUPPORTED) }
        }
    }

    /** Port mati untuk gagal-terlihat saat penerus tidak jalan. */
    private const val DEAD_PORT = 1
}
