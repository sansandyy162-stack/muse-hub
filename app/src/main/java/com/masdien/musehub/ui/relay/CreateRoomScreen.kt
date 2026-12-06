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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
 * Layar buat room relay (R3 — v1.0.9).
 *
 * DUA LANGKAH, tidak bisa dilompati (temuan R4b):
 * 1. FORM: nama room (wajib) + pilih minimal 2 anggota dari akun
 *    yang sedang LOGIN + peran tiap anggota (teks bebas, boleh kosong).
 * 2. VERIFIKASI IDENTITAS: [RelayRoomManager.previewMembers]
 *    menampilkan nama terdeteksi LIVE per slot (+ peringatan bila
 *    belum terdeteksi). User HARUS mengonfirmasi pemetaan slot ->
 *    akun sudah benar — baru [RelayRoomManager.createRoom] dipanggil
 *    dengan `identityConfirmed = true`. Tanpa konfirmasi, room
 *    ditolak manager (IllegalStateException).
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
    var eligible by remember { mutableStateOf<List<EligibleAccount>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var roles by remember { mutableStateOf(mapOf<String, String>()) }
    // Leader room (keputusan user 6 Des 00:25 WIB + generisitas
    // 6 Des 00:42 WIB): dipilih EKSPLISIT di antara anggota yang
    // dicentang — TIDAK ADA default / pre-select. Dikirim ke
    // createRoom(leaderSlotId = …) — API memori R1b (leader tersimpan
    // di model Room, source of truth = store aplikasi).
    var leader by remember { mutableStateOf<String?>(null) }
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

    fun inputs(): List<RelayRoomManager.MemberInput> =
        selected.sorted().map { slotId ->
            RelayRoomManager.MemberInput(slotId, roles[slotId].orEmpty())
        }

    /**
     * Leader = pilihan EKSPLISIT user (keputusan generisitas 6 Des
     * 00:42 WIB): TIDAK ADA leader default / pre-select. `null` =
     * user belum memilih — tombol lanjut/buat tetap nonaktif sampai
     * user mengetuk memilih satu anggota sebagai leader. Leader
     * dipilih dari akun-akun yang login di aplikasi itu; tidak ada
     * akun default (nama akun apa pun bisa jadi leader).
     */
    fun chosenLeader(): String? =
        leader?.takeIf { RoomDisplay.leaderIsValid(it, selected) }

    /** Nama tampil live satu slot (untuk pemilih leader + preview). */
    fun displayNameOf(slotId: String): String =
        eligible.firstOrNull { it.slotId == slotId }?.displayName
            ?: manager.displayNameFor(slotId)

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (step == CreateStep.FORM) "Buat room relay" else "Verifikasi identitas",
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
                eligible = eligible,
                selected = selected,
                onToggleMember = { slotId ->
                    val next = if (slotId in selected) selected - slotId else selected + slotId
                    selected = next
                    // Leader yang tidak lagi dicentang = tidak ada
                    // leader (TIDAK diganti otomatis ke anggota lain —
                    // pilihan leader eksplisit, tanpa default).
                    if (leader != null && leader !in next) leader = null
                },
                roles = roles,
                onRoleChange = { slotId, role -> roles = roles + (slotId to role) },
                leaderSlotId = chosenLeader(),
                onLeaderChange = { leader = it },
                slotLabels = slotLabels,
                error = error,
                onNext = {
                    error = null
                    when {
                        roomName.isBlank() -> error = "Nama room tidak boleh kosong."
                        selected.size < RelayRoomManager.MIN_MEMBERS ->
                            error = "Pilih minimal ${RelayRoomManager.MIN_MEMBERS} anggota."
                        chosenLeader() == null ->
                            error = "Pilih leader room dulu — ketuk satu anggota di bawah."
                        else -> scope.launch {
                            val result = runCatching {
                                withContext(Dispatchers.IO) { manager.previewMembers(inputs()) }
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
                leaderName = chosenLeader()?.let { displayNameOf(it) },
                leaderChosen = chosenLeader() != null,
                slotLabels = slotLabels,
                preview = preview,
                error = error,
                creating = creating,
                onConfirm = {
                    // Guard ganda: tombol buat sudah nonaktif tanpa
                    // leader, tapi jangan pernah memanggil createRoom
                    // tanpa leaderSlotId eksplisit (API generisitas
                    // akan MEWAJIBKANNYA — tanpa leader ditolak).
                    val chosen = chosenLeader()
                    if (chosen == null) {
                        error = "Pilih leader room dulu."
                        return@CreateRoomPreview
                    }
                    error = null
                    creating = true
                    scope.launch {
                        val result = runCatching {
                            withContext(Dispatchers.IO) {
                                manager.createRoom(
                                    roomName, inputs(), identityConfirmed = true,
                                    leaderSlotId = chosen,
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

/** Satu akun yang bisa dipilih jadi anggota (sedang login). */
data class EligibleAccount(
    val slotId: String,
    /** Nama terdeteksi live dari sesi ("Mendeteksi…" bila belum terdeteksi). */
    val displayName: String,
)

@Composable
private fun CreateRoomForm(
    roomName: String,
    onRoomNameChange: (String) -> Unit,
    eligible: List<EligibleAccount>,
    selected: Set<String>,
    onToggleMember: (String) -> Unit,
    roles: Map<String, String>,
    onRoleChange: (String, String) -> Unit,
    leaderSlotId: String?,
    onLeaderChange: (String) -> Unit,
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
            Text(
                text = "Anggota (minimal ${RelayRoomManager.MIN_MEMBERS}, hanya akun yang login)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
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
        // Key per seksi (regresi crash v1.0.10): LazyColumn ini juga
        // memuat pemilih leader di bawah dengan akun yang sama — key
        // mentah slotId akan ganda. Lihat RelayRoom.memberItemKey.
        items(eligible, key = { RelayRoom.memberItemKey(it.slotId) }) { account ->
            val checked = account.slotId in selected
            Card(
                // BUG LIVE v1.0.9 (6 Des 2026 05:40 WIB): ketuk nama /
                // baris akun TIDAK memilih apa-apa — satu-satunya toggle
                // adalah Checkbox. Seluruh baris kini memilih (ketuk
                // nama/baris = toggle, sama seperti checkbox). Ketuk
                // LANGSUNG pada Checkbox hanya memicu Checkbox-nya
                // (inner clickable menang di Compose) — tidak ada
                // double-toggle. Ketuk pada kolom peran (TextField)
                // fokus mengetik, tidak ikut toggle. Baris ini TIDAK
                // PERNAH membuka ChatActivity/WebView.
                onClick = { onToggleMember(account.slotId) },
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = checked, onCheckedChange = { onToggleMember(account.slotId) })
                        Column(modifier = Modifier.weight(1f)) {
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
                        }
                    }
                    if (checked) {
                        Spacer(modifier = Modifier.height(4.dp))
                        OutlinedTextField(
                            value = roles[account.slotId].orEmpty(),
                            onValueChange = { onRoleChange(account.slotId, it) },
                            label = { Text("Peran di room ini (boleh kosong)") },
                            placeholder = { Text("mis. penulis naskah") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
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
        if (selected.isNotEmpty()) {
            item {
                Text(
                    text = "Leader room (wajib dipilih)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
            }
            item {
                Text(
                    text = "Leader = akun yang memegang memori room. Ketuk satu " +
                        "anggota di bawah — tidak ada leader otomatis, dan room " +
                        "tidak bisa dibuat sebelum leader dipilih. Leader bisa " +
                        "diganti kapan saja dari detail room tanpa kehilangan memori.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(
                eligible.filter { it.slotId in selected }.sortedBy { it.slotId },
                // Key per seksi (regresi crash v1.0.10): akun yang sama
                // sudah muncul di daftar anggota di atas — key mentah
                // slotId akan ganda dalam satu LazyColumn.
                key = { RelayRoom.leaderItemKey(it.slotId) },
            ) { account ->
                Card(
                    // Sama seperti kartu anggota di atas (BUG LIVE
                    // v1.0.9): seluruh baris memilih leader — ketuk
                    // nama/baris = pilih, sama seperti RadioButton.
                    // Ketuk langsung pada RadioButton hanya memicu
                    // RadioButton-nya (inner clickable menang).
                    onClick = { onLeaderChange(account.slotId) },
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(12.dp),
                    ) {
                        RadioButton(
                            selected = account.slotId == leaderSlotId,
                            onClick = { onLeaderChange(account.slotId) },
                        )
                        Column(modifier = Modifier.weight(1f)) {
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
                        }
                    }
                }
            }
        }
        item {
            Button(
                onClick = onNext,
                // Tombol lanjut nonaktif sampai leader dipilih secara
                // eksplisit (tanpa leader default).
                enabled = eligible.isNotEmpty() && leaderSlotId != null,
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
    leaderName: String?,
    leaderChosen: Boolean,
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
        if (leaderName != null) {
            item {
                Text(
                    text = "Leader room: $leaderName",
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
                            if (member.role.isNotBlank()) " — ${member.role}" else "",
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
                // Tombol buat nonaktif sampai leader dipilih secara
                // eksplisit (tanpa leader default).
                enabled = !creating && leaderChosen,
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
