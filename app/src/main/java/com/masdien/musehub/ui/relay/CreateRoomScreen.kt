package com.masdien.musehub.ui.relay

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.masdien.musehub.core.AccountRegistry
import com.masdien.musehub.core.AccountStore
import com.masdien.musehub.core.relay.RelayRoom
import com.masdien.musehub.core.relay.RelayRoomManager
import com.masdien.musehub.core.store.DashboardStore
import com.masdien.musehub.ui.theme.MuseHubColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Layar buat room relay (R3 — v1.0.9; revisi v1.0.13, 6 Des 2026;
 * v1.0.18 — peran + topik dari admin).
 *
 * DUA LANGKAH, tidak bisa dilompati (temuan R4b):
 * 1. FORM: nama room (wajib) + topik room (opsional) + peran tiap
 *    anggota (teks bebas per akun, boleh kosong) + daftar anggota
 *    OTOMATIS — semua akun yang sedang LOGIN langsung jadi anggota
 *    (tanpa checklist, tanpa pilih leader). Peran TIDAK ditebak
 *    dari nama akun (v1.0.18 — pemetaan nama→peran dihapus).
 * 2. VERIFIKASI IDENTITAS: [RelayRoomManager.previewAutoMembers]
 *    menampilkan nama terdeteksi LIVE per slot (+ peringatan bila
 *    belum terdeteksi). User HARUS mengonfirmasi pemetaan slot ->
 *    akun sudah benar — baru [RelayRoomManager.createRoom] dipanggil
 *    dengan `identityConfirmed = true`. Tanpa konfirmasi, room
 *    ditolak manager (IllegalStateException).
 *
 * v1.0.13 menghapus checklist anggota + pemilih leader dari form ini
 * — sekaligus menghilangkan kelas bug crash v1.0.10/11 (key LazyColumn
 * ganda antara dua seksi akun). Form kini hanya punya SATU seksi akun.
 *
 * Nama tampil di sini selalu nama terdeteksi live — JANGAN pakai nama
 * manual / nama default slot (slot bisa bergeser, R4b).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateRoomScreen(
    onRoomCreated: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { RelayRoomManager.forContext(context) }

    var step by remember { mutableStateOf(CreateStep.FORM) }
    var roomName by remember { mutableStateOf("") }
    // v1.0.18: topik room (opsional) + peran per anggota (teks bebas,
    // boleh kosong) — ditentukan admin, bukan ditebak dari nama.
    var topic by remember { mutableStateOf("") }
    var roles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var eligible by remember { mutableStateOf<List<EligibleAccount>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var preview by remember {
        mutableStateOf<List<RelayRoomManager.MemberPreview>>(emptyList())
    }
    var error by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }

    // Label kursi netral (R4, 6 Des 00:43 WIB): suffix slot mentah
    // (acc_dhy/...) TIDAK PERNAH tampil sebagai identitas — anggota
    // tampil dengan nama live + avatar saja; kursi hanya "Slot N".
    val slotLabels = remember {
        RoomDisplay.slotLabels(AccountRegistry.slots.map { it.id })
    }

    LaunchedEffect(Unit) {
        // v1.0.10: guard — muat akun tidak boleh mematikan layar bila
        // store gagal dibaca (dulu tanpa try/catch; kandidat crash
        // saat buat relay). Gagal = daftar kosong + pesan error.
        val loaded = runCatching {
            withContext(Dispatchers.IO) {
                val store = AccountStore(context)
                store.accounts()
                    // Sabuk pengaman (crash v1.0.10): daftar eligible
                    // tidak boleh mengandung slotId ganda apa pun yang
                    // terjadi di store — dedupe di sumber.
                    .distinctBy { it.slotId }
                    .filter { DashboardStore.getStats(context, it.slotId).loggedIn }
                    .map { entry ->
                        EligibleAccount(
                            slotId = entry.slotId,
                            displayName = manager.displayNameFor(entry.slotId),
                        )
                    }
            }
        }
        loaded.onSuccess { eligible = it }
            .onFailure {
                eligible = emptyList()
                error = "Gagal memuat daftar akun — coba tutup lalu buka lagi layar ini."
            }
        loading = false
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (step == CreateStep.FORM) "Buat room" else "Verifikasi identitas",
                        style = MaterialTheme.typography.titleLarge,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (step == CreateStep.PREVIEW) step = CreateStep.FORM else onBack()
                    }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Kembali")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { padding ->
        when {
            loading -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) { CircularProgressIndicator() }

            step == CreateStep.FORM -> CreateRoomForm(
                roomName = roomName,
                onRoomNameChange = { roomName = it },
                topic = topic,
                onTopicChange = { topic = it },
                roles = roles,
                onRoleChange = { slotId, role ->
                    roles = roles + (slotId to role)
                },
                eligible = eligible,
                slotLabels = slotLabels,
                error = error,
                onNext = {
                    error = null
                    when {
                        roomName.isBlank() -> error = "Nama room tidak boleh kosong."
                        eligible.size < RelayRoomManager.MIN_MEMBERS ->
                            error = "Butuh minimal ${RelayRoomManager.MIN_MEMBERS} akun yang " +
                                "sedang login — saat ini ${eligible.size} akun."
                        else -> scope.launch {
                            val result = runCatching {
                                withContext(Dispatchers.IO) { manager.previewAutoMembers() }
                            }
                            result.onSuccess {
                                preview = it
                                step = CreateStep.PREVIEW
                            }.onFailure {
                                error = it.message ?: "Gagal memverifikasi identitas anggota."
                            }
                        }
                    }
                },
                modifier = Modifier.padding(padding),
            )

            else -> CreateRoomPreview(
                roomName = roomName,
                topic = topic,
                roles = roles,
                slotLabels = slotLabels,
                preview = preview,
                error = error,
                creating = creating,
                onConfirm = {
                    error = null
                    creating = true
                    scope.launch {
                        val result = runCatching {
                            withContext(Dispatchers.IO) {
                                manager.createRoom(
                                    roomName,
                                    identityConfirmed = true,
                                    roles = roles,
                                    topic = topic,
                                )
                            }
                        }
                        creating = false
                        result.onSuccess { room ->
                            onRoomCreated(room.id)
                        }
                            .onFailure { error = it.message ?: "Gagal membuat room." }
                    }
                },
                modifier = Modifier.padding(padding),
            )
        }
    }
}

private enum class CreateStep { FORM, PREVIEW }

/** Satu akun yang sedang login (otomatis jadi anggota room baru). */
data class EligibleAccount(
    val slotId: String,
    /** Nama terdeteksi live dari sesi ("Mendeteksi…" bila belum terdeteksi). */
    val displayName: String,
)

@Composable
private fun CreateRoomForm(
    roomName: String,
    onRoomNameChange: (String) -> Unit,
    topic: String,
    onTopicChange: (String) -> Unit,
    roles: Map<String, String>,
    onRoleChange: (String, String) -> Unit,
    eligible: List<EligibleAccount>,
    slotLabels: Map<String, String>,
    error: String?,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            OutlinedTextField(
                value = roomName,
                onValueChange = { if (it.length <= RelayRoom.MAX_NAME_LENGTH) onRoomNameChange(it) },
                label = { Text("Nama room") },
                placeholder = { Text("mis. Sosmed automation") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        item {
            OutlinedTextField(
                value = topic,
                onValueChange = { if (it.length <= RelayRoom.MAX_TOPIC_LENGTH) onTopicChange(it) },
                label = { Text("Topik room (opsional)") },
                placeholder = { Text("mis. Rencana konten minggu ini") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
            )
        }
        item {
            Text(
                text = "Anggota otomatis (semua akun yang login)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
        }
        item {
            Text(
                text = "Semua akun yang sedang login otomatis jadi anggota — " +
                    "tanpa pilih-pilih. Peran tiap anggota ditentukan di bawah " +
                    "(boleh dikosongkan — anggota tanpa peran menjawab dari " +
                    "konteks percakapan dan topik room). Akun baru bisa " +
                    "ditambahkan ke room belakangan dari detail room.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (eligible.isEmpty()) {
            item {
                Text(
                    text = "Tidak ada akun yang sedang login. " +
                        "Buka dulu sesi akun dari dashboard sampai login, baru buat room.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // SATU seksi akun saja (v1.0.13 — pemilih leader dihapus):
        // tidak ada lagi dua items() berisi akun yang sama, jadi kelas
        // bug key ganda crash v1.0.10 tidak bisa terjadi di form ini.
        // Key tetap ber-namespace (lihat RelayRoom.memberItemKey).
        items(eligible, key = { RelayRoom.memberItemKey(it.slotId) }) { account ->
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = account.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = RoomDisplay.slotLabel(account.slotId, slotLabels),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = roles[account.slotId].orEmpty(),
                        onValueChange = {
                            if (it.length <= RelayRoom.MAX_ROLE_LENGTH) {
                                onRoleChange(account.slotId, it)
                            }
                        },
                        label = { Text("Peran di room ini (opsional)") },
                        placeholder = { Text("mis. penulis naskah") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        if (error != null) {
            item {
                Text(
                    text = RoomDisplay.neutralizeSlotRefs(error, slotLabels),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        item {
            Button(
                onClick = onNext,
                enabled = eligible.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Lanjut — verifikasi identitas") }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Langkah berikutnya menampilkan nama akun yang terdeteksi di tiap slot — " +
                    "pastikan pemetaannya benar sebelum room dibuat.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CreateRoomPreview(
    roomName: String,
    topic: String,
    roles: Map<String, String>,
    slotLabels: Map<String, String>,
    preview: List<RelayRoomManager.MemberPreview>,
    error: String?,
    creating: Boolean,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                text = "Room \"$roomName\" akan dibuat dengan anggota berikut. " +
                    "Periksa bahwa nama yang terdeteksi cocok dengan akun yang login " +
                    "di tiap slot — slot bisa bergeser, jadi jangan asal konfirmasi.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (topic.isNotBlank()) {
            item {
                Text(
                    text = "Topik: $topic",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        items(preview, key = { it.slotId }) { member ->
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = member.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = RoomDisplay.slotLabel(member.slotId, slotLabels) +
                            " — " + (roles[member.slotId]?.trim().orEmpty()
                                .ifBlank { "tanpa peran tetap" }),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (member.warning != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.Warning,
                                contentDescription = null,
                                tint = MuseHubColors.Warning,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = RoomDisplay.neutralizeSlotRefs(member.warning, slotLabels),
                                style = MaterialTheme.typography.bodySmall,
                                color = MuseHubColors.Warning,
                            )
                        }
                    }
                }
            }
        }
        if (error != null) {
            item {
                Text(
                    text = RoomDisplay.neutralizeSlotRefs(error, slotLabels),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        item {
            Button(
                onClick = onConfirm,
                enabled = !creating,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (creating) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                } else {
                    Text("Ya, buat room ini")
                }
            }
        }
    }
}
