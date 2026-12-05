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
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Science
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.masdien.musehub.core.AccountStore
import com.masdien.musehub.core.AutoSleep
import com.masdien.musehub.core.RealFileRepository
import com.masdien.musehub.core.ServerActionTokenProvider
import com.masdien.musehub.core.CrashLog
import com.masdien.musehub.core.relay.RelayRoomManager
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
import com.masdien.musehub.ui.theme.MuseHubTheme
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
    }

    override fun onPause() {
        autoSleepScheduler?.stop()
        super.onPause()
    }
}

/**
 * Root: tema (dark neon default, toggle di drawer, tersimpan di prefs
 * supaya ChatActivity di proses lain membaca tema yang sama) + drawer
 * navigasi + NavHost (Dashboard → File Download).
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
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    var darkTheme by remember {
        mutableStateOf(
            context.getSharedPreferences(ChatActivity.THEME_PREFS, Context.MODE_PRIVATE)
                .getBoolean(ChatActivity.KEY_DARK_THEME, true),
        )
    }
    var accounts by remember { mutableStateOf(emptyList<Account>()) }

    // v1.0.6: ambang auto-sleep (menit; 0 = mati) — dibaca sekali saat
    // komposisi, ditulis tiap pilihan di drawer.
    var autoSleepMinutes by remember {
        mutableStateOf(DashboardStore.getAutoSleepMinutes(context))
    }

    fun reloadAccounts() {
        scope.launch {
            accounts = withContext(Dispatchers.IO) { loadDashboardAccounts(context) }
        }
    }

    LaunchedEffect(Unit) { reloadAccounts() }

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
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet {
                    Text(
                        text = "Muse Hub",
                        style = androidx.compose.material3.MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(24.dp),
                    )
                    NavigationDrawerItem(
                        label = { Text("Dashboard") },
                        selected = false,
                        icon = { Icon(Icons.Filled.Dashboard, contentDescription = null) },
                        onClick = {
                            scope.launch { drawerState.close() }
                            navController.navigate(Routes.DASHBOARD) {
                                popUpTo(Routes.DASHBOARD) { inclusive = true }
                            }
                        },
                    )
                    NavigationDrawerItem(
                        label = { Text("File Download") },
                        selected = false,
                        icon = { Icon(Icons.Filled.Folder, contentDescription = null) },
                        onClick = {
                            scope.launch { drawerState.close() }
                            navController.navigate(Routes.FILES)
                        },
                    )
                    NavigationDrawerItem(
                        label = { Text("Monitor RAM & CPU") },
                        selected = false,
                        icon = { Icon(Icons.Filled.Memory, contentDescription = null) },
                        onClick = {
                            scope.launch { drawerState.close() }
                            navController.navigate(Routes.MONITOR)
                        },
                    )
                    NavigationDrawerItem(
                        label = { Text("Native PoC (diagnostik)") },
                        selected = false,
                        icon = { Icon(Icons.Filled.Science, contentDescription = null) },
                        onClick = {
                            scope.launch { drawerState.close() }
                            navController.navigate(Routes.NATIVE_POC)
                        },
                    )
                    NavigationDrawerItem(
                        label = { Text("Ruang Relay") },
                        selected = false,
                        icon = { Icon(Icons.Filled.Groups, contentDescription = null) },
                        onClick = {
                            scope.launch { drawerState.close() }
                            navController.navigate(Routes.ROOMS)
                        },
                    )
                    // v1.0.6: pilihan auto-tidur sesi nganggur.
                    Text(
                        text = "Auto-tidur sesi",
                        style = androidx.compose.material3.MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(start = 24.dp, top = 16.dp, bottom = 4.dp),
                    )
                    AutoSleep.OPTIONS_MINUTES.forEach { minutes ->
                        NavigationDrawerItem(
                            label = { Text(AutoSleep.label(minutes)) },
                            selected = autoSleepMinutes == minutes,
                            onClick = {
                                DashboardStore.setAutoSleepMinutes(context, minutes)
                                autoSleepMinutes = minutes
                            },
                        )
                    }
                    NavigationDrawerItem(
                        label = { Text(if (darkTheme) "Mode Terang" else "Mode Gelap") },
                        selected = false,
                        icon = {
                            Icon(
                                if (darkTheme) Icons.Filled.LightMode else Icons.Filled.DarkMode,
                                contentDescription = null,
                            )
                        },
                        onClick = {
                            darkTheme = !darkTheme
                            context.getSharedPreferences(
                                ChatActivity.THEME_PREFS,
                                Context.MODE_PRIVATE,
                            ).edit().putBoolean(ChatActivity.KEY_DARK_THEME, darkTheme).apply()
                        },
                    )
                }
            },
        ) {
            NavHost(
                navController = navController,
                startDestination = Routes.DASHBOARD,
            ) {
                composable(Routes.DASHBOARD) {
                    DashboardScreen(
                        accounts = accounts,
                        onOpenDrawer = { scope.launch { drawerState.open() } },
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
    }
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
