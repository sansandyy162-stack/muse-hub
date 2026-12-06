package com.masdien.musehub.core.relay

import android.content.Context
import com.masdien.musehub.core.AccountRegistry
import com.masdien.musehub.core.AccountStore
import com.masdien.musehub.core.store.DashboardStore

/**
 * Alur buat room (R1 — v1.0.9; revisi v1.0.13, 6 Des 2026).
 * Tanpa UI — UI di R3.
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
 * REVISI v1.0.13 (disetujui user 6 Des 2026 11:09 WIB):
 * - **Room paralel (ganti round-robin):** satu round = satu siaran
 *   paralel — pesan admin dikirim ke SEMUA anggota sekaligus, tiap
 *   anggota menjawab dari perannya sendiri (dulu perannya ditebak
 *   dari nama terdeteksi — pemetaan itu DIHAPUS di v1.0.18),
 *   tanpa menunggu jawaban anggota lain. Mode Review dan A2A
 *   DIPARKIR — tidak dibangun.
 * - **Buat room auto-anggota:** [createRoom] tidak lagi menerima
 *   daftar anggota / leader — SEMUA akun yang sudah terdaftar dan
 *   login OTOMATIS jadi anggota ([autoMembers]). Checklist anggota +
 *   pemilih leader dihapus dari UI (sekaligus menghilangkan kelas
 *   bug crash v1.0.10/11).
 * - **Tambah anggota:** akun terdaftar yang belum jadi anggota bisa
 *   ditambahkan belakangan lewat [addMember].
 * - **TANPA LEADER, TANPA MEMORI ROOM:** peran leader dihapus dari
 *   model/UI (field `leaderId` di data lama diabaikan saat parse —
 *   lihat [RelayRoom.Room]); memori room TIDAK LAGI dibaca/ditulis
 *   dari sini — tidak ada recall, tidak ada penanda "KEPUTUSAN:".
 *   File memori yang sudah ada di disk (`relay/memories.json`)
 *   DIBIARKAN saja (tidak dihapus, tidak dibaca). Konteks tiap agen
 *   jalan lewat chat-nya masing-masing (stateless relay + konteks di
 *   prompt, seperti sekarang).
 *
 * REVISI v1.0.18 (perintah user 6 Des 2026 16:39 WIB — HAPUS
 * peran hardcode): pemetaan nama→domain v1.0.13 DIHAPUS TOTAL.
 * Tidak ada lagi peran yang ditebak dari nama akun. Peran tiap
 * anggota DITENTUKAN ADMIN (teks bebas per anggota, boleh kosong)
 * saat buat room ([createRoom] menerima peta peran + topik) atau
 * kapan saja dari detail room ([updateMemberRole]); topik room
 * bebas ([updateTopic]) jadi konteks bersama. Anggota tanpa peran
 * menjawab generik dari konteks percakapan + topik room.
 * Room lama (tanpa penanda `rolesAdminSet`) berperang kosong
 * sampai admin mengisinya — lihat [RelayRoom.Room].
 *
 * REVISI v1.0.19 (perintah user 6 Des 2026 16:58 WIB — HAPUS
 * pembatasan kirim + antrean pesan): admin boleh kirim kapan saja,
 * termasuk saat round sedang berjalan — TIDAK ADA lagi penundaan
 * kirim ("tunggu sebentar"). [sendAdminMessage] mencatat pesan ke
 * transkrip SEKALIGUS mengantrekannya; [MessageQueueDrainer]
 * menguras antrean (FIFO, tertua dulu, lintas room) begitu ada
 * round kosong. Antrean persisten di rooms.json (lihat
 * [RelayRoom.PendingMessage]).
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
     * Cek sesi akun masih login (v1.0.16, untuk status koneksi
     * anggota di header room) — default `true` (dianggap login
     * sampai state sesi benar-benar dibaca, supaya UI tidak menuduh
     * offline sebelum data ada).
     */
    private val isLoggedIn: (String) -> Boolean = { true },
) {

    companion object {
        /** Jumlah anggota minimum room relay (lihat keputusan di atas). */
        const val MIN_MEMBERS = 2

        /** Panjang maksimum kutipan pesan yang dibalas (v1.0.20). */
        const val MAX_REPLY_QUOTE_LENGTH = 200

        /** Panjang maksimum catatan lampiran untuk prompt (v1.0.20). */
        const val MAX_ATTACHMENT_NOTE_LENGTH = 500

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
                isLoggedIn = { slotId ->
                    // Sama seperti DashboardData: login = stats
                    // loggedIn DAN sesi tidak kedaluwarsa.
                    DashboardStore.getStats(appContext, slotId).loggedIn &&
                        !DashboardStore.getAccountInfo(appContext, slotId).sessionExpired
                },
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

    /** Hapus room. Return true bila room ada dan terhapus. */
    fun deleteRoom(roomId: String): Boolean = store.deleteRoom(roomId)

    /** Nama tampil live satu slot (untuk render R3). */
    fun displayNameFor(slotId: String): String =
        RelayRoom.Display.displayName(detectedNameFor(slotId))

    /** Sesi akun di [slotId] masih login (v1.0.16 — status koneksi anggota). */
    fun isSlotLoggedIn(slotId: String): Boolean = isLoggedIn(slotId)

    /** Peta slotId -> nama terdeteksi live untuk semua anggota room. */
    fun detectedNamesFor(room: RelayRoom.Room): Map<String, String> =
        room.members.associate { it.slotId to detectedNameFor(it.slotId) }

    // ------------------------------------------------------------------
    // Auto-anggota (v1.0.13) + verifikasi identitas (R4b) + buat room
    // ------------------------------------------------------------------

    /**
     * Daftar anggota OTOMATIS untuk room baru (v1.0.13): SEMUA akun
     * yang sudah terdaftar dan sedang login ([eligibleSlotIds]),
     * urut slotId supaya deterministik. Peran tiap anggota KOSONG
     * di sini (v1.0.18 — peran ditentukan admin, bukan ditebak dari
     * nama); peran diisi pemanggil lewat [createRoom] (peta peran)
     * atau belakangan lewat [updateMemberRole].
     */
    fun autoMembers(): List<MemberInput> =
        eligibleSlotIds().sorted().map { slotId ->
            MemberInput(slotId = slotId, role = "")
        }

    /**
     * Langkah verifikasi identitas untuk anggota otomatis: kembalikan
     * satu baris per akun yang akan jadi anggota, berisi nama
     * terdeteksi LIVE dari sesi. UI (R3) WAJIB menampilkan daftar ini
     * dan meminta user mengonfirmasi bahwa pemetaan slot -> akun
     * sudah benar, sebelum memanggil [createRoom] dengan
     * `identityConfirmed = true`.
     *
     * Validasi dasar (jumlah minimum) sudah dijalankan di sini —
     * gagal = [IllegalArgumentException].
     */
    fun previewAutoMembers(): List<MemberPreview> = previewMembers(autoMembers())

    /**
     * Langkah verifikasi identitas (R4b): kembalikan satu baris per
     * anggota berisi nama terdeteksi LIVE dari sesi. Validasi dasar
     * (jumlah, duplikat, slot dikenal, akun login) sudah dijalankan
     * di sini — gagal = [IllegalArgumentException].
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
     * Buat room baru + simpan (v1.0.13 — auto-anggota; v1.0.18 —
     * peran + topik dari admin). Semua akun yang sudah terdaftar
     * dan login OTOMATIS jadi anggota ([autoMembers]); tidak ada
     * checklist, tidak ada pilih leader. Peran tiap anggota diambil
     * dari [roles] (slotId -> teks bebas, boleh kosong / tidak ada
     * = tanpa peran); [topic] = topik/deskripsi room (opsional).
     * Semua anggota langsung mendapat penanda lokal
     * `"local:<roomId>"` (koreksi R2 — bukan chatId). Pesan pertama
     * transkrip = brief room (dibangun [buildBriefText] dengan nama
     * terdeteksi live saat itu) supaya rekaman room lengkap sejak awal.
     *
     * Validasi (gagal = [IllegalArgumentException]):
     * - nama kosong / hanya spasi;
     * - akun login kurang dari [MIN_MEMBERS] (buat room butuh minimal
     *   2 akun yang sedang login).
     * Tanpa `identityConfirmed = true` = [IllegalStateException]:
     * verifikasi identitas ([previewAutoMembers] + konfirmasi user)
     * wajib dilakukan dulu (R4b).
     */
    fun createRoom(
        name: String,
        identityConfirmed: Boolean,
        roles: Map<String, String> = emptyMap(),
        topic: String = "",
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room {
        check(identityConfirmed) {
            "Verifikasi identitas belum dikonfirmasi: tampilkan nama " +
                "terdeteksi per slot (previewAutoMembers) dan minta user " +
                "mengonfirmasi pemetaannya sebelum room dibuat."
        }
        val cleanName = name.trim().take(RelayRoom.MAX_NAME_LENGTH)
        require(cleanName.isNotBlank()) { "Nama room tidak boleh kosong." }
        val cleanTopic = topic.trim().take(RelayRoom.MAX_TOPIC_LENGTH)
        val cleanMembers = validateMembers(autoMembers()).map { input ->
            input.copy(
                role = roles[input.slotId].orEmpty()
                    .trim().take(RelayRoom.MAX_ROLE_LENGTH),
            )
        }
        val room = RelayRoom.Room(
            id = RelayRoom.newId(),
            name = cleanName,
            members = cleanMembers.map { RelayRoom.Member(it.slotId, it.role) },
            createdAt = now,
            updatedAt = now,
            topic = cleanTopic,
            rolesAdminSet = true,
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
        return brief
    }

    /**
     * Tambah satu anggota ke room yang sudah ada (v1.0.13): akun
     * terdaftar yang sedang login dan BELUM jadi anggota. Peran =
     * [role] dari admin (teks bebas, boleh kosong — v1.0.18, bukan
     * ditebak dari nama). Anggota baru langsung mendapat penanda
     * lokal `"local:<roomId>"`, dan bergabungnya dicatat sebagai
     * entri sistem di transkrip ("[Sistem] <nama> bergabung
     * ke room.").
     *
     * Return room terbaru, atau null bila room tidak ada.
     * Gagal = [IllegalArgumentException]: slot tidak dikenal / akun
     * belum login / slot sudah jadi anggota.
     */
    fun addMember(
        roomId: String,
        slotId: String,
        role: String = "",
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? {
        val room = store.getRoom(roomId) ?: return null
        require(isKnownSlot(slotId)) {
            "Slot akun tidak dikenal: $slotId."
        }
        require(eligibleSlotIds().contains(slotId)) {
            "Akun $slotId belum terdaftar atau belum login."
        }
        require(room.members.none { it.slotId == slotId }) {
            "Akun $slotId sudah jadi anggota room ini."
        }
        val cleanRole = role.trim().take(RelayRoom.MAX_ROLE_LENGTH)
        val updated = room.copy(
            members = room.members + RelayRoom.Member(slotId, cleanRole),
            threadsBySlot = room.threadsBySlot + (slotId to RelayRoom.localMarker(roomId)),
            updatedAt = now,
            rolesAdminSet = true,
        )
        check(store.saveRoom(updated)) { "Gagal menyimpan anggota baru." }
        val displayName = displayNameFor(slotId)
        return appendMessage(
            roomId, RelayRoom.SENDER_ADMIN,
            "[Sistem] $displayName bergabung ke room.",
            now = now,
        ) ?: updated
    }

    /**
     * Akun yang BISA ditambahkan ke [room] (v1.0.13): terdaftar +
     * login, tapi belum jadi anggota. Dipakai dialog detail room
     * ("tambah anggota") — satu baris per akun dengan nama terdeteksi
     * live + peringatan bila belum terdeteksi. Peran kosong (v1.0.18
     * — peran ditentukan admin saat menambahkan, bukan ditebak).
     */
    fun addablePreviews(room: RelayRoom.Room): List<MemberPreview> {
        val memberSlots = room.members.map { it.slotId }.toSet()
        return eligibleSlotIds().sorted()
            .filter { it !in memberSlots }
            .map { slotId ->
                val detected = detectedNameFor(slotId)
                MemberPreview(
                    slotId = slotId,
                    role = "",
                    detectedName = detected,
                    displayName = RelayRoom.Display.displayName(detected),
                    warning = if (detected.isBlank()) {
                        "Nama akun di slot $slotId belum terdeteksi — " +
                            "pastikan akun yang login di slot ini benar sebelum lanjut."
                    } else {
                        null
                    },
                )
            }
    }

    /**
     * Ubah peran satu anggota (v1.0.18 — dari detail room, kapan
     * saja). [role] teks bebas, boleh kosong (= hapus peran, anggota
     * jadi generik). Menandai room sebagai `rolesAdminSet` (peran
     * kini diputuskan admin — termasuk bila dikosongkan). Giliran
     * berikutnya memakai peran baru ini.
     * Return room terbaru, atau null bila room tidak ada / slot
     * bukan anggota.
     */
    fun updateMemberRole(
        roomId: String,
        slotId: String,
        role: String,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? {
        val room = store.getRoom(roomId) ?: return null
        if (room.members.none { it.slotId == slotId }) return null
        val updated = room.copy(
            members = room.members.map {
                if (it.slotId == slotId) {
                    it.copy(role = role.trim().take(RelayRoom.MAX_ROLE_LENGTH))
                } else {
                    it
                }
            },
            updatedAt = now,
            rolesAdminSet = true,
        )
        check(store.saveRoom(updated)) { "Gagal menyimpan peran anggota." }
        return updated
    }

    /**
     * Ubah topik/deskripsi room (v1.0.18 — dari detail room, kapan
     * saja). [topic] teks bebas, boleh kosong (= hapus topik).
     * Return room terbaru, atau null bila room tidak ada.
     */
    fun updateTopic(
        roomId: String,
        topic: String,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? {
        val room = store.getRoom(roomId) ?: return null
        val updated = room.copy(
            topic = topic.trim().take(RelayRoom.MAX_TOPIC_LENGTH),
            updatedAt = now,
        )
        check(store.saveRoom(updated)) { "Gagal menyimpan topik room." }
        return updated
    }

    /** Validasi bersama [previewMembers] + [createRoom]. */
    private fun validateMembers(members: List<MemberInput>): List<MemberInput> {
        require(members.size >= MIN_MEMBERS) {
            "Room relay butuh minimal $MIN_MEMBERS anggota — " +
                "saat ini hanya ${members.size} akun yang sedang login."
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
     * slotId anggota. [files] = kartu file hasil giliran ini
     * (v1.0.19 — kosong bila tidak ada). Return room terbaru, atau
     * null bila room tidak ada. Teks kosong / pengirim bukan anggota
     * ditolak ([IllegalArgumentException]).
     */
    fun appendMessage(
        roomId: String,
        sender: String,
        text: String,
        round: Int? = null,
        files: List<RelayRoom.AttachedFile> = emptyList(),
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
                files = files,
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
    // Kirim pesan admin + antrean (v1.0.19)
    // ------------------------------------------------------------------

    /**
     * Kirim pesan admin (v1.0.19 — SATU-SATUNYA jalan kirim dari UI):
     * pesan langsung dicatat ke transkrip (langsung tampil sebagai
     * bubble admin) DAN langsung masuk antrean dalam SATU tulis
     * ([RoomStore.appendAndEnqueue]) — tidak ada lagi keputusan
     * "tunggu round selesai dulu" di mana pun. Round berikutnya
     * (langsung, atau begitu round yang berjalan selesai, lewat
     * [MessageQueueDrainer]) mengambil pesan ini dari antrean.
     *
     * v1.0.20 — balasan + lampiran:
     * - [replyToId]/[replyToSlotId]/[replyToText]: pesan ini membalas
     *   entri [replyToId]. Bila yang dibalas jawaban anggota,
     *   [replyToSlotId] = slot anggota itu — round berikutnya HANYA
     *   dijawab anggota itu (tanpa @mention). Balasan ke pesan
     *   admin/sistem: [replyToSlotId] null → broadcast biasa.
     *   [replyToSlotId] yang bukan anggota room diabaikan (broadcast).
     * - [attachments]: lampiran gambar/file yang dikirim admin
     *   (sudah tersimpan di folder "Muse Hub" oleh UI — lihat
     *   [RelayRoom.AttachedFile]). Pesan BOLEH berteks kosong bila
     *   ada lampiran; teks antrean ([RelayRoom.PendingMessage.text])
     *   memakai caption, atau [attachmentNote] bila caption kosong.
     * - [attachmentNote]: catatan lampiran untuk konteks prompt,
     *   mis. "Lampiran: foto.jpg (gambar, 1,2 MB)".
     * Teks kosong TANPA lampiran ditolak ([IllegalArgumentException]);
     * room tidak ada = null.
     */
    fun sendAdminMessage(
        roomId: String,
        text: String,
        replyToId: String? = null,
        replyToSlotId: String? = null,
        replyToText: String? = null,
        attachments: List<RelayRoom.AttachedFile> = emptyList(),
        attachmentNote: String? = null,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? {
        val cleanText = text.trim()
        require(cleanText.isNotBlank() || attachments.isNotEmpty()) {
            "Pesan tidak boleh kosong."
        }
        val room = store.getRoom(roomId) ?: return null
        // Balasan hanya menarget anggota room; slot asing = broadcast.
        val cleanReplySlot = replyToSlotId
            ?.takeIf { slot -> room.members.any { it.slotId == slot } }
        val cleanNote = attachmentNote?.trim()?.take(MAX_ATTACHMENT_NOTE_LENGTH)
            ?.takeIf { it.isNotBlank() }
        // Teks antrean tidak boleh kosong (aturan parse PendingMessage)
        // — caption kosong + lampiran memakai catatan lampiran.
        val displayText = cleanText.ifBlank { cleanNote.orEmpty() }
        require(displayText.isNotBlank()) { "Pesan tidak boleh kosong." }
        val quote = replyToText?.trim()?.take(MAX_REPLY_QUOTE_LENGTH)
            ?.takeIf { it.isNotBlank() }
        return store.appendAndEnqueue(
            roomId,
            RelayRoom.TranscriptEntry(
                id = RelayRoom.newEntryId(),
                sender = RelayRoom.SENDER_ADMIN,
                text = cleanText,
                timestamp = now,
                files = attachments,
                replyToId = replyToId,
                replyToSlotId = cleanReplySlot,
                replyToText = quote,
            ),
            RelayRoom.PendingMessage(
                id = RelayRoom.newPendingId(),
                text = displayText,
                queuedAt = now,
                replyToSlotId = cleanReplySlot,
                replyToText = quote,
                attachmentNote = cleanNote,
            ),
            now = now,
        )
    }

    /**
     * Ambil + hapus pesan antrean tertua di SEMUA room (FIFO global).
     * Dipakai [MessageQueueDrainer]. Return (roomId, pesan), atau
     * null bila tidak ada antrean di mana pun.
     */
    fun takeOldestPending(): Pair<String, RelayRoom.PendingMessage>? =
        store.takeOldestPending()

    /** Kembalikan pesan antrean ke depan antrean room-nya. */
    fun requeueFront(roomId: String, pending: RelayRoom.PendingMessage): Boolean =
        store.requeueFront(roomId, pending)

    /** True bila room ini punya pesan antrean yang belum dijawab. */
    fun hasPending(roomId: String): Boolean = store.hasPending(roomId)

    /** True bila ADA room mana pun yang punya pesan antrean. */
    fun hasAnyPending(): Boolean = store.hasAnyPending()

    // ------------------------------------------------------------------
    // Brief, ringkasan rollover, konteks prompt (R2 + v1.0.13 paralel)
    // ------------------------------------------------------------------

    /**
     * Brief room — pesan PERTAMA yang dikirim ke tiap akun saat room
     * dimulai (R2). Berisi topik (nama room + topik/deskripsi bila
     * ada), peran tiap anggota (ditentukan admin; kosong = tanpa
     * peran tetap), dan daftar semua anggota + perannya (nama tampil
     * LIVE dari [detectedNameBySlot]), plus aturan dasar: 1 room =
     * transkrip lokal + konteks-di-prompt yang sama di tiap akun
     * (tidak ada chatId native), dan pesan admin dikirim ke semua
     * anggota sekaligus — tiap anggota menjawab sesuai perannya bila
     * ada, atau dari konteks percakapan dan topik room bila tanpa
     * peran, tanpa menunggu anggota lain (paralel, v1.0.13).
     */
    fun buildBriefText(
        room: RelayRoom.Room,
        detectedNameBySlot: Map<String, String> = emptyMap(),
    ): String {
        val names = RelayRoom.Display.memberNames(room, detectedNameBySlot)
        val memberLines = room.members.joinToString("\n") { m ->
            val role = RelayRoom.effectiveRole(m.role)
            val roleLabel = if (role.isNotBlank()) role else "tanpa peran tetap"
            "- ${names.getValue(m.slotId)} (${m.slotId}): $roleLabel"
        }
        return buildString {
            append("Room \"${room.name}\" dimulai.\n")
            if (room.topic.isNotBlank()) {
                append("Topik room: ${room.topic}\n")
            }
            append("Anggota:\n")
            append(memberLines)
            append("\n\nAturan: room ini hidup dari percakapan ini — ")
            append("semua giliran lanjut di sini, dengan ringkasan konteks bila terlalu panjang. ")
            append("Pesan admin dikirim ke semua anggota sekaligus; tiap anggota menjawab ")
            append("sesuai perannya bila ada, atau dari konteks percakapan dan topik room ")
            append("bila tanpa peran, tanpa menunggu jawaban anggota lain. ")
            append("Peranmu mengikuti daftar di atas.")
        }
    }

    /**
     * Ringkasan konteks untuk ROLLOVER (R2): dipakai men-seed chat
     * baru bila percakapan terlalu panjang — JANGAN pernah reset
     * kosong. Kini = topik, anggota + peran (ditentukan admin; kosong
     * = tanpa peran tetap), status ronde, dan posisi terakhir (entri
     * transkrip terakhir, maks [maxEntries], teks dipotong 300
     * karakter per entri supaya ringkas).
     *
     * v1.0.13: bagian memori room + baris leader DIHAPUS — tidak ada
     * lagi recall memori / leader di ringkasan.
     */
    fun buildRolloverSummary(
        room: RelayRoom.Room,
        detectedNameBySlot: Map<String, String> = emptyMap(),
        maxEntries: Int = 20,
    ): String {
        val names = RelayRoom.Display.memberNames(room, detectedNameBySlot)
        val memberLines = room.members.joinToString(", ") { m ->
            val role = RelayRoom.effectiveRole(m.role)
            val roleLabel = if (role.isNotBlank()) role else "tanpa peran tetap"
            "${names.getValue(m.slotId)} ($roleLabel)"
        }
        val tail = room.transcript.takeLast(maxEntries.coerceAtLeast(1))
        val lines = tail.joinToString("\n") { e ->
            val who = if (e.isAdmin) "Admin" else names[e.sender] ?: e.sender
            val roundTag = e.round?.let { " [ronde $it]" } ?: ""
            "- $who$roundTag: ${e.text.take(300)}"
        }
        return buildString {
            append("Ringkasan room \"${room.name}\" (lanjutan, bukan awal baru).\n")
            if (room.topic.isNotBlank()) {
                append("Topik room: ${room.topic}\n")
            }
            append("Anggota: $memberLines.\n")
            append("Status ronde: ${room.roundStatus}.\n")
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
     * ke prompt yang dikirim ke akun [slotId] — peran akun itu
     * (ditentukan admin; kosong = generik dari konteks + topik),
     * topik room, daftar anggota + peran, dan riwayat pesan lokal
     * terakhir (maks [maxHistoryEntries] entri). Inilah "chat room"
     * yang dilihat agen itu; tanpa ini tiap giliran akan kehilangan
     * konteks room.
     *
     * v1.0.13 — PARALEL + TANPA MEMORI: tidak ada lagi recall memori
     * (lengkap untuk leader / terbatas untuk anggota) dan tidak ada
     * instruksi "KEPUTUSAN:". Sebagai gantinya prompt menegaskan
     * peran agen itu dan bahwa ia menjawab barengan dengan anggota
     * lain — jangan menunggu mereka, jawab sesuai peranmu (atau dari
     * konteks bila tanpa peran).
     *
     * v1.0.18 — TANPA TEBAKAN NAMA: peran HANYA dari yang tersimpan
     * (admin). Peran kosong = brief generik, tanpa domain apa pun.
     */
    fun memberPromptContext(
        room: RelayRoom.Room,
        slotId: String,
        detectedNameBySlot: Map<String, String> = emptyMap(),
        maxHistoryEntries: Int = 30,
    ): String {
        val member = room.members.firstOrNull { it.slotId == slotId }
            ?: throw IllegalArgumentException("Slot $slotId bukan anggota room.")
        val names = RelayRoom.Display.memberNames(room, detectedNameBySlot)
        val myRole = RelayRoom.effectiveRole(member.role)
        val others = room.members.filter { it.slotId != slotId }.joinToString(", ") { m ->
            val role = RelayRoom.effectiveRole(m.role)
            val roleLabel = if (role.isNotBlank()) " ($role)" else ""
            "${names.getValue(m.slotId)}$roleLabel"
        }
        val tail = room.transcript.takeLast(maxHistoryEntries.coerceAtLeast(1))
        val history = tail.joinToString("\n") { e ->
            val who = if (e.isAdmin) "Admin" else names[e.sender] ?: e.sender
            "- $who: ${e.text.take(300)}"
        }
        return buildString {
            append("Kamu berada di room relay \"${room.name}\".\n")
            if (room.topic.isNotBlank()) {
                append("Topik room: ${room.topic}\n")
            }
            if (myRole.isNotBlank()) {
                append("Peranmu: $myRole. Kerjakan sesuai peranmu — ")
            } else {
                append("Kamu belum punya peran tetap di room ini — jawab dari konteks ")
                append("percakapan dan topik room. ")
            }
            append("Jawabanmu dibaca bersama jawaban anggota lain yang bekerja ")
            append("paralel di bidangnya masing-masing; jangan menunggu mereka.\n")
            append("Anggota lain: $others.\n")
            if (history.isNotBlank()) {
                append("Riwayat room sejauh ini:\n")
                append(history)
            } else {
                append("Belum ada riwayat — kamu giliran pertama setelah brief.")
            }
        }
    }
}
