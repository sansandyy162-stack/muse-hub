package com.masdien.musehub.ui.relay

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.CrashLog
import com.masdien.musehub.core.relay.RelayRoom
import com.masdien.musehub.core.relay.RelayRoomDeletion
import com.masdien.musehub.ui.theme.MuseHubColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Daftar room relay (R3 — v1.0.9).
 *
 * Satu baris per room: nama room, "N Akun Aktif" (dinamis, mengikuti
 * anggota), cuplikan pesan terakhir + jam, dan lencana "Round berjalan"
 * bila statusnya RUNNING. Ketuk baris → layar chat room.
 * Tombol "Buat room" → layar buat room (verifikasi identitas dulu).
 *
 * Hapus room (v1.0.14): menu titik-tiga di tiap baris → "Hapus room"
 * → dialog konfirmasi (nama room + peringatan tidak bisa dibatalkan).
 * Hapus HANYA atas perintah user di sini / di detail room — tidak ada
 * hapus otomatis. Bila round sedang berjalan di room itu, round
 * dihentikan dulu sebelum room dihapus ([RelayRoomDeletion]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomListScreen(
    rooms: List<RelayRoom.Room>,
    onOpenRoom: (String) -> Unit,
    onCreateRoom: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    // v1.0.14: salinan lokal daftar room — hapus room menghilangkan
    // barisnya dari daftar ini tanpa menunggu navigasi ulang (daftar
    // dimuat ulang penuh tiap kali layar daftar dibuka).
    var shownRooms by remember(rooms) { mutableStateOf(rooms) }
    // v1.0.14: room yang menunggu konfirmasi hapus (dialog).
    var pendingDelete by remember { mutableStateOf<RelayRoom.Room?>(null) }
    // v1.0.10: jejak crash terakhir (diagnostik tindak lanjut crash
    // live saat buat relay) — dibaca sekali saat layar dibuka.
    var crashLog by remember { mutableStateOf<String?>(null) }
    var showCrashDialog by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        crashLog = withContext(Dispatchers.IO) { CrashLog.readLastCrash(context) }
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Ruang Relay", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Kembali")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onCreateRoom,
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Buat room") },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // v1.0.10: penanda crash terakhir. Ketuk untuk melihat
            // ringkasan yang sudah diredaksi (tanpa token/cookie),
            // menyalinnya untuk dikirim, atau menghapusnya.
            if (crashLog != null) {
                Card(
                    onClick = { showCrashDialog = true },
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = "Aplikasi sempat crash — ketuk untuk melihat ringkasan " +
                            "(sudah diredaksi, tanpa token/cookie).",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            if (shownRooms.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    Icons.Filled.Groups,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Belum ada room relay",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Buat room untuk menjalankan percakapan antar agen Muse — " +
                        "minimal 2 akun yang sedang login.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(shownRooms, key = { it.id }) { room ->
                    RoomListItem(
                        room = room,
                        onClick = { onOpenRoom(room.id) },
                        onDeleteRequest = { pendingDelete = room },
                    )
                }
            }
        }
        }

        if (showCrashDialog && crashLog != null) {
            CrashLogDialog(
                crashLog = crashLog!!,
                onCopy = {
                    clipboard.setText(AnnotatedString(crashLog!!))
                    Toast.makeText(context, "Ringkasan crash disalin.", Toast.LENGTH_SHORT).show()
                },
                onClear = {
                    scope.launch {
                        withContext(Dispatchers.IO) { CrashLog.clear(context) }
                        crashLog = null
                        showCrashDialog = false
                    }
                },
                onDismiss = { showCrashDialog = false },
            )
        }

        // v1.0.14: dialog konfirmasi hapus room — SELALU muncul
        // sebelum hapus (aksi destruktif, tidak bisa dibatalkan).
        if (pendingDelete != null) {
            val target = pendingDelete!!
            DeleteRoomDialog(
                roomName = target.name,
                isRunning = target.roundStatus == RelayRoom.RoundStatus.RUNNING,
                onConfirm = {
                    pendingDelete = null
                    scope.launch {
                        val ok = runCatching {
                            withContext(Dispatchers.IO) {
                                RelayRoomDeletion.forContext(context).deleteRoom(target.id)
                            }
                        }.getOrDefault(false)
                        if (ok) {
                            shownRooms = shownRooms.filter { it.id != target.id }
                            Toast.makeText(
                                context,
                                "Room \"${target.name}\" dihapus.",
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            Toast.makeText(
                                context,
                                "Gagal menghapus room \"${target.name}\".",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                },
                onDismiss = { pendingDelete = null },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoomListItem(
    room: RelayRoom.Room,
    onClick: () -> Unit,
    onDeleteRequest: () -> Unit,
) {
    // v1.0.14: menu titik-tiga per baris — satu-satunya jalan hapus
    // dari daftar (ketuk baris tetap membuka chat room).
    var showMenu by remember { mutableStateOf(false) }
    val last = RoomDisplay.lastMessage(room)
    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = room.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (room.roundStatus == RelayRoom.RoundStatus.RUNNING) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Surface(
                        color = MuseHubColors.NeonPurple,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            text = "Round berjalan",
                            style = MaterialTheme.typography.labelSmall,
                            color = androidx.compose.ui.graphics.Color.White,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
                IconButton(onClick = { showMenu = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = "Opsi room")
                }
                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Hapus room") },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = { showMenu = false; onDeleteRequest() },
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = room.activeLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = RoomDisplay.lastMessageSnippet(room),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (last != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = RoomDisplay.formatClock(last.timestamp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * Dialog konfirmasi hapus room (v1.0.14) — dipakai daftar room dan
 * detail room. SELALU tampil sebelum hapus: nama room + peringatan
 * tidak bisa dibatalkan (+ catatan round dihentikan dulu bila sedang
 * berjalan). Tombol "Hapus" merah (destruktif), "Batal" aman.
 */
@Composable
internal fun DeleteRoomDialog(
    roomName: String,
    isRunning: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Hapus room \"$roomName\"?") },
        text = {
            Text(
                text = "Room beserta seluruh transkripnya akan dihapus " +
                    "permanen dan tidak bisa dibatalkan." +
                    if (isRunning) {
                        " Round yang sedang berjalan di room ini akan " +
                            "dihentikan dulu."
                    } else {
                        ""
                    },
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Hapus", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Batal") }
        },
    )
}

/**
 * Dialog ringkasan crash terakhir (v1.0.10 — diagnostik tindak lanjut
 * crash live saat buat relay): teks jejak yang sudah diredaksi
 * (tanpa token/cookie) + tombol salin / hapus / tutup.
 */
@Composable
private fun CrashLogDialog(
    crashLog: String,
    onCopy: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Ringkasan crash terakhir") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = crashLog,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onCopy) { Text("Salin") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onClear) { Text("Hapus") }
                TextButton(onClick = onDismiss) { Text("Tutup") }
            }
        },
    )
}
