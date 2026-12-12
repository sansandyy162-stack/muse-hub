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
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebChromeClient.FileChooserParams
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
        DashboardStore.markOpened(this, slotId)
        BadgeHelper.syncBadge(this)
        // v1.0.6: auto-sleep — catat terakhir aktif + mulai sapuan
        // berkala (sesi ini dikecualikan sebagai foreground).
        DashboardStore.recordLastActive(this, slotId)
        if (autoSleepScheduler == null) {
            autoSleepScheduler = AutoSleep.Scheduler(applicationContext, foregroundSlotId = slotId)
        }
        autoSleepScheduler?.start()
    }

    override fun onPause() {
        super.onPause()
        if (resumeStartedAtMs > 0L) {
            val seconds = (System.currentTimeMillis() - resumeStartedAtMs) / 1000
            if (seconds > 0) DashboardStore.addSessionSeconds(this, slotId, seconds)
            resumeStartedAtMs = 0L
        }
        // v1.0.6: catat terakhir aktif + hentikan sapuan (activity lain
        // yang mengambil alih — scheduler-nya yang lanjut menyapu).
        DashboardStore.recordLastActive(this, slotId)
        autoSleepScheduler?.stop()
        // Flush cookie ke disk setiap kali sesi ditinggalkan, supaya
        // login tidak hilang kalau proses dimatikan Android.
        try { CookieManager.getInstance().flush() } catch (e: Exception) { /* abaikan */ }
    }

    override fun onDestroy() {
        try { unregisterReceiver(closeReceiver) } catch (e: Exception) { /* abaikan */ }
        try { unregisterReceiver(tokenCheckReceiver) } catch (e: Exception) { /* abaikan */ }
        try { unregisterReceiver(sessionChangeReceiver) } catch (e: Exception) { /* abaikan */ }
        // v1.0.5: cabut tanda sesi terbuka — tab akun ini hilang dari
        // bar tab di activity lain. WebView dihancurkan di bawah
        // (bebas RAM); data sesi (cookie, direktori WebView) tetap ada.
        if (::slotId.isInitialized && sessionMarkedOpen) {
            try { DashboardStore.markSessionClosed(this, slotId) } catch (e: Exception) { /* abaikan */ }
            sessionMarkedOpen = false
        }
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
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun configureChatWebView(webView: WebView) {
        if (attachedWebView === webView) return
        attachedWebView = webView
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
        }
        webView.webViewClient = ChatWebViewClient()
        webView.webChromeClient = ChatWebChromeClient()
        injectBridges(webView)
    }

    /**
     * Urutan inject di `onPageFinished` (audit §7.4, tanpa RELAY_JS):
     * ENTER_NEWLINE_JS → token → notify → download → identitas.
     * Dipanggil juga langsung sesudah [configureChatWebView] supaya
     * halaman yang sudah ter-load sebelum attach tetap ter-inject.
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

    private inner class ChatWebViewClient : WebViewClient() {
        /**
         * v1.0.34: link skema non-http(s) JANGAN dimuat di WebView —
         * WebView tidak mengenal skema itu (ERR_UNKNOWN_URL_SCHEME,
         * laporan user 12 Des 2026: whatsapp://hatch-link padahal WA
         * terpasang). Lempar ke aplikasi yang tepat lewat intent;
         * bila tidak ada penangan, toast dan jangan memuat apa pun.
         * URL lengkap TIDAK PERNAH dicatat (token di query bisa
         * bocor ke log) — hanya skema.
         */
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame) return false
            return handleExternalLink(view, request.url.toString())
        }

        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
            return handleExternalLink(view, url)
        }

        private fun handleExternalLink(view: WebView, url: String): Boolean {
            return when (val route = ExternalLinkRouter.route(url)) {
                ExternalLinkRouter.Route.LoadInWebView -> false
                is ExternalLinkRouter.Route.OpenExternal -> {
                    openExternal(view, route.url)
                    true
                }
                is ExternalLinkRouter.Route.OpenIntent -> {
                    openIntent(view, route)
                    true
                }
                ExternalLinkRouter.Route.Ignore -> true
            }
        }

        private fun openExternal(view: WebView, url: String) {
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
                view.context.startActivity(intent)
            } catch (e: Exception) {
                android.util.Log.w("ExternalLink", "gagal membuka link skema=$scheme")
                toastNoHandler()
            }
        }

        private fun openIntent(view: WebView, route: ExternalLinkRouter.Route.OpenIntent) {
            try {
                val intent = Intent.parseUri(route.url, Intent.URI_INTENT_SCHEME).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                view.context.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                // Intent tidak bisa di-resolve — pakai fallback URL
                // http(s) bila ada; kalau tidak, toast.
                val fallback = route.fallbackUrl
                if (fallback != null) {
                    view.loadUrl(fallback)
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

    /** WebChromeClient: hanya untuk pemilih file (tombol + di chat). */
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
