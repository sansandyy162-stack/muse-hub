package com.masdien.musehub.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.AutoSleep
import com.masdien.musehub.core.UpdateChecker
import com.masdien.musehub.ui.relay.MemberConnection
import com.masdien.musehub.ui.theme.ThemeMode
import com.masdien.musehub.ui.update.UpdateAvailableDialog

/**
 * Format tampilan versi APK: "1.0.12 (12)" — versionName + versionCode.
 * Fungsi murni (tanpa Context) supaya bisa di-unit-test.
 */
fun formatAppVersion(versionName: String, versionCode: Int): String =
    "$versionName ($versionCode)"

/**
 * Layar Setting (v1.0.13) — pengganti item-item drawer:
 * versi APK, toggle notifikasi update, konfig testing (Native PoC +
 * Agen Hub), durasi non-aktif (auto-sleep), dan toggle tema.
 *
 * Semua state dibaca/ditulis pemanggil (MainActivity); layar ini
 * hanya menampilkan + meneruskan perubahan. Persistensi:
 * - tema → prefs `muse_hub_prefs` (kunci `dark_theme`, dibaca juga
 *   ChatActivity di proses lain — jangan ganti nama/tempatnya);
 * - durasi non-aktif → [com.masdien.musehub.core.store.DashboardStore];
 * - toggle update → [UpdateChecker] (prefs `muse_update_check`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    versionName: String,
    versionCode: Int,
    darkTheme: Boolean,
    onThemeChange: (Boolean) -> Unit,
    autoSleepMinutes: Int,
    onAutoSleepChange: (Int) -> Unit,
    updateNotificationsEnabled: Boolean,
    onUpdateNotificationsChange: (Boolean) -> Unit,
    onOpenNativePoc: () -> Unit,
    onOpenRooms: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var checkingUpdate by remember { mutableStateOf(false) }
    var updateResult by remember { mutableStateOf<String?>(null) }
    // v1.0.17: bila cek manual menemukan update, tampilkan dialog
    // (bukan cuma teks) — dialog yang sama dengan cek otomatis.
    var pendingUpdate by remember { mutableStateOf<UpdateChecker.UpdateInfo?>(null) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Setting") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Kembali",
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            // ---- Aplikasi -------------------------------------------------
            item {
                SettingsSection(title = "Aplikasi") {
                    SettingsRow(
                        label = "Versi APK",
                        value = formatAppVersion(versionName, versionCode),
                    )
                }
            }

            // ---- Tema ------------------------------------------------------
            item {
                SettingsSection(title = "Tema") {
                    ThemeMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onThemeChange(mode.isDark()) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = ThemeMode.of(darkTheme) == mode,
                                onClick = { onThemeChange(mode.isDark()) },
                            )
                            Text(
                                text = if (mode == ThemeMode.DARK) "Gelap" else "Terang",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                }
            }

            // ---- Notifikasi update APK -------------------------------------
            item {
                SettingsSection(title = "Notifikasi update APK") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Beri tahu bila ada versi baru",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = "Bila dimatikan, update tidak dicek " +
                                    "dan tidak ada pemberitahuan update.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = updateNotificationsEnabled,
                            onCheckedChange = onUpdateNotificationsChange,
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            if (!updateNotificationsEnabled) {
                                updateResult = "Pemberitahuan update dimatikan — " +
                                    "nyalakan toggle di atas untuk mengecek."
                                return@Button
                            }
                            checkingUpdate = true
                            updateResult = null
                            // v1.0.17: hasil rinci — bedakan "sudah terbaru"
                            // dari "gagal mengecek" (pelajaran bug repo privat:
                            // gagal cek JANGAN ditampilkan sebagai "sudah terbaru").
                            UpdateChecker.checkForUpdateDetailed(context, force = true) { result ->
                                checkingUpdate = false
                                when (result) {
                                    is UpdateChecker.UpdateCheckResult.UpdateAvailable -> {
                                        // Cek manual mengabaikan penanda "ditolak":
                                        // user yang meminta, jadi dialog selalu tampil.
                                        pendingUpdate = result.info
                                        updateResult = null
                                    }
                                    UpdateChecker.UpdateCheckResult.UpToDate -> {
                                        updateResult = "Sudah memakai versi terbaru."
                                    }
                                    UpdateChecker.UpdateCheckResult.CheckFailed -> {
                                        updateResult = "Tidak bisa mengecek update — " +
                                            "periksa koneksi internet, lalu coba lagi."
                                    }
                                    UpdateChecker.UpdateCheckResult.Disabled -> {
                                        updateResult = "Pemberitahuan update dimatikan — " +
                                            "nyalakan toggle di atas untuk mengecek."
                                    }
                                }
                            }
                        },
                        enabled = !checkingUpdate,
                    ) {
                        Text(if (checkingUpdate) "Mengecek…" else "Cek update sekarang")
                    }
                    updateResult?.let { result ->
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = result,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // ---- Durasi non-aktif (auto-sleep) ----------------------------
            item {
                SettingsSection(title = "Durasi non-aktif") {
                    Text(
                        text = "Sesi akun yang nganggur otomatis ditutup " +
                            "setelah durasi ini (tanpa logout — buka lagi " +
                            "untuk memulihkan).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    AutoSleep.OPTIONS_MINUTES.forEach { minutes ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onAutoSleepChange(minutes) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = autoSleepMinutes == minutes,
                                onClick = { onAutoSleepChange(minutes) },
                            )
                            Text(
                                text = AutoSleep.label(minutes),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                }
            }

            // ---- VPN Psiphon (v1.0.37) ----------------------------------
            item {
                VpnSettingsSection()
            }

            // ---- Proxy (ganti lokasi IP, v1.0.36) -------------------------
            item {
                ProxySettingsSection()
            }

            // ---- Konfig testing --------------------------------------------
            item {
                SettingsSection(title = "Konfig testing") {
                    SettingsNavRow(
                        label = "Native PoC (diagnostik)",
                        description = "Jalankan tes native langkah demi langkah",
                        onClick = onOpenNativePoc,
                    )
                    SettingsNavRow(
                        label = MemberConnection.ROOMS_TITLE,
                        description = "Buka daftar room untuk tes relay",
                        onClick = onOpenRooms,
                    )
                }
                Spacer(modifier = Modifier.height(72.dp))
            }
        }
    }

    // v1.0.17: dialog update dari cek manual — cek manual tidak
    // mencatat penanda "ditolak" (user yang meminta, jadi dialog
    // boleh tampil lagi kapan pun).
    pendingUpdate?.let { info ->
        UpdateAvailableDialog(
            info = info,
            onDismiss = { pendingUpdate = null },
        )
    }
}

/** Judul seksi + isi. */
@Composable
private fun SettingsSection(
    title: String,
    content: @Composable () -> Unit,
) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(modifier = Modifier.height(8.dp))
        content()
    }
}

/** Baris label + nilai (mis. versi APK). */
@Composable
private fun SettingsRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = value,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Baris navigasi ke layar testing (ikon panah kanan). */
@Composable
private fun SettingsNavRow(
    label: String,
    description: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
        )
    }
}
