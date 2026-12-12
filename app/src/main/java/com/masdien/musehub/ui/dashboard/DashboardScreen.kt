package com.masdien.musehub.ui.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.TokenBridge
import com.masdien.musehub.model.Account
import com.masdien.musehub.ui.components.AccountAvatar
import com.masdien.musehub.ui.components.TokenBar
import com.masdien.musehub.ui.relay.MemberConnection
import com.masdien.musehub.ui.theme.MuseHubColors

/**
 * Dashboard — layar utama Muse Hub.
 * v1.0.13: drawer/sidebar dihapus, diganti footer (NavigationBar di
 * MainActivity). Header tinggal judul "Muse Hub" + lonceng; kartu
 * "Agen Hub" di atas daftar akun membuka daftar room.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    accounts: List<Account>,
    /** Buka daftar room relay (v1.0.13 — pengganti entri drawer). */
    onOpenRooms: () -> Unit,
    onOpenAccount: (Account) -> Unit,
    /** Tambah akun baru (nama, email) — MainActivity yang menyimpan + membuka sesi. */
    onAddAccount: (String, String) -> Unit,
    /** Cek token manual — minta semua activity akun yang warm mengecek ulang. */
    onRefreshTokens: () -> Unit,
    /** Buka pusat notifikasi (v1.0.5). */
    onOpenNotifications: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showAddDialog by remember { mutableStateOf(false) }
    val totalUnread = accounts.sumOf { it.unreadCount }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Muse Hub",
                        style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                    )
                },
                navigationIcon = {
                    // v1.0.13: drawer dihapus — tidak ada lagi ikon menu.
                    Spacer(modifier = Modifier.width(48.dp))
                },
                actions = {
                    IconButton(onClick = onRefreshTokens) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Cek token")
                    }
                    // v1.0.5: lonceng membuka pusat notifikasi.
                    BadgedBox(
                        badge = {
                            if (totalUnread > 0) {
                                Badge(containerColor = MuseHubColors.Danger) {
                                    Text(totalUnread.toString())
                                }
                            }
                        },
                    ) {
                        IconButton(onClick = onOpenNotifications) {
                            Icon(Icons.Filled.Notifications, contentDescription = "Notifikasi")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddDialog = true },
                containerColor = MuseHubColors.NeonBlue,
                contentColor = Color.White,
                shape = CircleShape,
                modifier = Modifier.size(64.dp),
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Tambah akun", modifier = Modifier.size(32.dp))
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // v1.0.13: kartu Agen Hub — pengganti entri drawer.
            item {
                RelayRoomsCard(onClick = onOpenRooms)
            }
            items(accounts, key = { it.id }) { account ->
                AccountCard(
                    account = account,
                    onClick = { onOpenAccount(account) },
                )
            }
            if (accounts.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "Belum ada akun",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Ketuk tombol + untuk menambah akun Muse.\n" +
                                "Login dilakukan sekali di WebView akun itu.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
            item { Spacer(modifier = Modifier.height(72.dp)) }
        }
    }

    if (showAddDialog) {
        AddAccountDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { name, email ->
                onAddAccount(name, email)
                showAddDialog = false
            },
        )
    }
}

/**
 * Kartu "Agen Hub" di atas daftar akun (v1.0.13) — jalan masuk
 * ke daftar room relay setelah drawer dihapus. Route yang dibuka
 * tetap [com.masdien.musehub.ui.navigation.Routes.ROOMS].
 */
@Composable
fun RelayRoomsCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.Groups,
                contentDescription = null,
                tint = MuseHubColors.NeonPurple,
                modifier = Modifier.size(32.dp),
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = MemberConnection.ROOMS_TITLE,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Tim agen paralel — buka daftar room",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Kartu akun — sesuai referensi: foto karakter, nama akun, email,
 * "Terakhir dibuka: ...", token free (sisa %) + token tambahan
 * (pemakaian dari total), badge merah pesan belum dibaca.
 */
@Composable
fun AccountCard(
    account: Account,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = Color(account.accentColor)
    // v1.0.5: long-press area token → dialog diagnostik token mentah.
    var showTokenDebug by remember { mutableStateOf(false) }
    Card(
        modifier = modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = accent.copy(alpha = 0.55f),
                shape = RoundedCornerShape(20.dp),
            )
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                AccountAvatar(
                    initial = account.avatarInitial,
                    accentColor = accent,
                    size = 72.dp,
                    bitmap = account.avatarBitmap,
                )
                // Badge merah jumlah pesan belum dibaca.
                if (account.unreadCount > 0) {
                    Badge(
                        containerColor = MuseHubColors.Danger,
                        modifier = Modifier.align(Alignment.TopEnd),
                    ) {
                        Text(account.unreadCount.toString())
                    }
                }
            }
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                // v1.0.5: tampilkan TokenBar bila ada data token apa pun
                // (free terbaca ATAU extra terbaca) — sebelumnya bar
                // Extra ikut hilang bila free belum terbaca. Bila tidak
                // ada data sama sekali, tampilkan teks "belum terbaca".
                val hasAnyTokenData = account.freeTokenPercent >= 0 ||
                    account.extraTokenUsedPercent != null ||
                    account.extraTokenTotalLabel.isNotBlank() ||
                    account.rawExtraText.isNotBlank()
                if (hasAnyTokenData) {
                    TokenBar(
                        freeTokenPercent = account.freeTokenPercent,
                        extraTokenUsedPercent = account.extraTokenUsedPercent,
                        extraTokenTotalLabel = account.extraTokenTotalLabel,
                        onLongPress = { showTokenDebug = true },
                    )
                } else {
                    Box(
                        modifier = Modifier.pointerInput(Unit) {
                            detectTapGestures(
                                onLongPress = { showTokenDebug = true },
                            )
                        },
                    ) {
                        Text(
                            text = "Token: belum terbaca — buka akun untuk mengecek",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = account.displayName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    // v1.0.35 (bug 6): email kosong = jujur belum
                    // terdeteksi, bukan baris kosong.
                    text = account.email.ifBlank { "Email belum terdeteksi" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // v1.0.35 (bug 6): kapan token terakhir berhasil dicek
                // — supaya angka yang sudah basi berhari-hari terlihat
                // basi, bukan dikira angka akun yang sedang dipakai.
                if (account.tokenCheckedAt > 0L) {
                    Text(
                        text = "Token dicek: ${formatRelativeTime(account.tokenCheckedAt)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // v1.0.5: badge "Sesi berakhir" yang jelas bila akun
                // perlu login ulang. Ketuk kartu tetap membuka sesi
                // (halaman login) seperti biasa.
                if (!account.isLoggedIn) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(MuseHubColors.Danger)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = "Sesi berakhir",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (account.isLoggedIn) "Terakhir dibuka:" else "Perlu login",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = account.lastOpenedLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                    )
                }
            }
        }
    }

    // Dialog diagnostik token mentah (v1.0.5): long-press bar token.
    // Format live Server Action tidak bisa diverifikasi dari VM — teks
    // mentah inilah yang dilaporkan user bila Extra tetap belum terbaca.
    if (showTokenDebug) {
        AlertDialog(
            onDismissRequest = { showTokenDebug = false },
            title = { Text("Diagnostik Token — ${account.displayName}") },
            text = {
                val freeText = if (account.freeTokenPercent < 0) {
                    "belum terbaca"
                } else {
                    "${account.freeTokenPercent}%"
                }
                val extraRaw = if (account.rawExtraText.isBlank()) {
                    "(kosong)"
                } else {
                    "'${account.rawExtraText}'"
                }
                val extraParsed = if (account.extraTokenUsedPercent != null) {
                    "terpakai ${account.extraTokenUsedPercent}%" +
                        if (account.extraTokenTotalLabel.isNotBlank()) {
                            " dari ${account.extraTokenTotalLabel}"
                        } else {
                            ""
                        }
                } else {
                    "belum terbaca"
                }
                val checkedText = if (account.tokenCheckedAt > 0L) {
                    formatRelativeTime(account.tokenCheckedAt)
                } else {
                    "belum pernah"
                }
                // v1.0.32: sumber nilai yang tersimpan (jalur yang
                // berhasil) + jejak lengkap cek terakhir (in-page +
                // POST + DOM), bukan hanya baris in-page.
                val originText = if (account.tokenOrigin.isNotBlank()) {
                    "\nSumber nilai: ${TokenBridge.originLabel(account.tokenOrigin)}"
                } else {
                    ""
                }
                val traceText = if (account.tokenDiagnostic.isNotBlank()) {
                    "\n\nJejak cek token:\n${account.tokenDiagnostic}"
                } else {
                    ""
                }
                Text(
                    text = "Free: $freeText" +
                        "\nExtra mentah: $extraRaw" +
                        "\nExtra ter-parse: $extraParsed" +
                        "\nTerakhir dicek: $checkedText" +
                        originText +
                        traceText +
                        "\n\nKalau token tetap tidak berubah sesudah refresh, " +
                        "kirim teks di atas supaya jalur pembacaannya bisa diperbaiki.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = { showTokenDebug = false }) { Text("Tutup") }
            },
        )
    }
}

/** Dialog tambah akun — nama/email opsional; sesi login dibuka sesudah tambah. */
@Composable
fun AddAccountDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, email: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tambah Akun") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Akun baru memakai slot kosong pertama. Sesudah " +
                        "ditambah, sesi Muse-nya terbuka untuk login sekali. " +
                        "Nama akun mengikuti nama sesi Muse setelah login — " +
                        "yang diketik di sini hanya label sementara.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    // R4 (B.6): label jelas "label saja, bukan
                    // identitas" — nama yang diketik tidak pernah
                    // menutupi nama sesi (prioritas displayName:
                    // terdeteksi > nickname).
                    label = { Text("Nama label (opsional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Email") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(name.trim(), email.trim()) }) {
                Text("Tambah")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Batal") }
        },
    )
}
