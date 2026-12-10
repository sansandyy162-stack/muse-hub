package com.masdien.musehub

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.masdien.musehub.core.AccountStore
import com.masdien.musehub.core.AppUpdater
import com.masdien.musehub.core.AutoSleep
import com.masdien.musehub.core.RealFileRepository
import com.masdien.musehub.core.ServerActionTokenProvider
import com.masdien.musehub.core.CrashLog
import com.masdien.musehub.core.UpdateChecker
import com.masdien.musehub.core.relay.RelayRoomManager
import com.masdien.musehub.core.relay.RelayService
import com.masdien.musehub.core.store.DashboardStore
import com.masdien.musehub.model.Account
import com.masdien.musehub.ui.chat.ChatActivity
import com.masdien.musehub.ui.dashboard.DashboardScreen
import com.masdien.musehub.ui.dashboard.loadDashboardAccounts
import com.masdien.musehub.ui.diagnostic.NativeDiagnosticScreen
import com.masdien.musehub.ui.files.FileDownloadScreen
import com.masdien.musehub.ui.monitor.MonitorScreen
import com.masdien.musehub.ui.navigation.Routes
import com.masdien.musehub.ui.notifications.NotificationCenterScreen
import com.masdien.musehub.ui.relay.CreateRoomScreen
import com.masdien.musehub.ui.relay.RoomChatScreen
import com.masdien.musehub.ui.relay.RoomListScreen
import com.masdien.musehub.ui.settings.SettingsScreen
import com.masdien.musehub.ui.theme.MuseHubTheme
import com.masdien.musehub.ui.update.UpdateAvailableDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    /** Izin notifikasi (Android 13+): ditolak = tanpa notif, aplikasi tetap jalan. */
    private val requestNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* abaikan */ }

    /** Sapuan auto-sleep selagi dashboard di foreground (v1.0.6). */
    private var autoSleepScheduler: AutoSleep.Scheduler? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // v1.0.10: catat crash terakhir (tindak lanjut crash live saat
        // buat relay) — jejak diredaksi, dibaca dari RoomListScreen.
        CrashLog.install(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setContent { MuseHubRoot() }
    }

    override fun onResume() {
        super.onResume()
        // v1.0.6: auto-sleep berjalan selagi dashboard di foreground;
        // berhenti saat activity lain (chat) mengambil alih — scheduler
        // ChatActivity yang lanjut menyapu dari sana.
        if (autoSleepScheduler == null) {
            autoSleepScheduler = AutoSleep.Scheduler(applicationContext, foregroundSlotId = null)
        }
        autoSleepScheduler?.start()
        // v1.0.19: antrean pesan relay yang tertunda (mis. aplikasi
        // ditutup saat round berjalan) diproses saat aplikasi dibuka
        // lagi. Pengecekan dulu (hasAnyPending) supaya tidak ada
        // service foreground yang dinyalakan tanpa alasan bila
        // antrean kosong; drainQueue sendiri idempotent.
        kotlin.concurrent.thread(name = "relay-drain-check", start = true) {
            runCatching {
                val manager = RelayRoomManager.forContext(applicationContext)
                if (manager.hasAnyPending()) {
                    RelayService.drainQueue(applicationContext)
                }
            }
        }
    }

    override fun onPause() {
        autoSleepScheduler?.stop()
        super.onPause()
    }
}

/**
 * Root: tema (dark neon default, toggle di Setting, tersimpan di prefs
 * supaya ChatActivity di proses lain membaca tema yang sama) + footer
 * navigasi (v1.0.13, ganti drawer) + NavHost.
 *
 * Chat TIDAK lagi rute NavHost: tiap akun dibuka sebagai ChatActivity
 * terpisah di prosesnya sendiri (:acc_*), lewat
 * ChatActivity.intentFor(context, account.id).
 *
 * Daftar akun dibaca dari [AccountStore] + [DashboardStore] (bukan
 * DemoData) dan disegarkan saat kembali ke dashboard + saat ada
 * broadcast [DashboardStore.ACTION_DASHBOARD_CHANGED].
 */
@Composable
fun MuseHubRoot() {
    val context = LocalContext.current
    val activity = context as Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    var darkTheme by remember {
        mutableStateOf(
            context.getSharedPreferences(ChatActivity.THEME_PREFS, Context.MODE_PRIVATE)
                .getBoolean(ChatActivity.KEY_DARK_THEME, true),
        )
    }
    var accounts by remember { mutableStateOf(emptyList<Account>()) }

    // v1.0.6: ambang auto-sleep (menit; 0 = mati) — dibaca sekali saat
    // komposisi, ditulis tiap pilihan di Setting (dulu di drawer).
    var autoSleepMinutes by remember {
        mutableStateOf(DashboardStore.getAutoSleepMinutes(context))
    }

    // v1.0.13: toggle notifikasi update APK (Setting) — dibaca sekali
    // saat komposisi, ditulis tiap perubahan toggle.
    var updateNotificationsEnabled by remember {
        mutableStateOf(UpdateChecker.isUpdateNotificationsEnabled(context))
    }

    fun setDarkTheme(value: Boolean) {
        darkTheme = value
        context.getSharedPreferences(
            ChatActivity.THEME_PREFS,
            Context.MODE_PRIVATE,
        ).edit().putBoolean(ChatActivity.KEY_DARK_THEME, value).apply()
    }

    fun reloadAccounts() {
        scope.launch {
            accounts = withContext(Dispatchers.IO) { loadDashboardAccounts(context) }
        }
    }

    LaunchedEffect(Unit) { reloadAccounts() }

    // v1.0.17: cek update otomatis saat aplikasi dibuka — non-force
    // (cache 24 jam yang sudah ada di UpdateChecker) dan hanya bila
    // toggle notifikasi update menyala. Dialog muncul sekali per versi:
    // bila user menekan [Nanti], versi itu dicatat dan tidak ditampilkan
    // lagi sampai ada versi yang lebih baru. Toggle mati = tidak ada
    // cek otomatis dan tidak ada dialog.
    var autoUpdateInfo by remember {
        mutableStateOf<UpdateChecker.UpdateInfo?>(null)
    }
    LaunchedEffect(Unit) {
        if (!UpdateChecker.isUpdateNotificationsEnabled(context)) return@LaunchedEffect
        UpdateChecker.checkForUpdateDetailed(context, force = false) { result ->
            if (result is UpdateChecker.UpdateCheckResult.UpdateAvailable) {
                val dismissed = UpdateChecker.getDismissedVersion(context)
                if (AppUpdater.shouldShowAutoUpdateDialog(dismissed, result.info)) {
                    autoUpdateInfo = result.info
                }
            }
        }
    }

    // Segarkan tiap kembali ke dashboard (mis. sesudah menutup sesi akun).
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) reloadAccounts()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Segarkan saat ada perubahan token/notifikasi/stat dari proses akun.
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                reloadAccounts()
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(DashboardStore.ACTION_DASHBOARD_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose { context.unregisterReceiver(receiver) }
    }

    val fileRepository = remember { RealFileRepository(context) }

    MuseHubTheme(darkTheme = darkTheme) {
        Scaffold(
            // v1.0.13: footer ganti drawer — tampil hanya di 4 tujuan
            // footer; layar dalam (notifikasi, Native PoC, ruang relay,
            // buat room, chat room) tanpa footer.
            bottomBar = {
                if (currentRoute in Routes.FooterNav.ROUTES) {
                    NavigationBar {
                        Routes.FooterNav.ITEMS.forEach { item ->
                            NavigationBarItem(
                                selected = currentRoute == item.route,
                                onClick = {
                                    navController.navigate(item.route) {
                                        popUpTo(navController.graph.startDestinationId) {
                                            saveState = true
                                        }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                                icon = {
                                    Icon(
                                        footerIconFor(item.route),
                                        contentDescription = null,
                                    )
                                },
                                label = { Text(item.label) },
                            )
                        }
                    }
                }
            },
        ) { padding ->
            NavHost(
                navController = navController,
                startDestination = Routes.DASHBOARD,
                modifier = Modifier.padding(padding),
            ) {
                composable(Routes.DASHBOARD) {
                    DashboardScreen(
                        accounts = accounts,
                        onOpenRooms = { navController.navigate(Routes.ROOMS) },
                        onOpenAccount = { account ->
                            // Chat kini activity terpisah per akun
                            // (proses :acc_*), bukan rute NavHost.
                            context.startActivity(
                                ChatActivity.intentFor(context, account.id),
                            )
                        },
                        onAddAccount = { name, email ->
                            scope.launch {
                                val entry = withContext(Dispatchers.IO) {
                                    val store = AccountStore(context)
                                    val e = store.addAccount() ?: return@withContext null
                                    if (name.isNotBlank()) store.renameAccount(e.slotId, name)
                                    if (email.isNotBlank()) store.setEmail(e.slotId, email)
                                    e
                                } ?: return@launch
                                reloadAccounts()
                                // Langsung buka sesi akun baru untuk login sekali.
                                context.startActivity(
                                    ChatActivity.intentFor(context, entry.slotId),
                                )
                            }
                        },
                        onRefreshTokens = {
                            // v1.0.30: refresh TIDAK BOLEH diam — broadcast
                            // hanya sampai ke akun yang warm; akun login
                            // yang dingin tidak menerima apa-apa. Beri
                            // tahu user akun mana yang tidak terjangkau
                            // refresh ini (buka akunnya dulu), dan beri
                            // umpan balik bahwa pengecekan sedang jalan.
                            val warm = DashboardStore.getWarmOpenSessions(context)
                            val loggedIn = accounts.filter { it.isLoggedIn }
                            val cold = loggedIn.filter { it.id !in warm }
                            Toast.makeText(
                                context,
                                refreshTokensMessage(
                                    coldNames = cold.map { it.displayName },
                                    warmLoggedInCount = loggedIn.size - cold.size,
                                    loggedInCount = loggedIn.size,
                                ),
                                Toast.LENGTH_LONG,
                            ).show()
                            scope.launch {
                                ServerActionTokenProvider(context).refreshAll()
                            }
                        },
                        onOpenNotifications = {
                            navController.navigate(Routes.NOTIFICATIONS)
                        },
                    )
                }
                composable(Routes.NOTIFICATIONS) {
                    NotificationCenterScreen(
                        accounts = accounts,
                        onOpenAccount = { account ->
                            context.startActivity(
                                ChatActivity.intentFor(context, account.id),
                            )
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Routes.FILES) {
                    FileDownloadScreen(
                        repository = fileRepository,
                        activity = activity,
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Routes.MONITOR) {
                    MonitorScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Routes.SETTINGS) {
                    SettingsScreen(
                        versionName = BuildConfig.VERSION_NAME,
                        versionCode = BuildConfig.VERSION_CODE,
                        darkTheme = darkTheme,
                        onThemeChange = { setDarkTheme(it) },
                        autoSleepMinutes = autoSleepMinutes,
                        onAutoSleepChange = { minutes ->
                            DashboardStore.setAutoSleepMinutes(context, minutes)
                            autoSleepMinutes = minutes
                        },
                        updateNotificationsEnabled = updateNotificationsEnabled,
                        onUpdateNotificationsChange = { enabled ->
                            UpdateChecker.setUpdateNotificationsEnabled(context, enabled)
                            updateNotificationsEnabled = enabled
                        },
                        onOpenNativePoc = { navController.navigate(Routes.NATIVE_POC) },
                        onOpenRooms = { navController.navigate(Routes.ROOMS) },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Routes.NATIVE_POC) {
                    NativeDiagnosticScreen(
                        accounts = accounts,
                        onBack = { navController.popBackStack() },
                        onOpenAccount = { account ->
                            context.startActivity(
                                ChatActivity.intentFor(context, account.id),
                            )
                        },
                    )
                }
                composable(Routes.ROOMS) {
                    RoomListScreen(
                        rooms = rememberRooms(),
                        onOpenRoom = { roomId ->
                            navController.navigate(Routes.roomChat(roomId))
                        },
                        onCreateRoom = { navController.navigate(Routes.ROOM_CREATE) },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(Routes.ROOM_CREATE) {
                    CreateRoomScreen(
                        onRoomCreated = { roomId ->
                            navController.navigate(Routes.roomChat(roomId)) {
                                popUpTo(Routes.ROOMS) { inclusive = false }
                            }
                        },
                        onBack = { navController.popBackStack() },
                    )
                }
                composable(
                    Routes.ROOM_CHAT,
                    arguments = listOf(navArgument("roomId") { type = NavType.StringType }),
                ) { backStackEntry ->
                    val roomId = backStackEntry.arguments?.getString("roomId").orEmpty()
                    RoomChatScreen(
                        roomId = roomId,
                        onBack = { navController.popBackStack() },
                        onOpenNotifications = {
                            navController.navigate(Routes.NOTIFICATIONS)
                        },
                    )
                }
            }
        }

        // v1.0.17: dialog update otomatis — muncul di atas layar apa pun
        // saat aplikasi dibuka dan ada versi lebih baru.
        autoUpdateInfo?.let { info ->
            UpdateAvailableDialog(
                info = info,
                onDismiss = {
                    UpdateChecker.setDismissedVersion(context, info.version)
                    autoUpdateInfo = null
                },
            )
        }
    }
}

/** Ikon tiap tujuan footer (v1.0.13). */
private fun footerIconFor(route: String): ImageVector = when (route) {
    Routes.DASHBOARD -> Icons.Filled.Dashboard
    Routes.MONITOR -> Icons.Filled.Memory
    Routes.FILES -> Icons.Filled.Folder
    Routes.SETTINGS -> Icons.Filled.Settings
    else -> Icons.Filled.Dashboard
}

/**
 * Daftar room relay untuk [RoomListScreen] (R3).
 *
 * Dibaca dari [RelayRoomManager] di thread IO tiap kali layar daftar
 * dibuka (composable dibuat ulang tiap navigasi ke ROOMS, jadi daftar
 * selalu segar saat kembali dari layar buat room / chat room).
 */
@Composable
private fun rememberRooms(): List<com.masdien.musehub.core.relay.RelayRoom.Room> {
    val context = LocalContext.current
    var rooms by remember {
        mutableStateOf(emptyList<com.masdien.musehub.core.relay.RelayRoom.Room>())
    }
    LaunchedEffect(Unit) {
        rooms = withContext(Dispatchers.IO) {
            // v1.0.10: guard — daftar room tidak boleh mematikan layar
            // bila store gagal dibaca (dulu tanpa try/catch; kandidat
            // crash saat buat relay).
            runCatching { RelayRoomManager.forContext(context).listRooms() }
                .getOrDefault(emptyList())
        }
    }
    return rooms
}

/**
 * Pesan toast saat tombol refresh token di dashboard ditekan (v1.0.30).
 *
 * Broadcast refresh hanya sampai ke akun yang warm; akun login yang
 * dingin tidak menerima apa-apa dan bar-nya tidak akan berubah — user
 * harus diberi tahu (bukan dibiarkan menekan refresh berulang kali
 * tanpa hasil). Pure — unit-testable.
 */
internal fun refreshTokensMessage(
    coldNames: List<String>,
    warmLoggedInCount: Int,
    loggedInCount: Int,
): String {
    if (loggedInCount == 0) return "Belum ada akun yang login."
    if (coldNames.isEmpty()) return "Mengecek token $warmLoggedInCount akun…"
    val shown = coldNames.take(3).joinToString(", ")
    val more = if (coldNames.size > 3) " +${coldNames.size - 3} lagi" else ""
    val coldPart = "Akun $shown$more belum dibuka — buka akunnya dulu supaya token bisa dicek."
    return if (warmLoggedInCount > 0) {
        "Mengecek token $warmLoggedInCount akun. $coldPart"
    } else {
        coldPart
    }
}
