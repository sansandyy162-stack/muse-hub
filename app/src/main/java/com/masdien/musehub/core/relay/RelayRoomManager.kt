package com.masdien.musehub.core.relay

import android.content.Context
import com.masdien.musehub.core.AccountRegistry
import com.masdien.musehub.core.AccountStore
import com.masdien.musehub.core.store.DashboardStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Alur domain buat room (R1 — v1.0.9). Tanpa UI — UI di R3.
 *
 * KEPUTUSAN yang didokumentasikan (tugas R1 butir 4):
 * - **Minimal 2 anggota.** Relay adalah percakapan ANTAR agen: room
 *   1 anggota bukan relay, melainkan chat biasa yang sudah ada di menu
 *   chat utama. Room 1 anggota ditolak.
 * - **Semua anggota harus akun yang ADA dan LOGIN.** Slot yang tidak
 *   dikenal ([AccountRegistry]) atau tidak terdaftar/login ditolak —
 *   relay tidak bisa jalan ke akun yang sesinya mati.
 * - **Nama room wajib tidak kosong** (maks [RelayRoom.MAX_NAME_LENGTH]
 *   karakter, dipotong bila lebih). Peran teks bebas, boleh kosong.
 *
 * KOREKSI R4b (temuan terverifikasi, 5 Des 2026; diklarifikasi
 * 6 Des 00:43 WIB — DESAIN KURSI TETAP, bukan bug pemetaan) —
 * slotId adalah WADAH, bukan identitas. Satu slot = satu KURSI
 * TETAP: akun yang login menempati kursi itu, dan label kursi
 * (acc_dhy/acc_elio/acc_myon/acc_04..acc_10) adalah nama lama dari
 * masa sesi dibuat — BUKAN identitas penghuni sekarang (urutan tambah
 * akun user: Myong→acc_dhy, Dhy→acc_elio, Elio→acc_myon). Maka
 * JANGAN PERNAH memindah sesi antar kursi, me-rename, atau
 * memigrasi slotId — itu merusak login. Yang diperbaiki hanya
 * lapisan tampil:
 * - Member TIDAK menyimpan snapshot displayName/avatar — nama tampil
 *   di-resolve LIVE dari detectedName sesi ([RelayRoom.Display]) tiap
 *   kali render (R3) dan tiap kali membangun brief/ringkasan/konteks
 *   prompt. Prioritas lama (nama manual > terdeteksi) TIDAK dipakai —
 *   nama manual / label kursi bisa menunjuk akun lain (label kursi
 *   adalah nama lama, bukan penghuni sekarang).
 * - Buat room WAJIB lewat langkah verifikasi identitas: [previewMembers]
 *   menampilkan nama terdeteksi per slot, user mengonfirmasi
 *   pemetaannya, baru [createRoom] dipanggil dengan
 *   `identityConfirmed = true`. Tanpa konfirmasi, room ditolak.
 * - JANGAN rename/migrasi slotId (nama proses + WebView data dir).
 *
 * KOREKSI R2 (temuan terverifikasi, 5 Des 2026) — TIDAK ADA cara
 * native membuat chat baru: tidak ada endpoint /chat/create, tidak
 * ada field chatId di protokol native; kirim native hanya ke "chat
 * aktif daemon" tanpa identitas chat, node_id = ID pesan (UUID baru
 * tiap kirim). Maka:
 * - Model TIDAK menyimpan chatId. Per akun yang disimpan adalah
 *   penanda lokal `"local:<roomId>"` ([RelayRoom.localMarker]) +
 *   transkrip lokal + konteks-di-prompt sebagai realitas room
 *   ([memberPromptContext]).
 * - JANGAN PERNAH isi thread dengan node_id (UUID telanjang ditolak
 *   [RoomStore.setThread]). threadUrl WebView hanya bila terbukti
 *   pesan native mendarat di chat WebView itu (belum terbukti).
 * - Yang dibutuhkan R2 per akun: slotId, brief/peran, riwayat pesan
 *   lokal (untuk disisipkan ke prompt tiap giliran), opsional
 *   threadUrl — semua tersedia lewat [memberPromptContext] +
 *   [RelayRoom.Room.threadFor].
 *
 * KOREKSI R1b/R2b — MEMORI ROOM + LEADER (keputusan user 6 Des 2026):
 * - Penyimpanan memori = DI APLIKASI (source of truth, file
 *   `relay/memories.json` — lihat [RoomMemoryStore]): hanya aplikasi
 *   yang melihat SEMUA pesan SEMUA anggota; memori di-key by roomId,
 *   bukan leader — ganti leader TIDAK menghapus memori.
 * - Pengelola memori = akun LEADER (peran per-room, dipilih user saat
 *   buat room, bisa diganti kapan saja via [setLeader]): leader yang
 *   merangkum + memutuskan mana yang jadi fakta/keputusan; chat
 *   leader menerima brief LENGKAP (recall), anggota lain menerima
 *   brief TERBATAS sesuai peran + topik (aturan scoping di
 *   [RoomMemory.isVisibleToMember]).
 * - Keputusan baru dicatat ke memori lewat API eksplisit
 *   ([recordDecision]) atau penanda eksplisit "KEPUTUSAN: ..." di
 *   balasan leader (heuristik v1 di [RelayEngine]) — TIDAK ADA
 *   auto-catat tanpa penanda / panggilan eksplisit.
 * - Rollover: [buildRolloverSummary] kini memuat fakta memori aktif
 *   (pin dulu) + ringkasan transkrip; saat transkrip melewati ambang
 *   R2 (12.000 karakter), prompt giliran berikutnya memakai
 *   ringkasan ini sebagai seed (itulah "chat baru" di jalur stateless).
 *
 * KOREKSI R1c — LEADER WAJIB EKSPLISIT (keputusan user 6 Des 2026,
 * 00:42 WIB: tidak ada akun default / leader default):
 * - [createRoom] MENOLAK room tanpa [leaderSlotId] eksplisit
 *   (kosong/blank = [IllegalArgumentException]); TIDAK ADA lagi
 *   default diam-diam ke anggota pertama. Leader harus salah satu
 *   anggota room.
 * - [RelayRoom.Room.effectiveLeaderId] dipertahankan HANYA sebagai
 *   jalur MIGRASI untuk room lama sebelum R1b (tanpa leaderId) —
 *   BUKAN default produk: UI tidak pernah menampilkannya sebagai
 *   pilihan default / pre-select, dan room baru SELALU punya
 *   leaderId eksplisit.
 *
 * [memoryStore] boleh null (konstruktor JVM tanpa file) — bila null,
 * operasi memori melempar [IllegalStateException] dan konteks prompt
 * / rollover jalan TANPA bagian memori (kompatibel dengan test R1/R2
 * lama); produksi SELALU memasangnya lewat [forContext].
 */
class RelayRoomManager(
    private val store: RoomStore,
    private val eligibleSlotIds: () -> Set<String>,
    /** Nama terdeteksi LIVE dari sesi — dibaca segar tiap panggilan. */
    private val detectedNameFor: (String) -> String = { "" },
    /**
     * Cek slot dikenal — default via [AccountRegistry]; disuntik supaya
     * unit test JVM tidak perlu memuat class Activity (stub Android).
     */
    private val isKnownSlot: (String) -> Boolean = { slotId ->
        AccountRegistry.slotById(slotId) != null
    },
    /**
     * Store memori room (R1b). Null = tidak dipasang (hanya test
     * lama); produksi memasang via [forContext].
     */
    private val memoryStore: RoomMemoryStore? = null,
) {

    companion object {
        /** Jumlah anggota minimum room relay (lihat keputusan di atas). */
        const val MIN_MEMBERS = 2

        /** Jalan masuk produksi (baca akun login + nama terdeteksi live). */
        fun forContext(context: Context): RelayRoomManager {
            val appContext = context.applicationContext
            return RelayRoomManager(
                store = RoomStore.forContext(appContext),
                eligibleSlotIds = {
                    AccountStore(appContext).accounts()
                        .map { it.slotId }
                        .filter { slotId ->
                            DashboardStore.getStats(appContext, slotId).loggedIn
                        }
                        .toSet()
                },
                detectedNameFor = { slotId ->
                    DashboardStore.getAccountInfo(appContext, slotId).detectedName
                },
                memoryStore = RoomMemoryStore.forContext(appContext),
            )
        }
    }

    /** Input satu anggota saat buat room (dari UI R3). */
    data class MemberInput(
        val slotId: String,
        /** Peran teks bebas di room ini, mis. "penulis naskah". */
        val role: String = "",
    )

    /**
     * Hasil langkah verifikasi identitas (R4b): satu baris yang HARUS
     * ditampilkan UI (R3) sebelum room dibuat. [warning] terisi bila
     * nama akun di slot itu belum terdeteksi — user harus memastikan
     * sendiri akun yang login di slot itu benar sebelum mengonfirmasi.
     */
    data class MemberPreview(
        val slotId: String,
        val role: String,
        /** Nama terdeteksi LIVE dari sesi ("" = belum terdeteksi). */
        val detectedName: String,
        /** Nama tampil live ([RelayRoom.Display]). */
        val displayName: String,
        /** Peringatan, atau null bila identitas terdeteksi jelas. */
        val warning: String?,
    )

    // ------------------------------------------------------------------
    // Baca (terusan ke store)
    // ------------------------------------------------------------------

    fun listRooms(): List<RelayRoom.Room> = store.listRooms()

    fun getRoom(roomId: String): RelayRoom.Room? = store.getRoom(roomId)

    /**
     * Hapus room + state memorinya (fakta + audit log room itu).
     * Return true bila room ada dan terhapus.
     */
    fun deleteRoom(roomId: String): Boolean {
        val deleted = store.deleteRoom(roomId)
        if (deleted) memoryStore?.deleteRoomState(roomId)
        return deleted
    }

    /** Nama tampil live satu slot (untuk render R3). */
    fun displayNameFor(slotId: String): String =
        RelayRoom.Display.displayName(detectedNameFor(slotId))

    /** Peta slotId -> nama terdeteksi live untuk semua anggota room. */
    fun detectedNamesFor(room: RelayRoom.Room): Map<String, String> =
        room.members.associate { it.slotId to detectedNameFor(it.slotId) }

    // ------------------------------------------------------------------
    // Verifikasi identitas (R4b) + buat room
    // ------------------------------------------------------------------

    /**
     * Langkah verifikasi identitas: kembalikan satu baris per anggota
     * berisi nama terdeteksi LIVE dari sesi. UI (R3) WAJIB menampilkan
     * daftar ini dan meminta user mengonfirmasi bahwa pemetaan
     * slot -> akun sudah benar, sebelum memanggil [createRoom] dengan
     * `identityConfirmed = true`.
     *
     * Validasi dasar (jumlah, duplikat, slot dikenal, akun login)
     * sudah dijalankan di sini — gagal = [IllegalArgumentException].
     */
    fun previewMembers(members: List<MemberInput>): List<MemberPreview> {
        val clean = validateMembers(members)
        return clean.map { input ->
            val detected = detectedNameFor(input.slotId)
            MemberPreview(
                slotId = input.slotId,
                role = input.role,
                detectedName = detected,
                displayName = RelayRoom.Display.displayName(detected),
                warning = if (detected.isBlank()) {
                    "Nama akun di slot ${input.slotId} belum terdeteksi — " +
                        "pastikan akun yang login di slot ini benar sebelum lanjut."
                } else {
                    null
                },
            )
        }
    }

    /**
     * Buat room baru + simpan. Semua anggota langsung mendapat penanda
     * lokal `"local:<roomId>"` (koreksi R2 — bukan chatId). Pesan
     * pertama transkrip = brief room (dibangun [buildBriefText] dengan
     * nama terdeteksi live saat itu) supaya rekaman room lengkap sejak
     * awal.
     *
     * [leaderSlotId] = slotId leader room (R1b) — WAJIB dipilih
     * EKSPLISIT oleh user (R1c, keputusan user 6 Des 2026 00:42 WIB:
     * tidak ada akun default / leader default). Tanpa leader, atau
     * leader bukan anggota room = [IllegalArgumentException]; TIDAK
     * ADA default diam-diam ke anggota pertama. Leader bisa diganti
     * kapan saja via [setLeader] tanpa kehilangan memori (memori
     * di-key by roomId).
     *
     * Validasi (gagal = [IllegalArgumentException]):
     * - nama kosong / hanya spasi;
     * - anggota kurang dari [MIN_MEMBERS];
     * - slotId ganda;
     * - slotId tidak dikenal / akun belum terdaftar atau belum login;
     * - leader kosong / bukan anggota room.
     * Tanpa `identityConfirmed = true` = [IllegalStateException]:
     * verifikasi identitas ([previewMembers] + konfirmasi user) wajib
     * dilakukan dulu (R4b).
     */
    fun createRoom(
        name: String,
        members: List<MemberInput>,
        identityConfirmed: Boolean,
        leaderSlotId: String,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room {
        check(identityConfirmed) {
            "Verifikasi identitas belum dikonfirmasi: tampilkan nama " +
                "terdeteksi per slot (previewMembers) dan minta user " +
                "mengonfirmasi pemetaannya sebelum room dibuat."
        }
        val cleanName = name.trim().take(RelayRoom.MAX_NAME_LENGTH)
        require(cleanName.isNotBlank()) { "Nama room tidak boleh kosong." }
        val cleanMembers = validateMembers(members)
        val leader = leaderSlotId.trim()
        require(leader.isNotBlank()) {
            "Leader room wajib dipilih eksplisit: berikan leaderSlotId " +
                "salah satu anggota room. Tidak ada leader default."
        }
        require(cleanMembers.any { it.slotId == leader }) {
            "Leader $leader bukan anggota room."
        }
        val room = RelayRoom.Room(
            id = RelayRoom.newId(),
            name = cleanName,
            members = cleanMembers.map { RelayRoom.Member(it.slotId, it.role) },
            createdAt = now,
            updatedAt = now,
            leaderId = leader,
        )
        val marked = room.copy(
            threadsBySlot = room.members.associate {
                it.slotId to RelayRoom.localMarker(room.id)
            },
        )
        // Pesan pertama = brief room (topik, peran, daftar anggota).
        // Teks brief adalah rekaman historis saat room dibuat; render
        // nama anggota selanjutnya SELALU resolve live (R4b).
        val brief = marked.copy(
            transcript = listOf(
                RelayRoom.TranscriptEntry(
                    id = RelayRoom.newEntryId(),
                    sender = RelayRoom.SENDER_ADMIN,
                    text = buildBriefText(marked, detectedNamesFor(marked)),
                    timestamp = now,
                ),
            ),
        )
        check(store.saveRoom(brief)) { "Gagal menyimpan room baru." }
        // Audit: leader awal room ini (aksi tingkat room, tanpa
        // memoryId). Gagal tulis audit tidak membatalkan room.
        memoryStore?.appendAudit(
            brief.id,
            RoomMemory.AuditEntry(
                id = RoomMemory.newAuditId(),
                roomId = brief.id,
                memoryId = null,
                timestamp = now,
                action = RoomMemory.AuditAction.LEADER_CHANGED,
                actor = RelayRoom.SENDER_ADMIN,
                detail = "Leader awal: $leader (dipilih eksplisit saat buat room).",
            ),
        )
        return brief
    }

    /** Validasi bersama [previewMembers] + [createRoom]. */
    private fun validateMembers(members: List<MemberInput>): List<MemberInput> {
        require(members.size >= MIN_MEMBERS) {
            "Room relay butuh minimal $MIN_MEMBERS anggota."
        }
        val slotIds = members.map { it.slotId }
        require(slotIds.size == slotIds.toSet().size) {
            "Anggota room tidak boleh ganda (slotId duplikat)."
        }
        val eligible = eligibleSlotIds()
        for (input in members) {
            require(isKnownSlot(input.slotId)) {
                "Slot akun tidak dikenal: ${input.slotId}."
            }
            require(eligible.contains(input.slotId)) {
                "Akun ${input.slotId} belum terdaftar atau belum login."
            }
        }
        return members.map {
            it.copy(role = it.role.trim().take(RelayRoom.MAX_ROLE_LENGTH))
        }
    }

    // ------------------------------------------------------------------
    // Transkrip + thread (dipakai R2)
    // ------------------------------------------------------------------

    /**
     * Tambah satu pesan ke transkrip room. [sender] = "admin" atau
     * slotId anggota. Return room terbaru, atau null bila room tidak
     * ada. Teks kosong / pengirim bukan anggota ditolak
     * ([IllegalArgumentException]).
     */
    fun appendMessage(
        roomId: String,
        sender: String,
        text: String,
        round: Int? = null,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? {
        val cleanText = text.trim()
        require(cleanText.isNotBlank()) { "Pesan tidak boleh kosong." }
        val room = store.getRoom(roomId) ?: return null
        require(sender == RelayRoom.SENDER_ADMIN ||
            room.members.any { it.slotId == sender }) {
            "Pengirim $sender bukan anggota room."
        }
        return store.addTranscriptEntry(
            roomId,
            RelayRoom.TranscriptEntry(
                id = RelayRoom.newEntryId(),
                sender = sender,
                text = cleanText,
                timestamp = now,
                round = round,
            ),
            now = now,
        )
    }

    /**
     * Tandai slot anggota dengan penanda lokal "local:<roomId>"
     * (R2). Return room terbaru, atau null bila room tidak ada / slot
     * bukan anggota.
     */
    fun markLocalThread(roomId: String, slotId: String): RelayRoom.Room? =
        store.markLocal(roomId, slotId)

    /**
     * Catat URL thread WebView untuk satu akun — HANYA bila terbukti
     * pesan native mendarat di chat WebView itu (belum terbukti saat
     * R1; jangan panggil sebelum ada bukti). URL harus http/https;
     * UUID telanjang / node_id ditolak.
     */
    fun setThreadUrl(roomId: String, slotId: String, threadUrl: String): RelayRoom.Room? {
        require(RelayRoom.isThreadUrl(threadUrl)) {
            "threadUrl harus URL http/https (bukan chatId / node_id)."
        }
        return store.setThread(roomId, slotId, threadUrl)
    }

    /** Ubah status ronde room (idle/berjalan). */
    fun setRoundStatus(roomId: String, status: RelayRoom.RoundStatus): RelayRoom.Room? =
        store.setRoundStatus(roomId, status)

    // ------------------------------------------------------------------
    // Leader room (R1b)
    // ------------------------------------------------------------------

    /**
     * SlotId leader yang berlaku untuk room ini. Room baru SELALU
     * punya leaderId eksplisit (R1c — [createRoom] menolak tanpa
     * leader); fallback ke anggota pertama di
     * [RelayRoom.Room.effectiveLeaderId] HANYA untuk room lama
     * sebelum R1b (tanpa leaderId) — itu jalur MIGRASI, bukan default
     * produk, dan UI tidak pernah menampilkannya sebagai pilihan
     * default.
     */
    fun leaderSlotId(room: RelayRoom.Room): String = room.effectiveLeaderId()

    /** True bila slot ini leader room yang berlaku. */
    fun isLeader(room: RelayRoom.Room, slotId: String): Boolean = room.isLeader(slotId)

    /**
     * Ganti leader room. [newLeaderSlotId] HARUS anggota room
     * (gagal = [IllegalArgumentException]); room tidak ada = null.
     * Memori TIDAK ikut pindah/dihapus — memori di-key by roomId
     * ([RoomMemoryStore]), jadi ganti leader kapan saja aman.
     * Pergantian dicatat di audit log memori ([AuditAction.LEADER_CHANGED]).
     * Leader yang sama = no-op (return room apa adanya).
     */
    fun setLeader(
        roomId: String,
        newLeaderSlotId: String,
        actor: String = RelayRoom.SENDER_ADMIN,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? {
        val room = store.getRoom(roomId) ?: return null
        require(room.members.any { it.slotId == newLeaderSlotId }) {
            "Leader $newLeaderSlotId bukan anggota room."
        }
        val oldLeader = room.effectiveLeaderId()
        if (oldLeader == newLeaderSlotId && room.leaderId == newLeaderSlotId) return room
        val updated = room.copy(leaderId = newLeaderSlotId, updatedAt = now)
        check(store.saveRoom(updated)) { "Gagal menyimpan pergantian leader." }
        memoryStore?.appendAudit(
            roomId,
            RoomMemory.AuditEntry(
                id = RoomMemory.newAuditId(),
                roomId = roomId,
                memoryId = null,
                timestamp = now,
                action = RoomMemory.AuditAction.LEADER_CHANGED,
                actor = actor,
                detail = "Leader diganti dari $oldLeader ke $newLeaderSlotId. " +
                    "Memori room dipertahankan.",
            ),
        )
        return updated
    }

    // ------------------------------------------------------------------
    // Memori room (R1b) — fakta, keputusan, retract, pin, audit
    // ------------------------------------------------------------------

    /** Store memori wajib ada untuk operasi memori (lihat konstruktor). */
    private fun requireMemoryStore(): RoomMemoryStore =
        memoryStore ?: throw IllegalStateException(
            "RoomMemoryStore belum dipasang pada RelayRoomManager ini " +
                "(produksi memakai forContext).",
        )

    /** Fakta memori aktif satu room (tanpa yang di-retract, kecuali [includeRetracted]). */
    fun listMemories(
        roomId: String,
        includeRetracted: Boolean = false,
    ): List<RoomMemory.Fact> =
        requireMemoryStore().listMemories(roomId, includeRetracted)

    /** Satu fakta memori by id, atau null bila tidak ada. */
    fun getMemory(roomId: String, memoryId: String): RoomMemory.Fact? =
        requireMemoryStore().getMemory(roomId, memoryId)

    /** Audit log memori satu room, urut waktu menaik (tertua dulu). */
    fun listMemoryAudit(roomId: String): List<RoomMemory.AuditEntry> =
        requireMemoryStore().listAudit(roomId)

    /**
     * Catat satu fakta ke memori room. [source] = asal pencatatan
     * ("usulan leader" / "pesan ditandai keputusan" / "KEPUTUSAN:
     * dari balasan leader"); [createdBy] = slotId leader yang
     * mencatat, atau "admin" bila user yang mencatat langsung.
     * [tags] = tag scoping ("keputusan", "peran:<peran>",
     * "topik:<topik>"); tanpa tag = fakta umum.
     * [reviewAfterDays] = jarak tanggal tinjau dari sekarang
     * (bawaan 30 hari, ala Ingatan).
     *
     * Return fakta baru, atau null bila room tidak ada.
     * Gagal = [IllegalArgumentException]: teks kosong, alasan
     * tombstone — teks yang sama persis (normalisasi) + kategori yang
     * sama pernah dicatat lalu DI-RETRACT di room ini: penulisan
     * ditolak dan pesannya menyebut kapan + kenapa ditarik
     * (ala Ingatan RETRACTION.md; pencocokan sengaja EKSAK supaya
     * koreksi nilai tetap bisa dicatat).
     */
    fun recordMemory(
        roomId: String,
        text: String,
        category: RoomMemory.MemoryCategory = RoomMemory.MemoryCategory.FACT,
        source: String = "",
        createdBy: String = "",
        tags: List<String> = emptyList(),
        reviewAfterDays: Long = RoomMemory.DEFAULT_REVIEW_AFTER_DAYS,
        now: Long = System.currentTimeMillis(),
    ): RoomMemory.Fact? {
        val cleanText = text.trim()
        require(cleanText.isNotBlank()) { "Teks memori tidak boleh kosong." }
        store.getRoom(roomId) ?: return null
        val storeMem = requireMemoryStore()
        val tombstone = storeMem.findRetracted(
            roomId,
            RoomMemory.normalizeText(cleanText),
            category,
        )
        if (tombstone != null) {
            val date = formatDate(tombstone.retractedAt ?: tombstone.createdAt)
            throw IllegalArgumentException(
                "Tidak dicatat: pernyataan ini pernah dicatat lalu ditarik " +
                    "pada $date: \"${tombstone.retractReason ?: "-"}\". " +
                    "Bila ternyata benar, catat dengan rumusan berbeda.",
            )
        }
        val fact = RoomMemory.Fact(
            id = RoomMemory.newFactId(),
            text = cleanText,
            category = category,
            createdAt = now,
            reviewDate = RoomMemory.defaultReviewDate(now, reviewAfterDays),
            source = source,
            createdBy = createdBy,
            tags = tags.map { it.trim() }.filter { it.isNotBlank() },
        )
        val saved = storeMem.saveMemory(
            roomId,
            fact,
            RoomMemory.AuditEntry(
                id = RoomMemory.newAuditId(),
                roomId = roomId,
                memoryId = fact.id,
                timestamp = now,
                action = RoomMemory.AuditAction.CREATED,
                actor = createdBy.ifBlank { RelayRoom.SENDER_ADMIN },
                detail = "Fakta ${category.name} dicatat" +
                    (if (source.isNotBlank()) " (sumber: $source)" else "") + ".",
            ),
        )
        check(saved) { "Gagal menyimpan memori room." }
        return fact
    }

    /**
     * Catat satu KEPUTUSAN ke memori room — jalan pintas
     * [recordMemory] dengan kategori FACT + tag "keputusan"
     * (keputusan terlihat SEMUA anggota di brief mereka).
     * [source] bawaan "pesan ditandai keputusan": dipanggil saat user
     * / leader menandai sebuah pesan sebagai keputusan, atau dari
     * hook engine saat balasan leader mengandung "KEPUTUSAN: ...".
     */
    fun recordDecision(
        roomId: String,
        text: String,
        source: String = "pesan ditandai keputusan",
        createdBy: String = "",
        now: Long = System.currentTimeMillis(),
    ): RoomMemory.Fact? = recordMemory(
        roomId = roomId,
        text = text,
        category = RoomMemory.MemoryCategory.FACT,
        source = source,
        createdBy = createdBy,
        tags = listOf(RoomMemory.DECISION_TAG),
        now = now,
    )

    /**
     * Tarik (retract) satu fakta: fakta ditutup + disimpan sebagai
     * TOMBSTONE (`retractedAt` + [reason]) — tetap tersimpan, tidak
     * ikut recall. [reason] wajib tidak kosong. Fakta yang sudah
     * di-retract tidak bisa ditarik lagi ([IllegalArgumentException]);
     * room / fakta tidak ada = null. Alasan tercatat di audit log.
     */
    fun retractMemory(
        roomId: String,
        memoryId: String,
        reason: String,
        actor: String = RelayRoom.SENDER_ADMIN,
        now: Long = System.currentTimeMillis(),
    ): RoomMemory.Fact? {
        val cleanReason = reason.trim()
        require(cleanReason.isNotBlank()) { "Alasan retract tidak boleh kosong." }
        val storeMem = requireMemoryStore()
        val fact = storeMem.getMemory(roomId, memoryId) ?: return null
        require(!fact.isRetracted) { "Fakta sudah di-retract sebelumnya." }
        val retracted = fact.copy(retractedAt = now, retractReason = cleanReason)
        val saved = storeMem.saveMemory(
            roomId,
            retracted,
            RoomMemory.AuditEntry(
                id = RoomMemory.newAuditId(),
                roomId = roomId,
                memoryId = memoryId,
                timestamp = now,
                action = RoomMemory.AuditAction.RETRACTED,
                actor = actor,
                detail = "Fakta ditarik (tidak pernah benar): $cleanReason",
            ),
        )
        check(saved) { "Gagal menyimpan retract memori." }
        return retracted
    }

    /**
     * Sematkan / lepas sematan satu fakta (pin tampil paling dulu di
     * recall dan terlihat semua anggota). Room / fakta tidak ada =
     * null; nilai sama = no-op (return fakta apa adanya, tanpa audit).
     */
    fun setMemoryPinned(
        roomId: String,
        memoryId: String,
        pinned: Boolean,
        actor: String = RelayRoom.SENDER_ADMIN,
        now: Long = System.currentTimeMillis(),
    ): RoomMemory.Fact? {
        val storeMem = requireMemoryStore()
        val fact = storeMem.getMemory(roomId, memoryId) ?: return null
        if (fact.pinned == pinned) return fact
        val updated = fact.copy(pinned = pinned)
        val saved = storeMem.saveMemory(
            roomId,
            updated,
            RoomMemory.AuditEntry(
                id = RoomMemory.newAuditId(),
                roomId = roomId,
                memoryId = memoryId,
                timestamp = now,
                action = if (pinned) {
                    RoomMemory.AuditAction.PINNED
                } else {
                    RoomMemory.AuditAction.UNPINNED
                },
                actor = actor,
                detail = if (pinned) "Fakta disematkan (pin)." else "Pin fakta dilepas.",
            ),
        )
        check(saved) { "Gagal menyimpan pin memori." }
        return updated
    }

    // ------------------------------------------------------------------
    // Recall: brief leader (lengkap) vs anggota (terbatas peran)
    // ------------------------------------------------------------------

    /** Format tanggal tinjau (yyyy-MM-dd) untuk tampil di recall. */
    private fun formatDate(epochMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(epochMs))

    /**
     * Satu baris fakta di recall: pin dulu, kategori, tanggal tinjau,
     * tanda "PERLU DITINJAU" bila lewat tanggal tinjau, sumber.
     */
    private fun formatMemoryLine(fact: RoomMemory.Fact, now: Long): String {
        val pin = if (fact.pinned) "[PIN] " else ""
        val overdue = if (fact.isOverdue(now)) {
            " [PERLU DITINJAU — lewat tanggal tinjau ${formatDate(fact.reviewDate)}]"
        } else {
            ""
        }
        val source = if (fact.source.isNotBlank()) " (sumber: ${fact.source})" else ""
        return "- $pin${fact.text} [${fact.category.name.lowercase()}]$overdue$source"
    }

    /**
     * Urutan recall: pin dulu (terbaru dulu), lalu keputusan terbaru,
     * lalu fakta lain terbaru. Dipakai kedua brief supaya fakta
     * terpenting selalu di atas.
     */
    private fun orderForRecall(
        facts: List<RoomMemory.Fact>,
    ): List<RoomMemory.Fact> = facts.sortedWith(
        compareByDescending<RoomMemory.Fact> { it.pinned }
            .thenByDescending { it.isDecision }
            .thenByDescending { it.createdAt },
    )

    /**
     * Recall LENGKAP untuk brief leader: SEMUA fakta aktif room
     * (pin dulu, lalu keputusan terbaru, lalu sisanya terbaru).
     * Fakta yang di-retract TIDAK ikut. Fakta lewat tanggal tinjau
     * ditandai "[PERLU DITINJAU ...]" (ala Ingatan "check first") —
     * tetap tampil, tidak auto-hilang.
     */
    fun buildLeaderRecall(
        room: RelayRoom.Room,
        now: Long = System.currentTimeMillis(),
    ): String {
        val storeMem = memoryStore ?: return ""
        val facts = orderForRecall(storeMem.listMemories(room.id))
        if (facts.isEmpty()) return ""
        return facts.joinToString("\n") { formatMemoryLine(it, now) }
    }

    /**
     * Recall TERBATAS peran untuk brief anggota [slotId]: hanya fakta
     * yang terlihat oleh anggota itu menurut aturan scoping
     * [RoomMemory.isVisibleToMember] (pin + keputusan + umum +
     * peran yang cocok; peran anggota lain disembunyikan).
     * Urutan sama seperti [buildLeaderRecall].
     */
    fun buildMemberRecall(
        room: RelayRoom.Room,
        slotId: String,
        now: Long = System.currentTimeMillis(),
    ): String {
        val storeMem = memoryStore ?: return ""
        val member = room.members.firstOrNull { it.slotId == slotId }
            ?: throw IllegalArgumentException("Slot $slotId bukan anggota room.")
        val facts = orderForRecall(
            storeMem.listMemories(room.id).filter { fact ->
                RoomMemory.isVisibleToMember(fact, member.role)
            },
        )
        if (facts.isEmpty()) return ""
        return facts.joinToString("\n") { formatMemoryLine(it, now) }
    }

    // ------------------------------------------------------------------
    // Brief, ringkasan rollover, konteks prompt (R2)
    // ------------------------------------------------------------------

    /**
     * Brief room — pesan PERTAMA yang dikirim ke tiap akun saat room
     * dimulai (R2). Berisi topik (nama room), peran akun itu, dan
     * daftar semua anggota + perannya (nama tampil LIVE dari
     * [detectedNameBySlot]), plus aturan dasar: 1 room = transkrip
     * lokal + konteks-di-prompt yang sama di tiap akun (tidak ada
     * chatId native).
     */
    fun buildBriefText(
        room: RelayRoom.Room,
        detectedNameBySlot: Map<String, String> = emptyMap(),
    ): String {
        val names = RelayRoom.Display.memberNames(room, detectedNameBySlot)
        val memberLines = room.members.joinToString("\n") { m ->
            val role = m.role.ifBlank { "anggota" }
            "- ${names.getValue(m.slotId)} (${m.slotId}): $role"
        }
        return buildString {
            append("Room \"${room.name}\" dimulai.\n")
            append("Anggota:\n")
            append(memberLines)
            append("\n\nAturan: room ini hidup dari percakapan ini — ")
            append("semua giliran lanjut di sini, dengan ringkasan konteks bila terlalu panjang. ")
            append("Peranmu mengikuti daftar di atas.")
        }
    }

    /**
     * Ringkasan konteks untuk ROLLOVER (R2 + R1b): dipakai men-seed
     * chat baru bila percakapan terlalu panjang — JANGAN pernah reset
     * kosong. Kini = FAKTA MEMORI AKTIF (pin dulu, lalu keputusan
     * terbaru — recall lengkap leader, karena rollover adalah seed
     * kelanjutan room) + topik, anggota + peran (nama live), status
     * ronde, dan posisi terakhir (entri transkrip terakhir, maks
     * [maxEntries], teks dipotong 300 karakter per entri supaya
     * ringkas). Fakta yang di-retract tidak ikut.
     */
    fun buildRolloverSummary(
        room: RelayRoom.Room,
        detectedNameBySlot: Map<String, String> = emptyMap(),
        maxEntries: Int = 20,
        now: Long = System.currentTimeMillis(),
    ): String {
        val names = RelayRoom.Display.memberNames(room, detectedNameBySlot)
        val memberLines = room.members.joinToString(", ") { m ->
            val role = m.role.ifBlank { "anggota" }
            "${names.getValue(m.slotId)} ($role)"
        }
        val tail = room.transcript.takeLast(maxEntries.coerceAtLeast(1))
        val lines = tail.joinToString("\n") { e ->
            val who = if (e.isAdmin) "Admin" else names[e.sender] ?: e.sender
            val roundTag = e.round?.let { " [ronde $it]" } ?: ""
            "- $who$roundTag: ${e.text.take(300)}"
        }
        val memoryRecall = buildLeaderRecall(room, now = now)
        val leaderName = names[room.effectiveLeaderId()] ?: room.effectiveLeaderId()
        return buildString {
            append("Ringkasan room \"${room.name}\" (lanjutan, bukan awal baru).\n")
            append("Anggota: $memberLines.\n")
            append("Leader: $leaderName.\n")
            append("Status ronde: ${room.roundStatus}.\n")
            if (memoryRecall.isNotBlank()) {
                append("Memori room (fakta aktif — pin dulu, lalu keputusan terbaru):\n")
                append(memoryRecall)
                append("\n")
            }
            if (lines.isNotBlank()) {
                append("Percakapan terakhir:\n")
                append(lines)
            } else {
                append("Belum ada percakapan.")
            }
        }
    }

    /**
     * Konteks prompt per akun untuk R2 (koreksi R2): karena tidak ada
     * chatId native, tiap giliran relay HARUS menyisipkan konteks ini
     * ke prompt yang dikirim ke akun [slotId] — brief/peran akun itu,
     * daftar anggota + peran (nama live), dan riwayat pesan lokal
     * terakhir (maks [maxHistoryEntries] entri). Inilah "chat room"
     * yang dilihat agen itu; tanpa ini tiap giliran akan kehilangan
     * konteks room.
     *
     * R1b — RECALL MEMORI (integrasi): slot LEADER mendapat recall
     * LENGKAP ([buildLeaderRecall] — semua fakta aktif), anggota lain
     * mendapat recall TERBATAS peran ([buildMemberRecall] — pin +
     * keputusan + umum + peran yang cocok). Bila belum ada memori,
     * bagian ini dilewati (kompatibel dengan room lama / manager
     * tanpa memoryStore).
     */
    fun memberPromptContext(
        room: RelayRoom.Room,
        slotId: String,
        detectedNameBySlot: Map<String, String> = emptyMap(),
        maxHistoryEntries: Int = 30,
        now: Long = System.currentTimeMillis(),
    ): String {
        val member = room.members.firstOrNull { it.slotId == slotId }
            ?: throw IllegalArgumentException("Slot $slotId bukan anggota room.")
        val names = RelayRoom.Display.memberNames(room, detectedNameBySlot)
        val myRole = member.role.ifBlank { "anggota" }
        val others = room.members.filter { it.slotId != slotId }.joinToString(", ") { m ->
            val role = m.role.ifBlank { "anggota" }
            "${names.getValue(m.slotId)} ($role)"
        }
        val tail = room.transcript.takeLast(maxHistoryEntries.coerceAtLeast(1))
        val history = tail.joinToString("\n") { e ->
            val who = if (e.isAdmin) "Admin" else names[e.sender] ?: e.sender
            "- $who: ${e.text.take(300)}"
        }
        val isLeader = room.isLeader(slotId)
        val recall = if (isLeader) {
            buildLeaderRecall(room, now = now)
        } else {
            buildMemberRecall(room, slotId, now = now)
        }
        return buildString {
            append("Kamu berada di room relay \"${room.name}\".\n")
            append("Peranmu: $myRole.\n")
            if (isLeader) {
                append("Kamu adalah LEADER room ini: kamu yang merangkum dan memutuskan mana yang jadi fakta/keputusan room. Bila kamu memutuskan sesuatu, tulis baris \"KEPUTUSAN: <keputusan>\" supaya dicatat ke memori room.\n")
            }
            append("Anggota lain: $others.\n")
            if (recall.isNotBlank()) {
                if (isLeader) {
                    append("Memori room (brief lengkap — semua fakta aktif):\n")
                } else {
                    append("Memori room (brief sesuai peranmu):\n")
                }
                append(recall)
                append("\n")
            }
            if (history.isNotBlank()) {
                append("Riwayat room sejauh ini:\n")
                append(history)
            } else {
                append("Belum ada riwayat — kamu giliran pertama setelah brief.")
            }
        }
    }
}
