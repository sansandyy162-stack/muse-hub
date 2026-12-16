package com.masdien.musehub.ui.chat

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebChromeClient.FileChooserParams
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.masdien.musehub.BuildConfig
import com.masdien.musehub.MainActivity
import com.masdien.musehub.core.AccountRegistry
import com.masdien.musehub.core.AccountStore
import com.masdien.musehub.core.AutoSleep
import com.masdien.musehub.core.BadgeHelper
import com.masdien.musehub.core.DownloadBridge
import com.masdien.musehub.core.DownloadJs
import com.masdien.musehub.core.ExternalLinkRouter
import com.masdien.musehub.core.FilePermissionHelper
import com.masdien.musehub.core.LoginAutofillJs
import com.masdien.musehub.core.MuseAccountBridge
import com.masdien.musehub.core.NotifyBridge
import com.masdien.musehub.core.NotifyJs
import com.masdien.musehub.core.SessionProbe
import com.masdien.musehub.core.TokenBridge
import com.masdien.musehub.core.TokenProvider
import com.masdien.musehub.core.proxy.ProxyRuntime
import com.masdien.musehub.core.proxy.ProxySettingsStore
import com.masdien.musehub.core.store.DashboardStore
import com.masdien.musehub.ui.dashboard.loadDashboardAccounts
import com.masdien.musehub.ui.dashboard.loadLightAccounts
import com.masdien.musehub.ui.theme.MuseHubTheme

/**
 * Activity chat per akun — SATU activity = SATU akun = SATU proses
 * `:acc_*` (audit §4.1, §4.5, §7.4). WebView di dalam [ChatScreen]
 * berjalan di proses ini, jadi suffix data dir (`acc_<id>`, dipasang
 * di [com.masdien.musehub.MuseHubApp.onCreate]) sudah aktif sebelum
 * WebView pertama dibuat.
 *
 * Integrasi v1 (selesai): [TokenBridge], [NotifyBridge],
 * [DownloadBridge], [MuseAccountBridge] terpasang dengan API final
 * masing-masing pekerja; [ChatScreen] memanggil [configureChatWebView]
 * langsung dari factory WebView-nya (tanpa jembatan retry).
 *
 * LARANGAN: tidak ada kode relay apa pun di file ini (RelayLogic,
 * RELAY_JS, RelayBridge, controller relay) — relay v1 TIDAK ada.
 */
open class ChatActivity : ComponentActivity() {

    companion object {
        /** Extra intent: id slot akun, mis. "acc_dhy". */
        const val EXTRA_SLOT_ID = "slotId"

        /** Intent ke activity akun [slotId] (bawa ke depan bila sudah jalan). */
        fun intentFor(context: Context, slotId: String): Intent {
            val slot = AccountRegistry.slotById(slotId)
                ?: AccountRegistry.slotForAccount(slotId)
            val activityClass = slot?.activity ?: ChatDhyActivity::class.java
            return Intent(context, activityClass).apply {
                putExtra(EXTRA_SLOT_ID, slot?.id ?: slotId)
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
        }

        /**
         * Enter = baris baru (audit §7.4, ENTER_NEWLINE_JS v0.14):
         * listener `keydown` capture-phase; hanya Enter tanpa modifier
         * di `textarea`/`contentEditable`; hanya event ASLI keyboard
         * (`e.isTrusted`) — event sintetis JANGAN dicegat, harus sampai
         * ke handler kirim muse.ai. Sisipkan via
         * `document.execCommand('insertText', false, '\n')`, fallback
         * `setRangeText` + dispatch event `input` (bubbles).
         */
        const val ENTER_NEWLINE_JS = """(function(){if(window.__museEnterNewline)return;window.__museEnterNewline=true;document.addEventListener('keydown',function(e){if(e.key!=='Enter'||e.shiftKey||e.ctrlKey||e.altKey||e.metaKey)return;if(!e.isTrusted)return;var t=e.target;if(!t)return;var editable=t.tagName==='TEXTAREA'||t.isContentEditable;if(!editable)return;e.preventDefault();e.stopPropagation();try{if(document.execCommand('insertText',false,'\n'))return;}catch(err){}try{if(typeof t.setRangeText==='function'){var s=t.selectionStart,en=t.selectionEnd;t.setRangeText('\n',s,en,'end');t.dispatchEvent(new Event('input',{bubbles:true}));}}catch(err2){}},true);})();"""

        /** Nama prefs tema (dibagi dengan MainActivity). */
        const val THEME_PREFS = "muse_hub_prefs"
        const val KEY_DARK_THEME = "dark_theme"
    }

    protected lateinit var slotId: String
        private set

    private var attachedWebView: WebView? = null
    private var resumeStartedAtMs: Long = 0L

    /** Pemicu muat ulang daftar tab (naik tiap ada sesi buka/tutup, v1.0.5). */
    private val accountsRefreshTick = mutableStateOf(0)

    /** True bila sesi ini sudah ditandai terbuka di DashboardStore. */
    private var sessionMarkedOpen = false

    /** Sapuan auto-sleep selagi sesi ini di foreground (v1.0.6). */
    private var autoSleepScheduler: AutoSleep.Scheduler? = null

    // Bridge — dibuat sekali, inject diulang tiap halaman.
    private var tokenBridge: TokenBridge? = null
    private var notifyBridge: NotifyBridge? = null
    private var downloadBridge: DownloadBridge? = null
    private var accountBridge: MuseAccountBridge? = null

    private val closeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != SessionProbe.ACTION_CLOSE_SESSION) return
            val closeAll = intent.getBooleanExtra(SessionProbe.EXTRA_CLOSE_ALL, false)
            val target = intent.getStringExtra(SessionProbe.EXTRA_SLOT_ID)
            if (closeAll || target == slotId) finish()
        }
    }

    /** Dashboard meminta cek token (TokenProvider.refreshAll). */
    private val tokenCheckReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != TokenProvider.ACTION_REQUEST_TOKEN_CHECK) return
            val target = intent.getStringExtra("slotId")
            if (target == null || target == slotId) tokenBridge?.requestTokenCheck()
        }
    }

    /** Ada sesi dibuka/ditutup (tombol × di tab) → muat ulang daftar tab (v1.0.5). */
    private val sessionChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != DashboardStore.ACTION_DASHBOARD_CHANGED) return
            if (intent.getStringExtra(DashboardStore.EXTRA_KIND) != DashboardStore.KIND_SESSION) return
            accountsRefreshTick.value++
        }
    }

    /**
     * Halaman awal muse.ai sudah dimuat/ditangani (v1.0.36 gerbang
     * proxy). False selagi muat ditahan gerbang proxy atau halaman
     * error proxy yang tampil — supaya perubahan setting bisa
     * memuat muse.ai begitu gerbang terbuka.
     */
    private var initialPageHandled = false

    /** Throttle toast error proxy (jangan spam tiap error jaringan). */
    private var lastProxyErrorToastAtMs = 0L

    /**
     * Setting proxy berubah (disimpan dari Setting, proses utama) —
     * v1.0.36. Baca ulang + pasang ulang override di proses ini.
     * Bila halaman awal masih ditahan gerbang, muat muse.ai begitu
     * gerbang terbuka. Bila halaman sudah jalan, override baru
     * berlaku untuk koneksi berikutnya; koneksi yang sudah terbentuk
     * bisa tetap di jalur lama, jadi user diberi tahu untuk membuka
     * ulang tab supaya berlaku penuh.
     */
    private val proxyChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ProxySettingsStore.ACTION_PROXY_CHANGED &&
                intent?.action != com.masdien.musehub.core.vpn.VpnStateStore.ACTION_VPN_CHANGED
            ) return
            ProxyRuntime.reload()
            when (ProxyRuntime.webViewGate()) {
                ProxyRuntime.WebViewGate.ALLOWED_DIRECT,
                ProxyRuntime.WebViewGate.ALLOWED_PROXY -> {
                    if (!initialPageHandled) {
                        initialPageHandled = true
                        attachedWebView?.loadUrl("https://muse.ai")
                    } else {
                        toastProxyChanged()
                    }
                }
                ProxyRuntime.WebViewGate.PENDING -> {
                    ProxyRuntime.applyWebViewOverride { gate -> onProxyGateResolved(gate) }
                    if (initialPageHandled) toastProxyChanged()
                }
                ProxyRuntime.WebViewGate.BLOCKED_UNSUPPORTED,
                ProxyRuntime.WebViewGate.BLOCKED_INVALID -> {
                    if (!initialPageHandled) {
                        attachedWebView?.let { showProxyBlockedPage(it) }
                    } else {
                        toastProxyChanged()
                    }
                }
            }
        }
    }

    private fun toastProxyChanged() {
        Toast.makeText(
            this,
            "Setting proxy berubah — tutup & buka ulang tab ini supaya berlaku penuh.",
            Toast.LENGTH_LONG,
        ).show()
    }

    /** Gerbang proxy selesai dipasang (callback main thread). */
    private fun onProxyGateResolved(gate: ProxyRuntime.WebViewGate) {
        if (initialPageHandled) return
        when (gate) {
            ProxyRuntime.WebViewGate.ALLOWED_DIRECT,
            ProxyRuntime.WebViewGate.ALLOWED_PROXY -> {
                initialPageHandled = true
                attachedWebView?.loadUrl("https://muse.ai")
            }
            ProxyRuntime.WebViewGate.PENDING -> {
                // Masih memasang (setting berubah di tengah) — dorong lagi.
                ProxyRuntime.applyWebViewOverride { onProxyGateResolved(it) }
            }
            ProxyRuntime.WebViewGate.BLOCKED_UNSUPPORTED,
            ProxyRuntime.WebViewGate.BLOCKED_INVALID -> {
                attachedWebView?.let { showProxyBlockedPage(it) }
            }
        }
    }

    /**
     * Halaman error proxy (v1.0.36): proxy aktif tapi tidak bisa
     * diterapkan — tab DIBLOKIR daripada memuat muse.ai lewat
     * koneksi langsung (IP asli bocor tanpa user tahu).
     */
    private fun showProxyBlockedPage(webView: WebView) {
        val reason = ProxyRuntime.blockReason()
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val html = """
            <!DOCTYPE html>
            <html><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            </head>
            <body style="font-family:sans-serif;padding:24px;line-height:1.5">
            <h2>Proxy aktif, tab diblokir</h2>
            <p>$reason</p>
            <p>Selama proxy aktif, aplikasi tidak akan memakai koneksi
            langsung — supaya lokasi IP tidak bocor tanpa kamu tahu.</p>
            </body></html>
        """.trimIndent()
        webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    /** Pemilih file WebView (tombol + attach di chat, audit §7.4). */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uris = if (result.resultCode == Activity.RESULT_OK) {
                FileChooserParams.parseResult(result.resultCode, result.data)
            } else {
                null
            }
            fileChooserCallback?.onReceiveValue(uris)
            fileChooserCallback = null
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // v1.0.10: catat crash terakhir per proses — dialog crash
        // v1.0.9 tampil di atas WebView (proses :acc_*), jadi jejak
        // dari proses akun juga harus tertangkap, bukan hanya proses
        // utama. Pasang di sini + MainActivity.onCreate.
        com.masdien.musehub.core.CrashLog.install(this)

        // WebView debugging HANYA di build diagnostic — rilis tidak
        // pernah menyalakannya (sesi login bisa diinspeksi via adb).
        if (BuildConfig.DIAGNOSTIC) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        val requested = intent.getStringExtra(EXTRA_SLOT_ID).orEmpty()
        val slot = AccountRegistry.slotById(requested)
            ?: AccountRegistry.slotForAccount(requested)
        if (slot == null) {
            // Slot tidak dikenal — tidak ada sesi yang bisa dibuka.
            finish()
            return
        }
        slotId = slot.id

        // v1.0.5: tandai sesi ini terbuka — tab-nya tampil di bar tab
        // semua activity akun. Dicabut di onDestroy (tombol × / keluar).
        DashboardStore.markSessionOpen(this, slotId)
        sessionMarkedOpen = true

        tokenBridge = TokenBridge(
            this,
            slotId,
            isForeground = { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
        ) { /* token baru: dashboard baca via DashboardStore */ }
        notifyBridge = NotifyBridge(
            this,
            slotId,
            isForeground = { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
        ) { /* balasan selesai saat foreground: tidak ada aksi UI tambahan */ }
        downloadBridge = DownloadBridge(
            this,
            onDownloaded = { /* daftar file di-refresh saat File Download dibuka */ },
            onError = { /* toast sudah ditampilkan bridge */ },
        )
        accountBridge = MuseAccountBridge(this, slotId)

        ContextCompat.registerReceiver(
            this,
            closeReceiver,
            IntentFilter(SessionProbe.ACTION_CLOSE_SESSION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            tokenCheckReceiver,
            IntentFilter(TokenProvider.ACTION_REQUEST_TOKEN_CHECK),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            sessionChangeReceiver,
            IntentFilter(DashboardStore.ACTION_DASHBOARD_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            proxyChangeReceiver,
            IntentFilter(ProxySettingsStore.ACTION_PROXY_CHANGED).apply {
                addAction(com.masdien.musehub.core.vpn.VpnStateStore.ACTION_VPN_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // Back: WebView bisa kembali → goBack, kalau tidak → keluar.
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val webView = attachedWebView
                    if (webView?.canGoBack() == true) {
                        webView.goBack()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            },
        )

        val darkTheme = getSharedPreferences(THEME_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DARK_THEME, true)

        setContent {
            // Daftar tab ringan sinkron (v1.0.4): nama + warna aksen dari
            // AccountStore — tab langsung tampil dari detik pertama.
            // v1.0.5: HANYA sesi yang sedang terbuka (onlyOpenSessions).
            // LaunchedEffect sesudahnya memuat daftar lengkap
            // (token, unread, bitmap avatar) dan mengganti state; ikut
            // dimuat ulang tiap ada sesi buka/tutup (accountsRefreshTick).
            val accountsTick by accountsRefreshTick
            var accounts by androidx.compose.runtime.remember {
                androidx.compose.runtime.mutableStateOf(loadLightAccounts(this@ChatActivity, onlyOpenSessions = true))
            }
            androidx.compose.runtime.LaunchedEffect(accountsTick) {
                accounts = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    loadDashboardAccounts(this@ChatActivity, onlyOpenSessions = true)
                }
            }
            MuseHubTheme(darkTheme = darkTheme) {
                ChatScreen(
                    accountId = slotId,
                    accounts = accounts,
                    onWebViewCreated = { webView -> configureChatWebView(webView) },
                    onSelectAccount = { account ->
                        // Pindah tab: buka activity akun itu (atau bawa
                        // ke depan bila sudah jalan); activity ini tetap
                        // hidup di background. Tanpa animasi transisi
                        // (v1.0.4): pindah tab terasa seperti ganti tab
                        // browser, bukan buka halaman baru.
                        val target = AccountRegistry.slotForAccount(account.id)
                        if (target != null) {
                            startActivity(intentFor(this@ChatActivity, target.id))
                            this@ChatActivity.overridePendingTransition(0, 0)
                        }
                    },
                    // v1.0.5: tombol Home — intent eksplisit ke Dashboard
                    // (REORDER_TO_FRONT), BUKAN sekadar finish(), supaya
                    // selalu mendarat di Dashboard walau sesi dibuka
                    // dari notifikasi. Activity ini tetap hidup di
                    // background (sesi tidak ditutup).
                    onBackToDashboard = {
                        startActivity(
                            Intent(this@ChatActivity, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                            },
                        )
                    },
                    // v1.0.5: tombol × di tab — akhiri WebView/sesi akun
                    // itu (hemat RAM). Broadcast penutup yang sudah ada;
                    // activity target finish → onDestroy menghancurkan
                    // WebView-nya. TIDAK logout / hapus data: cookie
                    // sudah di-flush di onPause dan direktori data
                    // WebView tetap ada, jadi buka lagi dari Dashboard
                    // memulihkan sesi seperti biasa.
                    onTabClose = { account ->
                        SessionProbe.requestCloseSession(this@ChatActivity, account.id)
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Guard akun sudah dihapus (dari dashboard selagi sesi kebuka
        // di belakang) → tutup sesi ini.
        if (!AccountStore(this).hasAccount(slotId)) {
            finish()
            return
        }
        // v1.0.5: pastikan sesi ini ditandai terbuka (mis. bila onCreate
        // dilewati jalur restore yang tidak biasa).
        if (!sessionMarkedOpen) {
            DashboardStore.markSessionOpen(this, slotId)
            sessionMarkedOpen = true
        }
        resumeStartedAtMs = System.currentTimeMillis()
        // v1.0.35 (bug 3): bookkeeping sesi (tulis file JSON + kunci
        // lintas proses, bisa spin sampai ~150 ms bila diperebutkan)
        // JANGAN di main thread — jalur masuk akun tidak boleh
        // menunggu I/O disk. `markSessionOpen` di onCreate tetap
        // sinkron supaya tab akun ini langsung ada di bar tab.
        kotlin.concurrent.thread(name = "session-bookkeeping", start = true) {
            runCatching {
                DashboardStore.markOpened(this@ChatActivity, slotId)
                DashboardStore.recordLastActive(this@ChatActivity, slotId)
            }
        }
        BadgeHelper.syncBadge(this)
        if (autoSleepScheduler == null) {
            autoSleepScheduler = AutoSleep.Scheduler(applicationContext, foregroundSlotId = slotId)
        }
        autoSleepScheduler?.start()
    }

    override fun onPause() {
        super.onPause()
        if (resumeStartedAtMs > 0L) {
            val seconds = (System.currentTimeMillis() - resumeStartedAtMs) / 1000
            resumeStartedAtMs = 0L
            // v1.0.35 (bug 3): seperti onResume — tulis file di thread
            // latar, jangan tahan main thread saat sesi ditinggalkan.
            kotlin.concurrent.thread(name = "session-bookkeeping", start = true) {
                runCatching {
                    if (seconds > 0) {
                        DashboardStore.addSessionSeconds(this@ChatActivity, slotId, seconds)
                    }
                    DashboardStore.recordLastActive(this@ChatActivity, slotId)
                }
            }
        }
        // v1.0.6: hentikan sapuan (activity lain yang mengambil alih
        // — scheduler-nya yang lanjut menyapu).
        autoSleepScheduler?.stop()
        // Flush cookie ke disk setiap kali sesi ditinggalkan, supaya
        // login tidak hilang kalau proses dimatikan Android.
        try { CookieManager.getInstance().flush() } catch (e: Exception) { /* abaikan */ }
    }

    override fun onDestroy() {
        try { unregisterReceiver(closeReceiver) } catch (e: Exception) { /* abaikan */ }
        try { unregisterReceiver(tokenCheckReceiver) } catch (e: Exception) { /* abaikan */ }
        try { unregisterReceiver(sessionChangeReceiver) } catch (e: Exception) { /* abaikan */ }
        try { unregisterReceiver(proxyChangeReceiver) } catch (e: Exception) { /* abaikan */ }
        // v1.0.5: cabut tanda sesi terbuka — tab akun ini hilang dari
        // bar tab di activity lain. WebView dihancurkan di bawah
        // (bebas RAM); data sesi (cookie, direktori WebView) tetap ada.
        if (::slotId.isInitialized && sessionMarkedOpen) {
            try { DashboardStore.markSessionClosed(this, slotId) } catch (e: Exception) { /* abaikan */ }
            sessionMarkedOpen = false
        }
        try { destroyPopup() } catch (e: Exception) { /* abaikan */ }
        try { attachedWebView?.destroy() } catch (e: Exception) { /* abaikan */ }
        attachedWebView = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Teruskan ke bridge download (download http(s) tertunda API ≤ 28)
        // dan ke helper izin file (scan Downloads).
        if (downloadBridge?.onRequestPermissionsResult(requestCode, grantResults) == true) return
        FilePermissionHelper.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    // ------------------------------------------------------------------
    // WebView: setting + inject (urutan audit §7.4)
    // ------------------------------------------------------------------

    /**
     * Pasang setting + client + bridge ke WebView akun ini.
     * Dipanggil LANGSUNG dari factory WebView [ChatScreen] (hook
     * `onWebViewCreated`), sebelum `loadUrl` — jadi tidak ada race
     * timing seperti jembatan pencarian-view sebelumnya.
     *
     * Return true = ChatScreen boleh `loadUrl` muse.ai sekarang.
     * Return false (v1.0.36 gerbang proxy) = muat ditahan:
     * override proxy sedang dipasang (halaman dimuat dari callback
     * [onProxyGateResolved]) atau proxy aktif tapi tidak bisa
     * diterapkan (halaman error proxy ditampilkan di sini) — dalam
     * kedua kasus muse.ai TIDAK dimuat lewat koneksi langsung.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun configureChatWebView(webView: WebView): Boolean {
        if (attachedWebView === webView) return initialPageHandled
        attachedWebView = webView
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // v1.0.35 (bug 4): izinkan halaman membuka jendela baru
            // (window.open / target=_blank — dipakai tombol connect
            // seperti "Buka WhatsApp"); tanpa ini ketukan itu diam
            // saja. URL jendela baru ditangkap onCreateWindow di
            // bawah dan di-route seperti navigasi biasa.
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
        }
        webView.webViewClient = ChatWebViewClient()
        webView.webChromeClient = ChatWebChromeClient()
        // v1.0.35 (bug 3): di sini HANYA daftarkan interface bridge —
        // JANGAN evaluasi JS apa pun di halaman kosong sebelum
        // loadUrl (TOKEN_JS ~1350 baris + bridge lain dievaluasi
        // sia-sia di about:blank, lalu diulang lagi di onPageFinished
        // untuk dokumen muse.ai yang sebenarnya).
        registerBridges(webView)

        // v1.0.36: gerbang proxy — baca setting segar dari disk
        // (bisa berubah selagi proses ini hidup di background),
        // lalu putuskan boleh muat sekarang atau ditahan.
        ProxyRuntime.reload()
        return when (ProxyRuntime.webViewGate()) {
            ProxyRuntime.WebViewGate.ALLOWED_DIRECT,
            ProxyRuntime.WebViewGate.ALLOWED_PROXY -> {
                initialPageHandled = true
                true
            }
            ProxyRuntime.WebViewGate.PENDING -> {
                ProxyRuntime.applyWebViewOverride { gate -> onProxyGateResolved(gate) }
                false
            }
            ProxyRuntime.WebViewGate.BLOCKED_UNSUPPORTED,
            ProxyRuntime.WebViewGate.BLOCKED_INVALID -> {
                showProxyBlockedPage(webView)
                false
            }
        }
    }

    /**
     * Daftarkan interface bridge saja (tanpa evaluasi JS) — dipakai
     * [configureChatWebView] sebelum halaman dimuat (v1.0.35, bug 3:
     * evaluasi JS di about:blank adalah kerja sia-sia di jalur masuk
     * akun). Evaluasi JS-nya tetap di [injectBridges] saat
     * `onPageFinished`. `TokenBridge.registerOnly` mendaftarkan
     * `MuseTokenBridge` tanpa mengevaluasi TOKEN_JS; bridge lain
     * memang hanya mendaftarkan interface di `inject()`-nya.
     */
    private fun registerBridges(webView: WebView) {
        tokenBridge?.registerOnly(webView)
        notifyBridge?.inject(webView)
        downloadBridge?.inject(webView)
        accountBridge?.inject(webView)
    }

    /**
     * Urutan inject di `onPageFinished` (audit §7.4, tanpa RELAY_JS):
     * ENTER_NEWLINE_JS → token → notify → download → identitas.
     * Sejak v1.0.35 HANYA dipanggil dari `onPageFinished` —
     * [configureChatWebView] hanya mendaftarkan interface lewat
     * [registerBridges] (evaluasi JS di about:blank sebelum loadUrl
     * adalah kerja sia-sia di jalur masuk akun, bug 3).
     *
     * Catatan: `TokenBridge.inject` mendaftarkan interface + mengevaluasi
     * TOKEN_JS sendiri. `NotifyBridge`/`DownloadBridge`/`MuseAccountBridge`
     * hanya mendaftarkan interface di `inject()` — JS-nya dievaluasi
     * di sini (guard sekali per dokumen di masing-masing JS).
     */
    private fun injectBridges(webView: WebView) {
        webView.evaluateJavascript(ENTER_NEWLINE_JS, null)
        tokenBridge?.inject(webView)
        notifyBridge?.inject(webView)
        webView.evaluateJavascript(NotifyJs.NOTIFY_JS, null)
        downloadBridge?.inject(webView)
        webView.evaluateJavascript(DownloadJs.DOWNLOAD_BRIDGE_JS, null)
        accountBridge?.inject(webView)
    }

    // ------------------------------------------------------------------
    // Routing link keluar WebView (v1.0.34 + v1.0.35, bug 4) — dipakai
    // ChatWebViewClient DAN jendela popup (onCreateWindow): satu
    // implementasi untuk semua jalur link keluar.
    // ------------------------------------------------------------------

    /**
     * Route satu URL: false = muat di WebView; true = sudah ditangani
     * (intent dilempar / diabaikan). URL lengkap TIDAK PERNAH dicatat
     * (token di query bisa bocor ke log) — hanya skema.
     */
    private fun handleExternalLink(url: String): Boolean {
        return when (val route = ExternalLinkRouter.route(url)) {
            ExternalLinkRouter.Route.LoadInWebView -> false
            is ExternalLinkRouter.Route.OpenExternal -> {
                openExternal(route.url)
                true
            }
            is ExternalLinkRouter.Route.OpenIntent -> {
                openIntent(route)
                true
            }
            ExternalLinkRouter.Route.Ignore -> true
        }
    }

    private fun openExternal(url: String) {
        val scheme = ExternalLinkRouter.schemeOf(url)
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            // SENGAJA tanpa resolveActivity: sejak Android 11,
            // resolveActivity difilter aturan package-visibility
            // dan bisa mengembalikan null padahal aplikasinya ada.
            // startActivity tidak difilter — bila tidak ada
            // penangan, ActivityNotFoundException yang bicara.
            startActivity(intent)
        } catch (e: Exception) {
            android.util.Log.w("ExternalLink", "gagal membuka link skema=$scheme")
            toastNoHandler()
        }
    }

    private fun openIntent(route: ExternalLinkRouter.Route.OpenIntent) {
        try {
            val intent = Intent.parseUri(route.url, Intent.URI_INTENT_SCHEME).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            // Intent tidak bisa di-resolve — pakai fallback URL
            // http(s) bila ada; kalau tidak, toast.
            val fallback = route.fallbackUrl
            if (fallback != null) {
                attachedWebView?.loadUrl(fallback)
            } else {
                toastNoHandler()
            }
        } catch (e: Exception) {
            android.util.Log.w("ExternalLink", "intent tidak valid")
            toastNoHandler()
        }
    }

    private fun toastNoHandler() {
        Toast.makeText(
            this@ChatActivity,
            "Tidak ada aplikasi yang bisa membuka link ini",
            Toast.LENGTH_SHORT,
        ).show()
    }

    private inner class ChatWebViewClient : WebViewClient() {
        /**
         * v1.0.34: link skema non-http(s) JANGAN dimuat di WebView —
         * WebView tidak mengenal skema itu (ERR_UNKNOWN_URL_SCHEME,
         * laporan user 12 Des 2026: whatsapp://hatch-link padahal WA
         * terpasang). Lempar ke aplikasi yang tepat lewat intent;
         * bila tidak ada penangan, toast dan jangan memuat apa pun.
         * URL lengkap TIDAK PERNAH dicatat (token di query bisa
         * bocor ke log) — hanya skema.
         *
         * v1.0.35 (bug 4): gate `isForMainFrame` DICABUT untuk skema
         * non-http(s) — deep-link yang dipicu iframe tersembunyi
         * (pola umum pemicu skema kustom) sebelumnya lolos begitu
         * saja dan gagal di dalam iframe tanpa intent apa pun.
         * http(s)/about:/blob: tetap dimuat (di frame-nya sendiri).
         */
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            if (!ExternalLinkRouter.shouldInterceptSubframe(url) && !request.isForMainFrame) {
                return false
            }
            return handleExternalLink(url)
        }

        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
            return handleExternalLink(url)
        }

        /**
         * v1.0.35 (bug 4): jaring pengaman — bila WebView TETAP
         * mencoba memuat URL skema tak dikenal (rantai redirect /
         * jalur yang lolos dari shouldOverrideUrlLoading), tangkap
         * ERR_UNKNOWN_URL_SCHEME dan lempar intent seperti biasa
         * daripada menampilkan halaman error. Hanya untuk error
         * skema; error http(s) lain (mis. tanpa internet) dibiarkan
         * apa adanya.
         */
        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            super.onReceivedError(view, request, error)
            // v1.0.36: proxy aktif + error jaringan di frame utama
            // (proxy mati/menolak auth → tunnel gagal) — beri tahu
            // user penyebabnya, jangan cuma halaman error generik
            // WebView. Aplikasi TIDAK jatuh ke koneksi langsung.
            if (request.isForMainFrame && ProxyRuntime.isProxyEnabled() &&
                error.errorCode in setOf(
                    ERROR_CONNECT,
                    ERROR_TIMEOUT,
                    ERROR_HOST_LOOKUP,
                    ERROR_IO,
                )
            ) {
                val now = System.currentTimeMillis()
                if (now - lastProxyErrorToastAtMs > 10_000) {
                    lastProxyErrorToastAtMs = now
                    Toast.makeText(
                        this@ChatActivity,
                        "Proxy tidak terjangkau atau menolak koneksi — " +
                            "periksa server proxy dan setting proxy, " +
                            "atau matikan proxy di Setting.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            // ERR_UNKNOWN_URL_SCHEME dipetakan WebView ke
            // ERROR_UNSUPPORTED_SCHEME (-10) — tidak ada konstanta
            // ERROR_UNKNOWN_URL_SCHEME di WebViewClient.
            if (error.errorCode != ERROR_UNSUPPORTED_SCHEME) {
                return
            }
            val url = request.url.toString()
            if (ExternalLinkRouter.schemeOf(url) in setOf("http", "https", "", "about", "blob")) {
                return
            }
            handleExternalLink(url)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            // Status login TERAKHIR DIKETAHUI (heuristik URL saja —
            // bukan cek live; tidak ada WebView yang dibangunkan di
            // background). URL login/auth → belum login.
            val u = url.orEmpty().lowercase()
            val isLoginPage = u.contains("login") || u.contains("signin") ||
                u.contains("sign-in") || u.contains("/auth")
            DashboardStore.setLoggedIn(this@ChatActivity, slotId, !isLoginPage)
            // v1.0.31: catat waktu muat halaman untuk keputusan reload
            // segar sebelum cek token (bundle basi) + cek ulang token
            // bila reload segar sedang menunggu.
            tokenBridge?.notePageLoaded()
            // Auto-fill email login (v1.0.3): hanya di halaman login dan
            // bila email tersimpan untuk slot ini (dialog tambah akun).
            // JS-nya defensif — kalau field/tombol tidak ketemu, halaman
            // dibiarkan untuk input manual. Kode OTP tetap diketik
            // manual user.
            if (isLoginPage) {
                val email = AccountStore(this@ChatActivity).getEmail(slotId)
                if (email.isNotBlank()) {
                    try {
                        view.evaluateJavascript(LoginAutofillJs.build(email), null)
                    } catch (e: Exception) {
                        // Abaikan — login manual tetap bisa jalan.
                    }
                }
            }
            injectBridges(view)
        }
    }

    /** WebView sementara untuk jendela baru (onCreateWindow, v1.0.35) — dihancurkan sesudah URL-nya di-route. */
    private var pendingPopupWebView: WebView? = null

    /** WebChromeClient: pemilih file (tombol + di chat) + jendela baru (v1.0.35, bug 4). */
    private inner class ChatWebChromeClient : WebChromeClient() {
        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean {
            fileChooserCallback?.onReceiveValue(null)
            fileChooserCallback = filePathCallback
            return try {
                val intent = fileChooserParams.createIntent().apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                fileChooserLauncher.launch(intent)
                true
            } catch (e: Exception) {
                fileChooserCallback = null
                false
            }
        }

        /**
         * v1.0.35 (bug 4): halaman membuka jendela baru
         * (`window.open` / `target="_blank"` — dipakai tombol connect
         * seperti "Buka WhatsApp"). Tanpa ini, WebView diam saja dan
         * user mengira connect "gagal terus". Jendela sementara
         * dibuat hanya untuk menangkap URL-nya: http(s) dimuat di
         * WebView akun utama, skema lain dilempar intent seperti
         * navigasi biasa, lalu jendela sementara dihancurkan.
         */
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            val popup = WebView(view.context).apply {
                settings.javaScriptEnabled = true
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView,
                        request: WebResourceRequest,
                    ): Boolean {
                        val url = request.url.toString()
                        return if (ExternalLinkRouter.route(url) ==
                            ExternalLinkRouter.Route.LoadInWebView
                        ) {
                            attachedWebView?.loadUrl(url)
                            destroyPopup()
                            true
                        } else {
                            handleExternalLink(url)
                            destroyPopup()
                            true
                        }
                    }

                    @Suppress("DEPRECATION")
                    override fun shouldOverrideUrlLoading(v: WebView, url: String): Boolean {
                        return if (ExternalLinkRouter.route(url) ==
                            ExternalLinkRouter.Route.LoadInWebView
                        ) {
                            attachedWebView?.loadUrl(url)
                            destroyPopup()
                            true
                        } else {
                            handleExternalLink(url)
                            destroyPopup()
                            true
                        }
                    }

                    override fun onPageFinished(v: WebView, url: String?) {
                        // Bila shouldOverrideUrlLoading tidak dipanggil
                        // (mis. about:blank → redirect), pindahkan URL
                        // http(s) ke WebView utama lalu hancurkan popup.
                        val u = url.orEmpty()
                        if (u.startsWith("http://") || u.startsWith("https://")) {
                            attachedWebView?.loadUrl(u)
                        }
                        destroyPopup()
                    }
                }
            }
            pendingPopupWebView = popup
            (resultMsg.obj as? WebView.WebViewTransport)?.webView = popup
            resultMsg.sendToTarget()
            return true
        }
    }

    /** Hancurkan jendela popup sementara sesudah URL-nya di-route (v1.0.35, bug 4). */
    private fun destroyPopup() {
        val popup = pendingPopupWebView ?: return
        pendingPopupWebView = null
        try {
            popup.stopLoading()
        } catch (e: Exception) {
            // Abaikan.
        }
        try {
            popup.destroy()
        } catch (e: Exception) {
            // Abaikan.
        }
    }

}

// ----------------------------------------------------------------------
// Satu subclass satu baris per slot — nama class HARUS cocok dengan
// yang dideklarasikan di AndroidManifest.xml (audit §4.1/§4.3).
// ----------------------------------------------------------------------
class ChatDhyActivity : ChatActivity()
class ChatElioActivity : ChatActivity()
class ChatMyonActivity : ChatActivity()
class ChatAcc04Activity : ChatActivity()
class ChatAcc05Activity : ChatActivity()
class ChatAcc06Activity : ChatActivity()
class ChatAcc07Activity : ChatActivity()
class ChatAcc08Activity : ChatActivity()
class ChatAcc09Activity : ChatActivity()
class ChatAcc10Activity : ChatActivity()
