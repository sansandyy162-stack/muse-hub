package com.masdien.musehub.ui.relay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.SignalWifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import com.masdien.musehub.core.AccountRegistry
import com.masdien.musehub.core.DownloadSaver
import com.masdien.musehub.core.OpenFileResult
import com.masdien.musehub.core.RealFileRepository
import com.masdien.musehub.core.formatFileSize
import com.masdien.musehub.core.relay.LiveTurnState
import com.masdien.musehub.core.relay.LiveTurnStateHolder
import com.masdien.musehub.core.relay.RelayEngine
import com.masdien.musehub.core.relay.RelayRoom
import com.masdien.musehub.core.relay.RelayRoomDeletion
import com.masdien.musehub.core.relay.RelayRoomManager
import com.masdien.musehub.core.relay.RelayService
import com.masdien.musehub.ui.theme.MuseHubColors
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Layar chat room relay (R3 — v1.0.9), sesuai referensi desain user
 * (docs/ROOM-UI-REFERENCE.md):
 *
 * - Header DINAMIS: panah kembali, avatar grup tumpuk (jumlah =
 *   anggota room), judul = nama room buatan user, subjudul "N Akun
 *   Aktif" mengikuti anggota, kanan ikon info + lonceng.
 * - Daftar pesan: kartu per akun (avatar + nama tebal + isi + jam),
 *   border gradien ungu-biru; bubble admin rata kanan gradien
 *   ungu-biru + centang + jam; entri [Sistem] teks kecil di tengah.
 * - Bar bawah: tombol [+] (menu aksi room), kolom input abu gelap
 *   placeholder "Ketik pesan antar agen...", tombol kirim lingkaran
 *   gradien ungu-biru.
 * - Tema: skema aplikasi (dark neon default / light proper) — warna
 *   permukaan + teks ikut MaterialTheme, BUKAN hardcode gelap.
 *
 * Perilaku round (R2, revisi paralel v1.0.13):
 * - Kirim → [RelayRoomManager.sendAdminMessage] (pesan langsung
 *   tampil di transkrip + masuk antrean) lalu
 *   [RelayService.drainQueue] (maxTurns = 10). TIDAK ADA LAGI
 *   pembatasan kirim (v1.0.19): tombol kirim aktif selama ada teks,
 *   tidak peduli ada round yang sedang berjalan di room ini maupun
 *   di room lain — pesan yang dikirim saat round berjalan menunggu
 *   di antrean (FIFO) dan dijawab begitu ada round kosong.
 * - Satu round = satu siaran paralel: pesan admin dikirim ke SEMUA
 *   anggota sekaligus, tiap anggota streaming jawabannya di
 *   koneksinya sendiri — layar ini merender satu kartu live per
 *   anggota yang sedang menulis, barengan.
 * - v1.0.16 — ROUND TIDAK LAGI DITAMPILKAN: tidak ada bar/spanduk/
 *   chip "Round berjalan" di layar ini. Round jalan di latar
 *   belakang (foreground service); yang tampil sebagai pengganti
 *   adalah STATUS KONEKSI tiap anggota (header, ketuk → dialog
 *   daftar online/offline) dan banner mengambang HANYA bila ada
 *   agen yang terputus (kegagalan koneksi).
 * - Bila status room RUNNING tapi service relay TIDAK berjalan
 *   (sistem membunuh service di tengah round), status di-reset
 *   OTOMATIS ke IDLE setelah 2x pengamatan berturut-turut (±4
 *   detik) + dicatat sebagai entri sistem — tanpa spanduk/tombol,
 *   supaya layar tidak pernah macet di RUNNING.
 * - Transkrip dibaca ulang dari [RoomStore] tiap 2 detik, jadi
 *   balasan + entri [Sistem] muncul begitu giliran selesai.
 * - Detail room: daftar anggota + perannya, dan aksi "tambah
 *   anggota" untuk akun login yang belum jadi anggota. Peran tiap
 *   anggota + topik room bisa diedit dari detail ini (v1.0.18 —
 *   "Ubah peran & topik"). TIDAK ADA lagi leader / memori room
 *   (v1.0.13). Hapus room (v1.0.14) juga dari detail ini — tombol
 *   "Hapus room" merah → dialog konfirmasi → kembali ke daftar room.
 * - v1.0.20 — 5 update room: (1) [+] bisa kirim gambar/file (photo
 *   picker / file picker → disalin ke folder "Muse Hub" → lampiran
 *   di transkrip; catatan lampiran masuk konteks prompt — jalur
 *   native TIDAK punya input gambar/file, jadi agen TIDAK menerima
 *   isi file/gambarnya langsung, hanya info file itu); (2) tekan
 *   lama pesan → [Salin] (teks asli ke clipboard) / [Balas]
 *   (kutipan + round berikutnya hanya dijawab agen yang dibalas,
 *   tanpa @mention; balasan ke pesan admin/sistem = broadcast);
 *   (3) bubble mengecil mengikuti teks (contek pola ldjx7:
 *   max-width 88%, padding 10/14, radius 15px, sudut ekor 4px);
 *   (4) jawaban agen dirender sesuai asli (case verbatim, **bold**,
 *   *italic*, tautan biru + bisa diklik — [RelayMarkdownText]);
 *   (5) label "Ronde" di samping nama agen di kartu DIHAPUS.
 * - v1.0.21 — swipe-kiri bubble untuk balas (ala WhatsApp): geser
 *   bubble agen/admin ke kiri melewati ambang → mode balas yang SAMA
 *   seperti tekan lama → [Balas] (kutipan + round berikutnya hanya
 *   dijawab agen yang dibalas); affordance ikon balas di belakang
 *   bubble mengikuti jari; tekan lama, scroll vertikal, dan ketuk
 *   tautan tidak terganggu; pesan sistem + kartu streaming live
 *   tidak bisa di-swipe-balas.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomChatScreen(
    roomId: String,
    onBack: () -> Unit,
    onOpenNotifications: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { RelayRoomManager.forContext(context) }

    var room by remember { mutableStateOf<RelayRoom.Room?>(null) }
    var names by remember { mutableStateOf(mapOf<String, String>()) }
    var serviceRunning by remember { mutableStateOf(true) }
    // Akun yang bisa ditambahkan ke room ini (login, belum anggota)
    // — dimuat ulang tiap refresh polling.
    var addable by remember {
        mutableStateOf<List<RelayRoomManager.MemberPreview>>(emptyList())
    }
    // v1.0.15: TextFieldValue (bukan String) supaya popup @mention
    // bisa menyisipkan "@Nama" tepat di posisi kursor.
    var message by remember { mutableStateOf(TextFieldValue("")) }
    var notice by remember { mutableStateOf<String?>(null) }
    var showPlusMenu by remember { mutableStateOf(false) }
    var showDetail by remember { mutableStateOf(false) }
    // v1.0.14: dialog konfirmasi hapus room (dari detail room).
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var roomMissing by remember { mutableStateOf(false) }
    // v1.0.16: status koneksi anggota — sesi login per slot (dibaca
    // segar tiap refresh) + dialog status + panduan koneksi ulang.
    var loggedInBySlot by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var showMemberStatus by remember { mutableStateOf(false) }
    var guideFor by remember {
        mutableStateOf<MemberConnection.MemberStatus?>(null)
    }
    // v1.0.16: id entri kegagalan koneksi yang banner "terputus"-nya
    // sudah ditutup user (satu sesi layar) — jangan tampilkan lagi.
    var dismissedDisconnectIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    // v1.0.16: berapa kali berturut-turut refresh melihat status
    // RUNNING yang basi (service mati) — reset otomatis setelah 2x
    // (±4 detik), supaya jeda start service tidak ikut di-reset.
    var staleObservations by remember { mutableStateOf(0) }
    // v1.0.20 — aksi pesan (tekan lama): dialog [Salin] / [Balas].
    var menuEntry by remember { mutableStateOf<MenuTarget?>(null) }
    // v1.0.20 — balasan yang sedang ditulis (null = pesan biasa).
    var replyTarget by remember { mutableStateOf<ReplyTarget?>(null) }
    // v1.0.20 — lampiran dari [+] yang menunggu dikirim (maks
    // MAX_PENDING_ATTACHMENTS per pesan).
    var pendingAttachments by remember {
        mutableStateOf<List<RelayRoom.AttachedFile>>(emptyList())
    }
    val clipboardManager = LocalClipboardManager.current
    val focusRequester = remember { FocusRequester() }
    // v1.0.21 — masuk mode balas untuk satu pesan: SATU-SATUNYA jalur
    // yang mengisi replyTarget — dipakai tekan lama → [Balas] MAUPUN
    // swipe-kiri bubble (ala WhatsApp). Round berikutnya hanya
    // dijawab agen yang pesannya dibalas (tanpa @mention), atau
    // broadcast bila yang dibalas pesan admin/sistem.
    fun startReply(target: MenuTarget) {
        replyTarget = ReplyTarget(
            entryId = target.entryId,
            slotId = target.slotId,
            displayName = target.displayName,
            snippet = target.rawText.take(
                RelayRoomManager.MAX_REPLY_QUOTE_LENGTH,
            ),
        )
        menuEntry = null
        focusRequester.requestFocus()
    }
    // v1.0.20 — lebar maksimum bubble (contek ldjx7 `.group-msg`:
    // max-width 88%): bubble mengecil mengikuti teks, tidak pernah
    // selebar layar penuh.
    val maxBubbleWidth: Dp =
        LocalConfiguration.current.screenWidthDp.dp * MAX_BUBBLE_FRACTION

    // v1.0.20 — pemilih gambar (photo picker) + pemilih file.
    // File yang dipilih disalin ke folder "Muse Hub" (jadi ikut
    // masuk menu File Download), lalu menunggu dikirim sebagai
    // lampiran pesan — BUKAN langsung terkirim saat dipilih.
    val pickImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) { savePickedUri(context, uri) }
                }.getOrElse { PickSaveResult.Failure(PickFailureReason.UNREADABLE) }
                when (result) {
                    is PickSaveResult.Success -> {
                        pendingAttachments = (pendingAttachments + result.file)
                            .take(MAX_PENDING_ATTACHMENTS)
                    }
                    is PickSaveResult.Failure -> {
                        // v1.0.35 (bug 5): jangan diam-diam gagal —
                        // beri tahu user penyebabnya supaya bisa bertindak.
                        notice = pickFailureMessage(result.reason, isImage = true)
                    }
                }
            }
        }
    }
    val pickFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) { savePickedUri(context, uri) }
                }.getOrElse { PickSaveResult.Failure(PickFailureReason.UNREADABLE) }
                when (result) {
                    is PickSaveResult.Success -> {
                        pendingAttachments = (pendingAttachments + result.file)
                            .take(MAX_PENDING_ATTACHMENTS)
                    }
                    is PickSaveResult.Failure -> {
                        notice = pickFailureMessage(result.reason, isImage = false)
                    }
                }
            }
        }
    }

    suspend fun refresh() {
        val r = withContext(Dispatchers.IO) { manager.getRoom(roomId) }
        val svc = withContext(Dispatchers.IO) { isRelayServiceRunning(context) }
        val add = withContext(Dispatchers.IO) {
            if (r != null) manager.addablePreviews(r) else emptyList()
        }
        val loggedIn = withContext(Dispatchers.IO) {
            if (r != null) {
                r.members.associate { it.slotId to manager.isSlotLoggedIn(it.slotId) }
            } else {
                emptyMap()
            }
        }
        room = r
        serviceRunning = svc
        addable = add
        loggedInBySlot = loggedIn
        if (r == null) roomMissing = true
        if (r != null) {
            names = withContext(Dispatchers.IO) { manager.detectedNamesFor(r) }
                .mapValues { (_, detected) -> RelayRoom.Display.displayName(detected) }
        }
        // v1.0.16: reset OTOMATIS status RUNNING yang basi (service
        // relay mati di tengah round) setelah 2x pengamatan
        // berturut-turut — tanpa spanduk/tombol (status round tidak
        // lagi ditampilkan). Sekali reset, pengamatan dimulai dari 0.
        if (r != null && RoomDisplay.isStaleRunning(r, svc)) {
            staleObservations += 1
            if (staleObservations >= 2) {
                staleObservations = 0
                withContext(Dispatchers.IO) {
                    runCatching {
                        manager.setRoundStatus(roomId, RelayRoom.RoundStatus.IDLE)
                        manager.appendMessage(
                            roomId, RelayRoom.SENDER_ADMIN,
                            "[Sistem] Status round di-reset otomatis — " +
                                "service relay tidak berjalan saat dicek, " +
                                "jadi round yang terpotong tidak bisa " +
                                "dilanjutkan. Kirim pesan baru untuk memulai lagi.",
                        )
                    }
                }
                runCatching { refresh() }
            }
        } else {
            staleObservations = 0
        }
        // v1.0.19: antrean tertunda diproses otomatis bila tidak ada
        // round berjalan (service mati + status IDLE) — mis. service
        // dibunuh sistem di tengah antrean, atau aplikasi dibuka lagi
        // dengan antrean yang belum habis. Pemicu ini aman dipanggil
        // tiap refresh: drainQueue idempotent (tidak melakukan
        // apa-apa bila worker penguras sudah berjalan / antrean kosong).
        if (r != null && r.roundStatus == RelayRoom.RoundStatus.IDLE && !svc) {
            val pending = withContext(Dispatchers.IO) { manager.hasPending(roomId) }
            if (pending) RelayService.drainQueue(context)
        }
    }

    // Poll store tiap 2 detik — transkrip ditulis R2 tiap giliran selesai.
    LaunchedEffect(roomId) {
        while (true) {
            // v1.0.10: guard — refresh polling TIDAK BOLEH mematikan
            // aplikasi. Dulu tanpa try/catch: satu throw di refresh()
            // (I/O file lintas proses, getRunningServices, dsb.) =
            // crash langsung. Ini kandidat TERKUAT crash live saat buat
            // relay (polling mulai tepat setelah room dibuat + chat room
            // dibuka). Iterasi yang gagal hanya dilewati; polling jalan
            // lagi 2 detik kemudian.
            runCatching { refresh() }
            delay(2_000)
        }
    }

    val currentRoom = room
    val stale = currentRoom != null &&
        RoomDisplay.isStaleRunning(currentRoom, serviceRunning)

    // Kartu live dikumpulkan di sini (dipakai status koneksi di
    // bawah juga, bukan hanya kartu streaming).
    val liveTurns by LiveTurnStateHolder.liveTurns.collectAsState()

    // v1.0.16: status koneksi tiap anggota (header + dialog) —
    // dihitung dari transkrip + kartu live + state sesi login.
    // Streaming = online; hasil giliran terakhir / sesi menentukan
    // sisanya (lihat MemberConnection).
    val memberStatuses = remember(currentRoom, names, loggedInBySlot, liveTurns) {
        val roomNow = currentRoom ?: return@remember emptyList()
        val streamingSlotIds = liveTurns
            .filter { it.roomId == roomId && it.state == LiveTurnState.STREAMING }
            .map { it.slotId }
            .toSet()
        MemberConnection.deriveStatuses(
            roomNow, names, streamingSlotIds, loggedInBySlot,
        )
    }

    // v1.0.16: banner mengambang "Agen X terputus" — hanya bila ada
    // kegagalan KONEKSI terbaru yang belum ditutup dan anggotanya
    // belum pulih. Round normal tidak memunculkan apa-apa.
    val pendingDisconnect = remember(currentRoom, names, dismissedDisconnectIds) {
        val roomNow = currentRoom ?: return@remember null
        MemberConnection.latestDisconnect(roomNow, names, dismissedDisconnectIds)
    }

    val listState = rememberLazyListState()
    val transcriptSize = currentRoom?.transcript?.size ?: 0
    LaunchedEffect(transcriptSize) {
        // v1.0.10: guard — scroll tidak boleh crash bila indeks
        // berubah di tengah jalan (race refresh polling 2 detik).
        if (transcriptSize > 0) runCatching { listState.scrollToItem(transcriptSize - 1) }
    }

    // Tampilan streaming live (v1.0.12, multi-slot sejak v1.0.13):
    // kartu-kartu giliran yang sedang berjalan — teks parsial mengalir
    // dari LiveTurnStateHolder (diisi RelayService dari callback
    // onTurnProgress engine). Satu round paralel = BEBERAPA kartu
    // sekaligus, satu per anggota yang sedang menulis. Kartu-kartu
    // ini BUKAN dari store, jadi tidak berkelahi dengan polling
    // refresh 2 detik; polling hanya dipakai untuk mendeteksi entri
    // final sudah masuk transkrip (lalu kartu live disembunyikan).
    // Disembunyikan juga bila status round basi (service mati di
    // tengah round — giliran itu tidak akan pernah selesai).
    val visibleLiveTurns = remember(liveTurns, currentRoom, stale, names) {
        val roomNow = currentRoom ?: return@remember emptyList()
        if (stale) return@remember emptyList()
        liveTurns.filter { lt ->
            lt.roomId == roomId &&
                !LiveTurnStateHolder.isTurnResolved(
                    lt, roomNow.transcript, names[lt.slotId],
                ) &&
                !LiveTurnStateHolder.isStaleFinished(lt)
        }
    }
    val transcriptItems = if (currentRoom != null) {
        RoomDisplay.mapTranscript(currentRoom!!, names)
    } else {
        emptyList()
    }

    // Scroll ke kartu live saat giliran baru mulai / selesai — tapi
    // JANGAN saat teks parsial bertambah (terlalu sering; itu urusan
    // efek ikuti-teks di bawah).
    val liveKey = visibleLiveTurns.joinToString(",") {
        "${it.slotId}:${it.turnNumber}:${it.state}"
    }
    LaunchedEffect(liveKey) {
        if (visibleLiveTurns.isNotEmpty()) {
            // Kartu live ada setelah indeks transcriptItems.size.
            runCatching { listState.scrollToItem(transcriptItems.size) }
        }
    }

    // Ikuti teks yang mengalir: bila pengguna sudah di bawah, geser
    // ke kartu live saat teks bertambah; bila ia sedang membaca pesan
    // lama, jangan rebut scroll-nya.
    val liveTextLength = visibleLiveTurns.sumOf { it.text.length }
    LaunchedEffect(liveTextLength) {
        if (visibleLiveTurns.none { it.state == LiveTurnState.STREAMING }) {
            return@LaunchedEffect
        }
        val layout = listState.layoutInfo
        val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index
            ?: return@LaunchedEffect
        val total = layout.totalItemsCount
        if (total > 0 && lastVisible >= total - 2) {
            runCatching { listState.scrollToItem(total - 1) }
        }
    }

    // Saran @mention (v1.0.15): saat pengguna sedang mengetik "@..."
    // di kolom input, tampilkan popup berisi @all + nama-nama anggota;
    // ketuk untuk menyisipkan mention di posisi kursor.
    val mentionState = remember(message, currentRoom, names) {
        computeMentionState(message, currentRoom, names)
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            if (currentRoom != null) {
                RoomHeader(
                    room = currentRoom!!,
                    names = names,
                    statuses = memberStatuses,
                    onBack = onBack,
                    onInfo = { showDetail = true },
                    onBell = onOpenNotifications,
                    // v1.0.16: ketuk header (nama + status) → dialog
                    // daftar anggota online/offline.
                    onStatusClick = { showMemberStatus = true },
                )
            }
        },
        bottomBar = {
            if (currentRoom != null) {
                Column {
                    // v1.0.16: TIDAK ADA lagi spanduk status round di
                    // sini (bar "Round berjalan" + tombol "Berhenti",
                    // spanduk "X sedang menulis", spanduk status basi,
                    // dan spanduk "round di room lain" semuanya
                    // dihapus — round jalan di latar belakang, tanpa
                    // keterangan tampil). Yang tersisa di bar bawah:
                    // pemberitahuan singkat (transien, hilang saat
                    // mengetik), popup @mention, dan bar input.
                    // Status round basi di-reset OTOMATIS di refresh().
                    if (notice != null) {
                        Text(
                            text = notice!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                    // Popup saran @mention (v1.0.15): muncul saat
                    // pengguna mengetik "@..." — ketuk untuk menyisipkan.
                    if (mentionState.suggestions.isNotEmpty() && mentionState.atIndex != null) {
                        val atIdx = mentionState.atIndex
                        MentionSuggestionPopup(
                            suggestions = mentionState.suggestions,
                            onPick = { token ->
                                message = insertMention(message, atIdx, token)
                            },
                        )
                    }
                    // v1.0.20 — bar balasan: kutipan pesan yang
                    // sedang dibalas + tombol batal.
                    if (replyTarget != null) {
                        ReplyBar(
                            target = replyTarget!!,
                            onCancel = { replyTarget = null },
                        )
                    }
                    // v1.0.20 — lampiran dari [+] yang menunggu dikirim.
                    if (pendingAttachments.isNotEmpty()) {
                        PendingAttachmentsRow(
                            attachments = pendingAttachments,
                            onRemove = { file ->
                                pendingAttachments = pendingAttachments - file
                            },
                        )
                    }
                    InputBar(
                        message = message,
                        onMessageChange = { message = it; notice = null },
                        // v1.0.20: kirim aktif bila ada teks ATAU
                        // lampiran — pesan yang hanya berisi
                        // gambar/file boleh dikirim tanpa caption.
                        sendEnabled = message.text.isNotBlank() ||
                            pendingAttachments.isNotEmpty(),
                        focusRequester = focusRequester,
                        onSend = {
                            val text = message.text.trim()
                            val attachments = pendingAttachments
                            if (text.isEmpty() && attachments.isEmpty()) return@InputBar
                            val target = replyTarget
                            val note = if (attachments.isNotEmpty()) {
                                buildAttachmentNote(attachments)
                            } else {
                                null
                            }
                            // Round sedang berjalan (di room ini / di
                            // room lain) hanya menentukan TEKS
                            // pemberitahuan — bukan boleh/tidaknya kirim.
                            val roundBusy = currentRoom?.roundStatus ==
                                RelayRoom.RoundStatus.RUNNING || serviceRunning
                            scope.launch {
                                val sent = runCatching {
                                    withContext(Dispatchers.IO) {
                                        manager.sendAdminMessage(
                                            roomId,
                                            text,
                                            replyToId = target?.entryId,
                                            replyToSlotId = target?.slotId,
                                            replyToText = target?.snippet,
                                            attachments = attachments,
                                            attachmentNote = note,
                                        )
                                    }
                                }.getOrNull() != null
                                if (sent) {
                                    RelayService.drainQueue(context)
                                    message = TextFieldValue("")
                                    pendingAttachments = emptyList()
                                    replyTarget = null
                                    notice = if (roundBusy) {
                                        "Pesan masuk antrean — dijawab " +
                                            "setelah balasan yang berjalan selesai."
                                    } else {
                                        "Pesan dikirim — balasan anggota muncul di sini."
                                    }
                                } else {
                                    notice = "Gagal mengirim pesan."
                                }
                                runCatching { refresh() }
                            }
                        },
                        onPlusClick = { showPlusMenu = true },
                    )
                    DropdownMenu(
                        expanded = showPlusMenu,
                        onDismissRequest = { showPlusMenu = false },
                    ) {
                        // v1.0.20 — kirim gambar/file dari [+]:
                        // dipilih dulu, menunggu dikirim bersama
                        // pesan (bukan langsung terkirim).
                        DropdownMenuItem(
                            text = { Text("Kirim gambar") },
                            onClick = {
                                showPlusMenu = false
                                pickImageLauncher.launch(
                                    PickVisualMediaRequest(
                                        ActivityResultContracts.PickVisualMedia.ImageOnly,
                                    ),
                                )
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Kirim file") },
                            onClick = {
                                showPlusMenu = false
                                pickFileLauncher.launch("*/*")
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Lihat anggota") },
                            onClick = { showPlusMenu = false; showDetail = true },
                        )
                        // v1.0.16: status koneksi anggota (online/offline).
                        DropdownMenuItem(
                            text = { Text("Lihat status agen") },
                            onClick = { showPlusMenu = false; showMemberStatus = true },
                        )
                    }
                }
            }
        },
    ) { padding ->
        when {
            roomMissing -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = "Room tidak ditemukan",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Room ini mungkin sudah dihapus.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            currentRoom == null -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) { androidx.compose.material3.CircularProgressIndicator() }
            else -> {
                val items = transcriptItems
                // v1.0.16: banner mengambang "Agen X terputus" di atas
                // transkrip — HANYA bila ada kegagalan koneksi terbaru
                // yang belum ditutup dan anggotanya belum pulih.
                // Ketuk → dialog status agen; X → tutup banner.
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                ) {
                    if (pendingDisconnect != null) {
                        DisconnectBanner(
                            event = pendingDisconnect,
                            onOpenStatus = { showMemberStatus = true },
                            onDismiss = {
                                dismissedDisconnectIds =
                                    dismissedDisconnectIds + pendingDisconnect.entryId
                            },
                        )
                    }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                    // Transkrip hanya bertambah (append) — indeks stabil.
                    items(items.size) { index ->
                        when (val item = items[index]) {
                            is RoomDisplay.RoomMessageItem.MemberMessage ->
                                MemberCard(
                                    item = item,
                                    maxBubbleWidth = maxBubbleWidth,
                                    // v1.0.20: tekan lama → menu
                                    // [Salin] / [Balas].
                                    onLongPress = {
                                        menuEntry = MenuTarget(
                                            entryId = item.entryId,
                                            rawText = item.text,
                                            slotId = item.slotId,
                                            displayName = item.displayName,
                                        )
                                    },
                                    // v1.0.21: swipe kiri bubble →
                                    // mode balas (jalur yang sama
                                    // dengan tekan lama → [Balas]).
                                    onSwipeToReply = {
                                        startReply(
                                            MenuTarget(
                                                entryId = item.entryId,
                                                rawText = item.text,
                                                slotId = item.slotId,
                                                displayName = item.displayName,
                                            ),
                                        )
                                    },
                                )
                            is RoomDisplay.RoomMessageItem.AdminMessage ->
                                AdminBubble(
                                    item = item,
                                    maxBubbleWidth = maxBubbleWidth,
                                    // v1.0.20: balasan menampilkan
                                    // "Membalas <nama>" — BUKAN label
                                    // mention. Pesan biasa tetap pakai
                                    // "Ditujukan ke" (v1.0.15).
                                    targetLabel = if (item.replyToSlotId != null) {
                                        "Membalas ${item.replyToName ?: "anggota"}"
                                    } else {
                                        RelayEngine.targetDescription(
                                            item.text,
                                            currentRoom.members,
                                            names,
                                            names,
                                        )
                                    },
                                    onLongPress = {
                                        menuEntry = MenuTarget(
                                            entryId = item.entryId,
                                            rawText = item.text,
                                            slotId = null,
                                            displayName = "Admin",
                                        )
                                    },
                                    // v1.0.21: swipe kiri bubble →
                                    // mode balas (balasan ke pesan
                                    // admin = broadcast, seperti
                                    // tekan lama → [Balas]).
                                    onSwipeToReply = {
                                        startReply(
                                            MenuTarget(
                                                entryId = item.entryId,
                                                rawText = item.text,
                                                slotId = null,
                                                displayName = "Admin",
                                            ),
                                        )
                                    },
                                )
                            is RoomDisplay.RoomMessageItem.SystemMessage ->
                                SystemNote(
                                    item = item,
                                    onLongPress = {
                                        menuEntry = MenuTarget(
                                            entryId = item.entryId,
                                            rawText = item.text,
                                            slotId = null,
                                            displayName = "Sistem",
                                        )
                                    },
                                )
                        }
                    }
                    // Kartu live (v1.0.12, multi-slot sejak v1.0.13):
                    // giliran-giliran yang sedang streaming — BUKAN
                    // entri transkrip, jadi key-nya ("live:<slot>:…")
                    // tidak akan bentrok dengan item transkrip maupun
                    // antar kartu live (satu per slot anggota).
                    visibleLiveTurns.forEach { live ->
                        item(key = "live:${live.roomId}:${live.slotId}:${live.turnNumber}") {
                            StreamingMemberCard(
                                slotId = live.slotId,
                                displayName = names[live.slotId]
                                    ?: RelayRoom.Display.DETECTING_LABEL,
                                role = currentRoom!!.members
                                    .firstOrNull { it.slotId == live.slotId }
                                    ?.role.orEmpty(),
                                text = live.text,
                                streaming = live.state == LiveTurnState.STREAMING,
                                maxBubbleWidth = maxBubbleWidth,
                            )
                        }
                    }
                }
                }
            }
        }

        if (showMemberStatus && currentRoom != null) {
            MemberStatusDialog(
                room = currentRoom!!,
                statuses = memberStatuses,
                onGuide = { status -> guideFor = status },
                onDismiss = { showMemberStatus = false },
            )
        }

        if (guideFor != null) {
            ReconnectGuideDialog(
                status = guideFor!!,
                onDismiss = { guideFor = null },
            )
        }

        if (showDetail && currentRoom != null) {
            RoomDetailDialog(
                room = currentRoom!!,
                names = names,
                addable = addable,
                onAddMember = { slotId ->
                    scope.launch {
                        // v1.0.10: guard — tambah anggota tidak boleh crash.
                        runCatching {
                            withContext(Dispatchers.IO) {
                                manager.addMember(roomId, slotId)
                            }
                        }.onSuccess {
                            notice = "Anggota baru ditambahkan ke room."
                        }.onFailure {
                            notice = it.message ?: "Gagal menambahkan anggota."
                        }
                        runCatching { refresh() }
                    }
                },
                // v1.0.18: simpan peran + topik yang diedit admin —
                // giliran berikutnya memakai peran baru ini.
                onSaveRoles = { newTopic, newRoles ->
                    scope.launch {
                        val ok = runCatching {
                            withContext(Dispatchers.IO) {
                                manager.updateTopic(roomId, newTopic)
                                newRoles.forEach { (slotId, role) ->
                                    manager.updateMemberRole(roomId, slotId, role)
                                }
                            }
                        }.isSuccess
                        notice = if (ok) {
                            "Peran & topik room disimpan."
                        } else {
                            "Gagal menyimpan peran & topik."
                        }
                        runCatching { refresh() }
                    }
                },
                // v1.0.14: hapus room dari detail — dialog konfirmasi
                // dulu (DeleteRoomDialog), baru benar-benar dihapus.
                onDeleteRoom = { showDetail = false; showDeleteConfirm = true },
                onDismiss = { showDetail = false },
            )
        }

        // v1.0.20 — aksi pesan (tekan lama): [Salin] menyalin teks
        // ASLI ke clipboard; [Balas] mengisi bar balasan di atas
        // composer — round berikutnya hanya dijawab agen yang
        // pesannya dibalas (tanpa @mention), atau broadcast bila yang
        // dibalas pesan admin/sistem.
        if (menuEntry != null) {
            val target = menuEntry!!
            AlertDialog(
                onDismissRequest = { menuEntry = null },
                title = { Text("Aksi pesan") },
                text = {
                    Text(
                        text = target.rawText.take(200),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        clipboardManager.setText(AnnotatedString(target.rawText))
                        menuEntry = null
                        notice = "Pesan disalin."
                    }) { Text("Salin") }
                },
                dismissButton = {
                    TextButton(onClick = { startReply(target) }) { Text("Balas") }
                },
            )
        }

        // v1.0.14: konfirmasi hapus room — setelah terhapus, kembali
        // ke daftar room (room ini sudah tidak ada lagi).
        if (showDeleteConfirm && currentRoom != null) {
            val target = currentRoom!!
            DeleteRoomDialog(
                roomName = target.name,
                isRunning = target.roundStatus == RelayRoom.RoundStatus.RUNNING,
                onConfirm = {
                    showDeleteConfirm = false
                    scope.launch {
                        val ok = runCatching {
                            withContext(Dispatchers.IO) {
                                RelayRoomDeletion.forContext(context).deleteRoom(roomId)
                            }
                        }.getOrDefault(false)
                        if (ok) {
                            onBack()
                        } else {
                            notice = "Gagal menghapus room \"${target.name}\"."
                        }
                    }
                },
                onDismiss = { showDeleteConfirm = false },
            )
        }
    }
}

/** Gradien ungu → biru (referensi desain room). */
private val relayGradient: Brush
    get() = Brush.linearGradient(
        listOf(MuseHubColors.NeonPurple, MuseHubColors.NeonBlue),
    )

// ------------------------------------------------------------------
// v1.0.20 — bubble mengecil mengikuti teks (contek ldjx7)
// ------------------------------------------------------------------

/**
 * Lebar maksimum bubble sebagai fraksi lebar layar (contek ldjx7
 * `.group-msg`: max-width 88%). Bubble membungkus konten sampai
 * batas ini, lalu teks membungkus ke baris berikut — tidak pernah
 * selebar layar penuh untuk teks pendek.
 */
private const val MAX_BUBBLE_FRACTION = 0.88f

/** Jumlah maksimum lampiran per pesan (v1.0.20). */
private const val MAX_PENDING_ATTACHMENTS = 5

/**
 * Bentuk bubble kartu agen (contek ldjx7 `.group-bubble.assistant`:
 * radius 15px, sudut ekor atas-kiri 4px).
 */
private val memberBubbleShape = RoundedCornerShape(
    topStart = 4.dp, topEnd = 15.dp, bottomEnd = 15.dp, bottomStart = 15.dp,
)
private val memberBubbleInnerShape = RoundedCornerShape(
    topStart = 3.dp, topEnd = 13.5.dp, bottomEnd = 13.5.dp, bottomStart = 13.5.dp,
)

/**
 * Bentuk bubble admin (contek ldjx7 `.group-bubble.user`: radius
 * 15px, sudut ekor atas-kanan 4px).
 */
private val adminBubbleShape = RoundedCornerShape(
    topStart = 15.dp, topEnd = 4.dp, bottomEnd = 15.dp, bottomStart = 15.dp,
)

/** Sasaran menu aksi pesan (tekan lama) — v1.0.20. */
private data class MenuTarget(
    val entryId: String,
    /** Teks ASLI pesan (yang disalin / dikutip — tanpa render). */
    val rawText: String,
    /** Slot anggota yang pesannya ditekan (null = pesan admin/sistem). */
    val slotId: String?,
    val displayName: String,
)

/** Balasan yang sedang ditulis (v1.0.20). */
private data class ReplyTarget(
    val entryId: String,
    /** Slot anggota yang dibalas (null = balasan ke pesan admin/sistem → broadcast). */
    val slotId: String?,
    val displayName: String,
    val snippet: String,
)

/** Ekstensi gambar (untuk thumbnail + label jenis lampiran). */
private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic")

/** True bila [name] adalah file gambar (dari ekstensinya). */
private fun isImageName(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

/**
 * Catatan lampiran untuk konteks prompt (v1.0.20): "Lampiran:
 * foto.jpg (gambar, 1,2 MB); doc.pdf (file, 300 KB)".
 */
private fun buildAttachmentNote(attachments: List<RelayRoom.AttachedFile>): String =
    "Lampiran: " + attachments.joinToString("; ") { file ->
        val kind = if (isImageName(file.name)) "gambar" else "file"
        val size = file.sizeBytes?.let { formatFileSize(it) } ?: "ukuran tidak diketahui"
        "${file.name} ($kind, $size)"
    }

/**
 * Hasil salinan file dari picker (v1.0.35, bug 5) — alasan gagal
 * dibedakan supaya pesan ke user spesifik, bukan satu "Gagal
 * membaca gambar." untuk semua penyebab.
 */
sealed interface PickSaveResult {
    data class Success(val file: RelayRoom.AttachedFile) : PickSaveResult
    data class Failure(val reason: PickFailureReason) : PickSaveResult
}

/** Penyebab gagal menyalin file dari picker (v1.0.35, bug 5). */
enum class PickFailureReason {
    /** Izin baca URI picker sudah kedaluwarsa — pilih lagi. */
    PERMISSION,
    /** Isi tidak bisa dibaca (mis. foto cloud belum terunduh). */
    UNREADABLE,
    /** File melebihi batas 200 MB. */
    TOO_LARGE,
    /** Gagal menulis ke Downloads. */
    STORAGE,
}

/**
 * Pesan kegagalan per alasan (v1.0.35, bug 5) — pure, unit-testable.
 * [isImage] = true untuk pemilih gambar, false untuk pemilih file.
 */
internal fun pickFailureMessage(reason: PickFailureReason, isImage: Boolean): String {
    val kind = if (isImage) "gambar" else "file"
    return when (reason) {
        PickFailureReason.PERMISSION ->
            "Izin baca $kind kedaluwarsa — pilih lagi ${kind}nya."
        PickFailureReason.UNREADABLE ->
            if (isImage) {
                "Gambar tidak bisa dibaca — mungkin belum terunduh dari cloud. " +
                    "Buka dulu di galeri, lalu pilih lagi."
            } else {
                "File tidak bisa dibaca — coba pilih lagi."
            }
        PickFailureReason.TOO_LARGE -> "File terlalu besar (maks 200 MB)."
        PickFailureReason.STORAGE ->
            "Gagal menyimpan $kind — periksa ruang penyimpanan."
    }
}

/**
 * Nama file cadangan bila query metadata picker gagal (v1.0.35,
 * bug 5) — dari segmen terakhir URI + ekstensi MIME. Pure,
 * unit-testable. Sebelumnya query null langsung menggagalkan
 * seluruh salinan walau isinya sebenarnya bisa dibaca.
 */
internal fun derivePickedFileName(uriString: String, mimeType: String): String {
    val last = uriString.substringAfterLast('/').substringAfterLast(':').trim()
    val base = last.ifBlank { "file" }
    return DownloadSaver.sanitizeFilename(base, mimeType)
}

/**
 * Salin file yang dipilih dari picker ke subfolder "Muse Hub" di
 * Downloads (v1.0.20) dan kembalikan sebagai [RelayRoom.AttachedFile]
 * lokal (siap dilampirkan ke pesan + dibuka via openFile).
 * Stream diserahkan ke [DownloadSaver.saveStreamToDownloads] (ditutup
 * di sana).
 *
 * v1.0.35 (bug 5 — kenapa "kadang bisa, kadang tidak"):
 * - `SIZE` dari `OpenableColumns` TIDAK dipakai sebagai kontrak byte
 *   (`contentLength = -1`): untuk foto cloud/Google Photos, SIZE
 *   adalah perkiraan — byte aktual bisa berbeda, dan pemeriksaan
 *   "unduhan tidak lengkap" di `copyStream` melempar lalu salinan
 *   gagal. Foto lokal (SIZE akurat) selalu lolos — makanya intermiten.
 * - Query metadata yang gagal TIDAK LAGI menggagalkan salinan:
 *   nama diambil dari URI + MIME.
 * - `SecurityException` (izin URI kedaluwarsa) dibedakan dari isi
 *   yang tidak bisa dibaca — pesan ke user spesifik per penyebab.
 */
private suspend fun savePickedUri(context: Context, uri: Uri): PickSaveResult {
    val resolver = context.contentResolver
    var displayName = ""
    var sizeBytes: Long? = null
    var mimeType = ""
    try {
        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) displayName = cursor.getString(nameIdx).orEmpty()
                if (sizeIdx >= 0) sizeBytes = cursor.getLong(sizeIdx).takeIf { it > 0 }
            }
        }
    } catch (e: Exception) {
        // Metadata gagal — lanjut dengan nama cadangan (bukan gagal).
    }
    try {
        mimeType = resolver.getType(uri).orEmpty()
    } catch (e: Exception) {
        // Abaikan — MIME kosong ditangani di bawah.
    }
    if (sizeBytes != null && sizeBytes > DownloadSaver.MAX_REMOTE_DOWNLOAD_BYTES) {
        return PickSaveResult.Failure(PickFailureReason.TOO_LARGE)
    }
    val fileName = displayName.ifBlank { derivePickedFileName(uri.toString(), mimeType) }
    val input = try {
        resolver.openInputStream(uri)
    } catch (e: SecurityException) {
        return PickSaveResult.Failure(PickFailureReason.PERMISSION)
    } catch (e: Exception) {
        return PickSaveResult.Failure(PickFailureReason.UNREADABLE)
    } ?: return PickSaveResult.Failure(PickFailureReason.UNREADABLE)
    val savedName = input.use {
        DownloadSaver.saveStreamToDownloads(
            context, it, fileName,
            mimeType.ifBlank { "*/*" },
            // SIZE picker tidak bisa dipercaya (lihat atas) — jangan
            // pakai sebagai kontrak byte.
            contentLength = -1L,
        )
    } ?: return PickSaveResult.Failure(PickFailureReason.STORAGE)
    // Jalur File API ke file yang sama (dipakai localPath — pola
    // yang sama dipakai TurnFileDetector + openFile).
    val localPath = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        "${DownloadSaver.MUSE_HUB_SUBDIR}/$savedName",
    ).absolutePath
    val savedSize = File(localPath).takeIf { it.isFile }?.length()?.takeIf { it > 0 }
        ?: sizeBytes
    return PickSaveResult.Success(
        RelayRoom.AttachedFile(
            name = savedName,
            sizeBytes = savedSize,
            localPath = localPath,
        ),
    )
}

/**
 * Decode bitmap kecil (maks [maxPx] di sisi terpanjang) untuk
 * thumbnail kartu file gambar. Null bila gagal (file rusak /
 * bukan gambar). Dipakai [AttachedFileCard].
 */
private fun decodeSampledBitmap(path: String, maxPx: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    if (longest <= 0) return null
    var sample = 1
    while (longest / sample > maxPx) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeFile(path, opts)
}

/** Bar balasan di atas composer (v1.0.20): "Membalas <nama>: <kutipan>" + batal. */
@Composable
private fun ReplyBar(
    target: ReplyTarget,
    onCancel: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Membalas ${target.displayName}: ${target.snippet}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        IconButton(
            onClick = onCancel,
            modifier = Modifier.size(28.dp),
        ) {
            Icon(Icons.Filled.Close, contentDescription = "Batal membalas")
        }
    }
}

/** Baris lampiran yang menunggu dikirim (v1.0.20): chip nama file + tombol hapus. */
@Composable
private fun PendingAttachmentsRow(
    attachments: List<RelayRoom.AttachedFile>,
    onRemove: (RelayRoom.AttachedFile) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        attachments.forEach { file ->
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(start = 10.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 160.dp),
                )
                IconButton(
                    onClick = { onRemove(file) },
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "Hapus lampiran")
                }
            }
        }
    }
}

/**
 * Header chat room (v1.0.16): panah kembali, avatar grup tumpuk,
 * nama room + subjudul status koneksi ("N Akun Aktif • Semua
 * online" / "• 2 online, 1 offline") dengan titik hijau/merah.
 * TIDAK ADA lagi suffix "• Round berjalan" — status round tidak
 * dirender. Ketuk area nama/subjudul → dialog daftar anggota
 * online/offline ([onStatusClick]).
 */
@Composable
private fun RoomHeader(
    room: RelayRoom.Room,
    names: Map<String, String>,
    statuses: List<MemberConnection.MemberStatus>,
    onBack: () -> Unit,
    onInfo: () -> Unit,
    onBell: () -> Unit,
    onStatusClick: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "Kembali")
            }
            StackedAvatars(room = room, names = names)
            Spacer(modifier = Modifier.width(10.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable { onStatusClick() },
            ) {
                Text(
                    text = room.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val allOnline = statuses.isNotEmpty() &&
                        statuses.all { it.status == MemberConnection.Status.ONLINE }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(
                                if (allOnline) Color(0xFF22C55E)
                                else MaterialTheme.colorScheme.error,
                            ),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = MemberConnection.headerSubtitle(
                            room.activeLabel, statuses,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                        maxLines = 1,
                    )
                }
            }
            IconButton(onClick = onInfo) {
                Icon(Icons.Filled.Info, contentDescription = "Detail room")
            }
            IconButton(onClick = onBell) {
                Icon(Icons.Filled.Notifications, contentDescription = "Notifikasi")
            }
        }
    }
}

/** Avatar grup tumpuk — jumlahnya mengikuti anggota room. */
@Composable
private fun StackedAvatars(room: RelayRoom.Room, names: Map<String, String>) {
    val shown = room.members.take(5)
    val extra = room.members.size - shown.size
    val avatarSize = 32.dp
    val step = 20.dp
    val totalWidth = avatarSize + step * (shown.size - 1).coerceAtLeast(0) +
        if (extra > 0) step else 0.dp
    Box(
        modifier = Modifier
            .width(totalWidth)
            .height(avatarSize),
    ) {
        shown.forEachIndexed { index, member ->
            val displayName = names[member.slotId]
                ?: RelayRoom.Display.DETECTING_LABEL
            Box(
                modifier = Modifier
                    .offset(x = step * index)
                    .size(avatarSize)
                    .clip(CircleShape)
                    .background(Color(RoomDisplay.avatarAccentArgb(member.slotId)))
                    .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = RelayRoom.Display.avatarInitial(displayName),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
            }
        }
        if (extra > 0) {
            Box(
                modifier = Modifier
                    .offset(x = step * shown.size)
                    .size(avatarSize)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+$extra",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

/**
 * Kartu satu giliran relay — border gradien ungu-biru (referensi).
 *
 * v1.0.20:
 * - TIDAK ADA lagi label "Ronde" di samping nama agen (perintah
 *   user) — nama tampil bersih; nomor ronde tetap tersimpan di
 *   model (dipakai mesin), hanya tidak dirender.
 * - Bubble MENGECIL mengikuti teks (contek ldjx7 `.group-msg`:
 *   max-width 88%, padding 10/14, radius 15px, sudut ekor
 *   atas-kiri 4px) — bukan lagi kartu selebar layar untuk teks pendek.
 * - Teks dirender [RelayMarkdownText] (case verbatim, **bold**,
 *   *italic*, tautan biru + bisa diklik).
 * - Tekan lama isi kartu → menu [Salin] / [Balas].
 * - v1.0.21: swipe kiri bubble → mode balas (ala WhatsApp) —
 *   affordance ikon balas di belakang bubble; jalur balas yang
 *   dipakai SAMA dengan tekan lama → [Balas].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MemberCard(
    item: RoomDisplay.RoomMessageItem.MemberMessage,
    maxBubbleWidth: Dp,
    onLongPress: () -> Unit,
    onSwipeToReply: () -> Unit = {},
) {
    val swipeState = rememberSwipeReplyState()
    // Scope animasi kembali — PointerInputScope bukan CoroutineScope.
    val swipeScope = rememberCoroutineScope()
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopStart,
    ) {
        // v1.0.21 — affordance balas di belakang bubble (kanan):
        // hanya tampil saat bubble digeser ke kiri.
        if (swipeState.progress > 0f) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp),
            ) {
                SwipeReplyAffordance(progress = swipeState.progress)
            }
        }
        Box(
            modifier = Modifier
                .widthIn(max = maxBubbleWidth)
                .offset { IntOffset(swipeState.offset.value.roundToInt(), 0) }
                .swipeLeftToReply(swipeState, swipeScope, onSwipeToReply)
                .background(relayGradient, memberBubbleShape)
                .padding(1.5.dp),
        ) {
            Row(
                modifier = Modifier
                    .background(
                        MaterialTheme.colorScheme.surface,
                        memberBubbleInnerShape,
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color(RoomDisplay.avatarAccentArgb(item.slotId))),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = item.initial,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .combinedClickable(onClick = {}, onLongClick = onLongPress),
                ) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    if (item.role.isNotBlank()) {
                        Text(
                            text = item.role,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    RelayMarkdownText(
                        text = item.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        linkColor = relayLinkColor(),
                    )
                    // v1.0.19: kartu file hasil giliran ini — nama +
                    // ukuran; ketuk → buka (lokal) / unduh dulu lalu buka
                    // (tautan jarak jauh). Tanpa file = tanpa kartu.
                    if (item.files.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        item.files.forEach { file ->
                            AttachedFileCard(file = file)
                            Spacer(modifier = Modifier.height(6.dp))
                        }
                    }
                    Text(
                        text = item.clock,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                        textAlign = TextAlign.End,
                    )
                }
            }
        }
    }
}

/**
 * Kartu file hasil giliran (v1.0.19) — lencana ekstensi + nama +
 * ukuran ("Tautan unduh" bila ukuran belum diketahui). Ketuk:
 * - file lokal → buka via RealFileRepository.openFile (pola v1.0.8:
 *   .apk tanpa izin "Install aplikasi tak dikenal" diarahkan ke
 *   Settings, bukan toast gagal generik);
 * - tautan jarak jauh → unduh dulu ke folder "Muse Hub" (jadi ikut
 *   masuk menu File Download), lalu buka. Selama mengunduh, kartu
 *   menampilkan spinner + "Mengunduh…" dan tidak bisa diketuk lagi.
 */
@Composable
private fun AttachedFileCard(file: RelayRoom.AttachedFile) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloading by remember { mutableStateOf(false) }
    val ext = file.name.substringAfterLast('.', "")
        .uppercase().take(4).ifBlank { "FILE" }
    val sizeLabel = file.sizeBytes?.let { formatFileSize(it) }
        ?: if (file.isRemote) "Tautan unduh" else "—"
    // v1.0.20 — thumbnail untuk file gambar lokal (decode kecil,
    // maks 112px di sisi terpanjang, di thread IO; gagal = lencana
    // ekstensi seperti biasa).
    val isImage = isImageName(file.name)
    val thumb by produceState<Bitmap?>(initialValue = null, file.localPath, isImage) {
        value = if (isImage && file.isLocal) {
            withContext(Dispatchers.IO) {
                runCatching { decodeSampledBitmap(file.localPath!!, 112) }.getOrNull()
            }
        } else {
            null
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = !downloading) {
                scope.launch {
                    openAttachedFile(context, file) { downloading = it }
                }
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (thumb != null) {
            Image(
                bitmap = thumb!!.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(8.dp)),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(relayGradient),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = ext,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (downloading) "Mengunduh…" else sizeLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (downloading) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
            )
        } else {
            Text(
                text = if (file.isRemote) "Unduh" else "Buka",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/**
 * Buka satu kartu file (v1.0.19) — dipanggil dari [AttachedFileCard].
 * Lokal: openFile langsung; bila id "file:<path>" tidak cocok dengan
 * entri hasil scan (API 29+: MediaStore memakai id "ms:<rowId>"),
 * fallback ke entri hasil scan dengan nama yang sama.
 * Jarak jauh: unduh dulu ke folder "Muse Hub"
 * ([DownloadSaver.downloadUrlToDownloads], streaming, maks
 * 200 MB), lalu openFile dengan nama hasil unduhan. [onDownloading]
 * dipanggil true/false selama mengunduh (untuk spinner kartu).
 * Toast hanya untuk kegagalan / izin install — sukses diam saja
 * (aplikasi penangan langsung terbuka).
 */
private suspend fun openAttachedFile(
    context: Context,
    file: RelayRoom.AttachedFile,
    onDownloading: (Boolean) -> Unit,
) {
    val repository = RealFileRepository(context)
    if (file.isLocal) {
        var result = repository.openFile("file:${file.localPath}")
        if (result == OpenFileResult.Failed) {
            // Fallback: file sudah terdaftar di MediaStore (API 29+)
            // dengan id "ms:<rowId>" — buka lewat entri hasil scan
            // yang namanya sama.
            val scannedId = runCatching {
                repository.listFiles(null)
                    .firstOrNull { it.name == file.name }?.id
            }.getOrNull()
            if (scannedId != null) result = repository.openFile(scannedId)
        }
        handleOpenResult(context, result, file.name)
        return
    }
    val url = file.downloadUrl ?: return
    onDownloading(true)
    val savedName = try {
        withContext(Dispatchers.IO) {
            DownloadSaver.downloadUrlToDownloads(context, url, file.name)
        }
    } finally {
        onDownloading(false)
    }
    if (savedName == null) {
        Toast.makeText(
            context,
            "Gagal mengunduh ${file.name} — periksa koneksi internet",
            Toast.LENGTH_SHORT,
        ).show()
        return
    }
    // savedName = nama AKHIR yang tersimpan (bisa berbeda bila nama
    // sudah dipakai); openFile mencocokkan nama via findEntry.
    handleOpenResult(
        context, repository.openFile(savedName), file.name,
        downloaded = true,
    )
}

/** Toast hanya untuk kegagalan / izin install — sukses diam saja. */
private fun handleOpenResult(
    context: Context,
    result: OpenFileResult,
    displayName: String,
    downloaded: Boolean = false,
) {
    when (result) {
        OpenFileResult.Opened -> Unit
        OpenFileResult.NeedsInstallPermission -> Toast.makeText(
            context,
            "Izinkan 'Install aplikasi tak dikenal' untuk Muse Hub, lalu ketuk lagi",
            Toast.LENGTH_LONG,
        ).show()
        OpenFileResult.Failed -> Toast.makeText(
            context,
            if (downloaded) {
                "File terunduh — buka dari menu File Download"
            } else {
                "Tidak bisa membuka $displayName di perangkat ini"
            },
            Toast.LENGTH_SHORT,
        ).show()
    }
}

/** Kartu giliran yang sedang streaming (v1.0.12) — tampilannya sama
 * seperti [MemberCard] (border gradien, avatar, nama, peran), tapi
 * teksnya teks parsial yang bertambah live + label "Mengetik…".
 * Saat giliran selesai ([streaming] false), label berubah jadi
 * "Selesai" dan kartu menunjukkan teks lengkap sampai entri final
 * masuk transkrip (≤2 dtk) dan kartu ini disembunyikan.
 * Bila teks masih kosong (koneksi baru dibuka, model belum mengirim
 * apa-apa), bodi menampilkan placeholder "Mengetik…" — tidak pernah
 * kartu kosong.
 * v1.0.20: bubble mengecil mengikuti teks (seperti [MemberCard]) +
 * teks parsial dirender [RelayMarkdownText] (penanda yang belum
 * berpasangan di tengah streaming tampil sebagai teks biasa).
 * v1.0.21: kartu ini SENGAJA tidak bisa di-swipe-balas — giliran yang
 * sedang streaming BELUM punya entri transkrip (tidak ada entryId
 * untuk dikutip / ditarget), jadi tidak ada yang bisa dibalas;
 * begitu giliran selesai, entri final masuk transkrip (≤2 dtk) dan
 * kartu [MemberCard]-nya bisa di-swipe seperti biasa.
 */
@Composable
private fun StreamingMemberCard(
    slotId: String,
    displayName: String,
    role: String,
    text: String,
    streaming: Boolean,
    maxBubbleWidth: Dp,
) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopStart,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = maxBubbleWidth)
                .background(relayGradient, memberBubbleShape)
                .padding(1.5.dp),
        ) {
            Row(
                modifier = Modifier
                    .background(
                        MaterialTheme.colorScheme.surface,
                        memberBubbleInnerShape,
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color(RoomDisplay.avatarAccentArgb(slotId))),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = RelayRoom.Display.avatarInitial(displayName),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        if (streaming) {
                            TypingLabel()
                        } else {
                            Text(
                                text = "Selesai",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                    }
                    if (role.isNotBlank()) {
                        Text(
                            text = role,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    if (text.isBlank()) {
                        Text(
                            text = "Mengetik…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        RelayMarkdownText(
                            text = text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            linkColor = relayLinkColor(),
                        )
                    }
                }
            }
        }
    }
}

/** Label "Mengetik" dengan titik-titik yang beranimasi. */
@Composable
private fun TypingLabel() {
    var dots by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(400)
            dots = (dots + 1) % 4
        }
    }
    Text(
        text = "Mengetik" + ".".repeat(dots),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.secondary,
    )
}

/**
 * Bubble admin/user — rata kanan, gradien ungu-biru + centang + jam.
 *
 * v1.0.20: bubble MENGECIL mengikuti teks (contek ldjx7
 * `.group-bubble.user`: max-width 88%, padding 10/14, radius 15px,
 * sudut ekor atas-kanan 4px); balasan menampilkan kutipan pesan yang
 * dibalas di atas teks; lampiran (gambar/file via [+]) tampil sebagai
 * kartu di bawah teks; teks dirender [RelayMarkdownText] (tautan biru
 * terang + bisa diklik); tekan lama → menu [Salin] / [Balas].
 * v1.0.21: swipe kiri bubble → mode balas (ala WhatsApp) — sama
 * seperti [MemberCard].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AdminBubble(
    item: RoomDisplay.RoomMessageItem.AdminMessage,
    maxBubbleWidth: Dp,
    /** Label "Ditujukan ke" (v1.0.15) — null bila broadcast tanpa mention. Balasan memakai "Membalas <nama>" (v1.0.20). */
    targetLabel: String? = null,
    onLongPress: () -> Unit = {},
    onSwipeToReply: () -> Unit = {},
) {
    val swipeState = rememberSwipeReplyState()
    // Scope animasi kembali — PointerInputScope bukan CoroutineScope.
    val swipeScope = rememberCoroutineScope()
    Box(
        modifier = Modifier.fillMaxWidth(),
    ) {
        // v1.0.21 — affordance balas di belakang bubble (kanan):
        // hanya tampil saat bubble digeser ke kiri.
        if (swipeState.progress > 0f) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp),
            ) {
                SwipeReplyAffordance(progress = swipeState.progress)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = maxBubbleWidth)
                    .offset { IntOffset(swipeState.offset.value.roundToInt(), 0) }
                    .swipeLeftToReply(swipeState, swipeScope, onSwipeToReply)
                    .background(relayGradient, adminBubbleShape)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
            Column(
                modifier = Modifier.combinedClickable(onClick = {}, onLongClick = onLongPress),
            ) {
                if (targetLabel != null) {
                    Text(
                        text = "Ditujukan ke: $targetLabel",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.White.copy(alpha = 0.75f),
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                }
                // Kutipan balasan (v1.0.20): "↩ <nama>: <kutipan>".
                if (item.replyToText != null) {
                    Text(
                        text = "↩ ${item.replyToName ?: "Admin"}: ${item.replyToText}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.75f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                }
                if (item.text.isNotBlank()) {
                    RelayMarkdownText(
                        text = item.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White,
                        linkColor = adminLinkColor,
                    )
                }
                // Lampiran yang dikirim admin (v1.0.20): kartu nama +
                // ukuran (+ thumbnail bila gambar); ketuk → buka.
                if (item.files.isNotEmpty()) {
                    if (item.text.isNotBlank()) Spacer(modifier = Modifier.height(8.dp))
                    item.files.forEach { file ->
                        AttachedFileCard(file = file)
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Filled.Check,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = item.clock,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.85f),
                    )
                }
            }
        }
        }
    }
}

/** Catatan sistem — teks kecil di tengah. Tekan lama → [Salin] / [Balas] (v1.0.20).
 * v1.0.21: TIDAK bisa di-swipe-balas (perintah user) — hanya tekan
 * lama → menu yang tetap jalan.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SystemNote(
    item: RoomDisplay.RoomMessageItem.SystemMessage,
    onLongPress: () -> Unit = {},
) {
    Text(
        text = item.text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .combinedClickable(onClick = {}, onLongClick = onLongPress),
    )
}

/**
 * Banner mengambang "Agen X terputus" (v1.0.16) — HANYA muncul
 * saat ada kegagalan koneksi ke seorang agen. Ketuk banner →
 * dialog status agen; tombol X → tutup banner (tidak muncul lagi
 * untuk kegagalan yang sama di sesi layar ini).
 */
@Composable
private fun DisconnectBanner(
    event: MemberConnection.FailureEvent,
    onOpenStatus: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(
        onClick = onOpenStatus,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.SignalWifiOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Agen ${event.displayName} terputus",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = MemberConnection.shortReason(event.reason) +
                        " — ketuk untuk detail.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Tutup",
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

/**
 * Dialog daftar anggota dengan status online/offline (v1.0.16) —
 * dibuka dari header chat grup (ketuk nama/status) atau menu "+".
 * Anggota offline punya tombol 'i' → panduan koneksi ulang.
 */
@Composable
private fun MemberStatusDialog(
    room: RelayRoom.Room,
    statuses: List<MemberConnection.MemberStatus>,
    onGuide: (MemberConnection.MemberStatus) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Status agen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Online/offline dari koneksi terakhir tiap agen " +
                        "ke room \"${room.name}\".",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                statuses.forEach { status ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(
                                    Color(RoomDisplay.avatarAccentArgb(status.slotId)),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = RelayRoom.Display.avatarInitial(status.displayName),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = status.displayName,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            if (status.role.isNotBlank()) {
                                Text(
                                    text = status.role,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = status.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (status.status == MemberConnection.Status.OFFLINE) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        Surface(
                            color = if (status.status == MemberConnection.Status.ONLINE) {
                                Color(0xFF22C55E)
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text(
                                text = if (status.status == MemberConnection.Status.ONLINE) {
                                    "Online"
                                } else {
                                    "Offline"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        if (status.status == MemberConnection.Status.OFFLINE) {
                            IconButton(onClick = { onGuide(status) }) {
                                Icon(
                                    Icons.Filled.Info,
                                    contentDescription = "Panduan koneksi ulang",
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Tutup") }
        },
    )
}

/**
 * Panduan koneksi ulang untuk agen yang offline + cara pakai grup
 * chat (v1.0.16) — dibuka dari tombol 'i' di dialog status.
 */
@Composable
private fun ReconnectGuideDialog(
    status: MemberConnection.MemberStatus,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Agen ${status.displayName} terputus") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = MemberConnection.reconnectGuide(status),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Tutup") }
        },
    )
}

/** Bar input bawah — [+] + kolom abu gelap + tombol kirim gradien. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InputBar(
    message: TextFieldValue,
    onMessageChange: (TextFieldValue) -> Unit,
    sendEnabled: Boolean,
    onSend: () -> Unit,
    onPlusClick: () -> Unit,
    focusRequester: FocusRequester? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // [+] — menu aksi room: kirim gambar/file (v1.0.20), lihat
        // anggota, lihat status agen.
        IconButton(
            onClick = onPlusClick,
            modifier = Modifier
                .size(44.dp)
                .border(1.5.dp, relayGradient, CircleShape),
        ) {
            Icon(Icons.Filled.Add, contentDescription = "Aksi room")
        }
        Spacer(modifier = Modifier.width(8.dp))
        OutlinedTextField(
            value = message,
            onValueChange = onMessageChange,
            placeholder = { Text("Ketik pesan antar agen...") },
            singleLine = false,
            maxLines = 4,
            shape = RoundedCornerShape(22.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                focusedBorderColor = Color.Transparent,
                unfocusedBorderColor = Color.Transparent,
            ),
            modifier = Modifier
                .weight(1f)
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
        )
        Spacer(modifier = Modifier.width(8.dp))
        IconButton(
            onClick = onSend,
            enabled = sendEnabled,
            modifier = Modifier
                .size(44.dp)
                .background(
                    if (sendEnabled) relayGradient
                    else Brush.linearGradient(
                        listOf(
                            MaterialTheme.colorScheme.surfaceVariant,
                            MaterialTheme.colorScheme.surfaceVariant,
                        ),
                    ),
                    CircleShape,
                ),
        ) {
            Icon(
                Icons.Filled.Send,
                contentDescription = "Kirim",
                tint = if (sendEnabled) Color.White
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Detail room — daftar anggota + perannya, topik room, dan tambah anggota. */
@Composable
private fun RoomDetailDialog(
    room: RelayRoom.Room,
    names: Map<String, String>,
    addable: List<RelayRoomManager.MemberPreview>,
    onAddMember: (String) -> Unit,
    // v1.0.18: simpan topik + peran yang diedit admin (topik baru,
    // peta slotId -> peran baru).
    onSaveRoles: (String, Map<String, String>) -> Unit,
    onDeleteRoom: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Label kursi netral (R4, 6 Des 00:43 WIB): suffix slot mentah
    // TIDAK PERNAH tampil sebagai identitas — anggota tampil dengan
    // nama live + avatar saja; kursi hanya "Slot N".
    val slotLabels = remember {
        RoomDisplay.slotLabels(AccountRegistry.slots.map { it.id })
    }
    // v1.0.18: mode edit peran + topik (draf diisi dari room saat
    // masuk mode edit; batal = buang draf).
    var editing by remember { mutableStateOf(false) }
    var topicDraft by remember { mutableStateOf(room.topic) }
    var roleDrafts by remember {
        mutableStateOf(room.members.associate { it.slotId to it.role })
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(room.name) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = room.activeLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
                if (editing) {
                    OutlinedTextField(
                        value = topicDraft,
                        onValueChange = {
                            if (it.length <= RelayRoom.MAX_TOPIC_LENGTH) topicDraft = it
                        },
                        label = { Text("Topik room (opsional)") },
                        placeholder = { Text("mis. Rencana konten minggu ini") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                    )
                } else if (room.topic.isNotBlank()) {
                    Text(
                        text = "Topik: ${room.topic}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = "Tiap anggota menjawab sesuai perannya bila ada — " +
                        "atau dari konteks percakapan dan topik room bila tanpa " +
                        "peran. Pesan admin dikirim ke semua anggota sekaligus.",
                    style = MaterialTheme.typography.bodySmall,
                )
                room.members.forEach { member ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = names[member.slotId]
                                    ?: RelayRoom.Display.DETECTING_LABEL,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            if (editing) {
                                Spacer(modifier = Modifier.height(4.dp))
                                OutlinedTextField(
                                    value = roleDrafts[member.slotId].orEmpty(),
                                    onValueChange = {
                                        if (it.length <= RelayRoom.MAX_ROLE_LENGTH) {
                                            roleDrafts = roleDrafts + (member.slotId to it)
                                        }
                                    },
                                    label = { Text("Peran (opsional)") },
                                    placeholder = { Text("mis. penulis naskah") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                Text(
                                    text = (if (member.role.isNotBlank()) member.role else "tanpa peran tetap") +
                                        " — " +
                                        RoomDisplay.slotLabel(member.slotId, slotLabels),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (editing) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                onSaveRoles(topicDraft, roleDrafts)
                                editing = false
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Simpan peran & topik") }
                        TextButton(
                            onClick = {
                                editing = false
                                topicDraft = room.topic
                                roleDrafts = room.members.associate { it.slotId to it.role }
                            },
                        ) { Text("Batal") }
                    }
                } else {
                    TextButton(
                        onClick = {
                            topicDraft = room.topic
                            roleDrafts = room.members.associate { it.slotId to it.role }
                            editing = true
                        },
                    ) { Text("Ubah peran & topik") }
                }
                if (addable.isNotEmpty()) {
                    Text(
                        text = "Tambah anggota",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Akun yang sedang login tapi belum jadi anggota — " +
                            "ketuk untuk menambahkan ke room.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    addable.forEach { candidate ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            // Seluruh baris bisa diketuk untuk menambah
                            // (pola v1.0.9: ketuk baris = aksi, bukan
                            // hanya tombol kecil). Baris ini TIDAK PERNAH
                            // membuka ChatActivity/WebView.
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onAddMember(candidate.slotId) },
                        ) {
                            Icon(
                                Icons.Filled.Add,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = candidate.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = (if (candidate.role.isNotBlank()) candidate.role + " — " else "") +
                                        RoomDisplay.slotLabel(candidate.slotId, slotLabels),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Text(
                    text = "1 room = 1 chat per akun; semua giliran lanjut di chat " +
                        "yang sama. Pesan pertama tiap room adalah brief room.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Tutup") }
        },
        // v1.0.14: hapus room dari detail — destruktif, jadi tombolnya
        // merah; kliknya hanya membuka dialog konfirmasi (bukan
        // langsung menghapus).
        dismissButton = {
            TextButton(onClick = onDeleteRoom) {
                Text("Hapus room", color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

/** Satu baris saran @mention di popup composer. */
private data class MentionSuggestion(
    /** Token yang disisipkan (tanpa "@", mis. "all" / "Dhy"). */
    val token: String,
    /** Label baris saran (mis. "@all"). */
    val label: String,
    /** Sublabel (mis. "Semua anggota" / peran anggota). */
    val sublabel: String,
)

/** Hasil pemindaian "@..." yang sedang diketik di composer. */
private data class MentionState(
    /** Indeks "@" yang sedang diketik (null bila tidak ada). */
    val atIndex: Int?,
    val suggestions: List<MentionSuggestion>,
)

/**
 * Pindai "@..." yang sedang diketik di [value] (v1.0.15, murni —
 * tanpa I/O): "@" terakhir sebelum kursor yang diawali awal teks /
 * spasi, dan query sesudahnya belum mengandung spasi. Kandidat:
 * "@all" + nama depan tiap anggota yang namanya sudah terdeteksi
 * (anggota "Mendeteksi…" dilewati — tidak bisa di-mention dengan
 * nama). Query kosong → semua kandidat; bila ada query, saring
 * berdasarkan awalan token (case-insensitive).
 */
private fun computeMentionState(
    value: TextFieldValue,
    room: RelayRoom.Room?,
    names: Map<String, String>,
): MentionState {
    val cursor = value.selection.start.coerceIn(0, value.text.length)
    val before = value.text.substring(0, cursor)
    val atIndex = before.lastIndexOf('@')
    if (room == null || atIndex < 0) return MentionState(null, emptyList())
    // "@" harus diawali awal teks / spasi / baris baru — bukan bagian
    // kata lain (mis. alamat email).
    if (atIndex > 0) {
        val prev = before[atIndex - 1]
        if (!prev.isWhitespace()) return MentionState(null, emptyList())
    }
    val query = before.substring(atIndex + 1)
    if (query.any { it.isWhitespace() } || query.any { !it.isLetterOrDigit() }) {
        return MentionState(null, emptyList())
    }
    val candidates = buildList {
        add(MentionSuggestion("all", "@all", "Semua anggota"))
        room.members.forEach { member ->
            val display = names[member.slotId]
                ?: RelayRoom.Display.DETECTING_LABEL
            if (display == RelayRoom.Display.DETECTING_LABEL) return@forEach
            val firstName = display.substringBefore(" ").trim()
            if (firstName.isBlank()) return@forEach
            add(
                MentionSuggestion(
                    token = firstName,
                    label = "@$firstName",
                    sublabel = if (member.role.isNotBlank()) member.role else display,
                ),
            )
        }
    }
    val filtered = if (query.isEmpty()) {
        candidates
    } else {
        candidates.filter { it.token.startsWith(query, ignoreCase = true) }
    }
    return MentionState(atIndex, filtered)
}

/** Sisipkan "@token " menggantikan "@..." yang sedang diketik. */
private fun insertMention(value: TextFieldValue, atIndex: Int, token: String): TextFieldValue {
    val cursor = value.selection.start.coerceIn(0, value.text.length)
    val replacement = "@$token "
    val newText = value.text.substring(0, atIndex) + replacement + value.text.substring(cursor)
    val newCursor = atIndex + replacement.length
    return TextFieldValue(newText, TextRange(newCursor))
}

/** Popup saran @mention di atas kolom input. */
@Composable
private fun MentionSuggestionPopup(
    suggestions: List<MentionSuggestion>,
    onPick: (String) -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = 4.dp,
    ) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            suggestions.forEach { suggestion ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(suggestion.token) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = suggestion.label,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = suggestion.sublabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
