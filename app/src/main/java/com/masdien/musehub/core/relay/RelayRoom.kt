package com.masdien.musehub.core.relay

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Model room relay (R1 — v1.0.9).
 *
 * Desain yang sudah disepakati user (5 Des 2026, jangan diubah):
 * - 1 room = 1 chat per akun, dibuat SEKALI saat room dimulai dan
 *   diberi nama sesuai room; pesan pertama = brief room (topik, peran
 *   akun itu, daftar anggota); semua giliran lanjut di chat YANG SAMA.
 * - Rollover hanya bila chat terlalu panjang, di-seed dengan RINGKASAN
 *   konteks (topik, keputusan, peran, posisi terakhir) — jangan pernah
 *   reset kosong; transkrip lengkap room disimpan di aplikasi.
 * - Header room DINAMIS: nama room buatan user, "N Akun Aktif" +
 *   avatar menyesuaikan anggota.
 *
 * v1.0.13 (6 Des 2026 — revisi disetujui user 11:09 WIB):
 * TANPA LEADER, TANPA MEMORI ROOM. Room lama yang masih menyimpan
 * kunci "leaderId" di JSON tetap bisa dibuka: kunci itu DIABAIKAN
 * saat parse (tidak dibaca, tidak ditulis lagi) — migrasi aman tanpa
 * crash. Tidak ada lagi peran leader di model/UI.
 *
 * v1.0.13 — ROOM PARALEL: tiap anggota = agen dengan perannya
 * sendiri (dulu peran ditebak dari NAMA TERDETEKSI akun — bukan
 * slotId, karena slot adalah kursi tetap dan nama penghuninya yang
 * bergeser, R4b), disimpan sebagai [Member.role] saat room dibuat,
 * dan dipakai sebagai brief tiap giliran. Pemetaan nama→peran itu
 * DIHAPUS di v1.0.18 (lihat di bawah).
 *
 * v1.0.18 (6 Des 2026 — perintah user 16:39 WIB): pemetaan
 * nama→domain di atas DIHAPUS TOTAL. Tidak ada lagi peran yang
 * ditebak dari nama akun. Peran tiap anggota ditentukan ADMIN
 * (teks bebas per anggota, disimpan sebagai [Member.role], boleh
 * kosong), ditambah topik/deskripsi room bebas ([Room.topic]).
 * Room lama (v1.0.13–v1.0.17) tidak punya penanda peran-admin
 * ([Room.rolesAdminSet] = false) — peran yang tersimpan di file
 * lama adalah hasil tebakan sistem, jadi DIABAIKAN saat parse
 * (peran jadi kosong = generik); transkrip + anggota room tetap
 * utuh. Admin bisa mengisi peran kapan saja dari detail room.
 */
object RelayRoom {

    /** Pengirim admin (user) — bedakan dari slotId anggota. */
    const val SENDER_ADMIN = "admin"

    /** Panjang nama room maksimum (karakter). */
    const val MAX_NAME_LENGTH = 60

    /** Panjang peran maksimum per anggota (karakter). */
    const val MAX_ROLE_LENGTH = 200

    /** Panjang topik/deskripsi room maksimum (karakter). */
    const val MAX_TOPIC_LENGTH = 500

    /** Status satu ronde relay di room ini. */
    enum class RoundStatus { IDLE, RUNNING }

    /**
     * Satu anggota room.
     *
     * [slotId] = ROUTING KEY, bukan identitas. Slot adalah KURSI
     * TETAP (klarifikasi 6 Des 2026 00:43 WIB — desain kursi tetap,
     * bukan bug pemetaan): akun yang login menempati kursi itu, dan
     * label kursi (acc_dhy/acc_elio/acc_myon/acc_04..acc_10) adalah
     * nama lama dari masa sesi dibuat — BUKAN identitas penghuni
     * sekarang. JANGAN PERNAH memindah sesi antar kursi, me-rename,
     * atau memigrasi slotId — itu merusak login. Karena itu member
     * TIDAK menyimpan snapshot displayName/avatar — nama tampil
     * WAJIB di-resolve LIVE dari detectedName sesi
     * ([RelayRoomDisplay]) setiap kali di-render (header R3, kartu
     * pesan, brief). JANGAN pernah snapshot nama saat room dibuat
     * (temuan R4b, 5 Des 2026).
     * [role] = peran teks bebas di room ini, DITENTUKAN ADMIN (bukan
     * ditebak dari nama akun — v1.0.18). Boleh kosong: anggota tanpa
     * peran menjawab dari konteks percakapan dan topik room.
     * Peran hanya berlaku bila room membawa [Room.rolesAdminSet] =
     * true; pada room lama (tanpa penanda itu) peran tersimpan
     * diabaikan saat parse (lihat [Room.fromJson]).
     *
     * JANGAN rename/migrasi slotId (nama proses + WebView data dir) —
     * yang diperbaiki hanya lapisan tampil.
     */
    data class Member(
        val slotId: String,
        val role: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("slotId", slotId)
            put("role", role)
        }

        companion object {
            fun fromJson(obj: JSONObject): Member? = try {
                val slotId = obj.optString("slotId", "")
                // Kunci displayName/avatarInitial dari draf lama sengaja
                // diabaikan: nama tampil selalu di-resolve live (R4b).
                if (slotId.isBlank()) null else Member(
                    slotId = slotId,
                    role = obj.optString("role", ""),
                )
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * Resolusi nama tampil LIVE (temuan R4b, 5 Des 2026).
     *
     * Aturan: nama terdeteksi dari sesi
     * (`DashboardStore.getAccountInfo(slotId).detectedName`) SELALU
     * menang. Prioritas lama (nama manual > nama terdeteksi) bisa
     * salah karena label kursi adalah nama lama, bukan penghuni
     * sekarang (kursi tetap, 6 Des 00:43 WIB). Bila nama belum
     * terdeteksi, tampilkan [DETECTING_LABEL] (jangan tebak dari
     * nama default slot / nama manual) — identitas yang belum
     * terverifikasi harus kelihatan belum terverifikasi. Dipakai R3
     * saat render header + kartu pesan, dan R2 saat membangun
     * brief/ringkasan.
     */
    object Display {
        /** Label bila nama akun di slot itu belum terdeteksi dari sesi. */
        const val DETECTING_LABEL = "Mendeteksi…"

        /** Nama tampil live: detectedName, atau [DETECTING_LABEL]. */
        fun displayName(detectedName: String?): String {
            val detected = detectedName?.trim().orEmpty()
            return detected.ifBlank { DETECTING_LABEL }
        }

        /** Huruf awal avatar, diturunkan dari nama tampil live. */
        fun avatarInitial(displayName: String): String =
            displayName.firstOrNull()?.toString() ?: "?"

        /** Nama tampil live semua anggota room dari peta slotId -> detectedName. */
        fun memberNames(
            room: Room,
            detectedNameBySlot: Map<String, String>,
        ): Map<String, String> =
            room.members.associate { m ->
                m.slotId to displayName(detectedNameBySlot[m.slotId])
            }
    }

    /**
     * Satu file hasil giliran agen (v1.0.19 — "file hasil agen juga
     * dikirim di room"): kartu file yang terikat ke satu entri
     * transkrip giliran ([TranscriptEntry.files]).
     *
     * Dua macam lokasi (salah satu WAJIB terisi):
     * - [localPath] = file SUDAH ADA di disk (jalur absolut) — hasil
     *   deteksi snapshot folder unduhan "Muse Hub" selama giliran;
     *   dibuka langsung via [RealFileRepository.openFile].
     * - [downloadUrl] = tautan unduh http(s) yang muncul di teks
     *   balasan agen — BELUM diunduh; ketuk kartu → unduh dulu ke
     *   folder "Muse Hub" (jadi ikut masuk menu File Download),
     *   lalu dibuka via openFile.
     * [sizeBytes] null = ukuran tidak diketahui (tautan jarak jauh
     * yang belum diunduh). JANGAN PERNAH mengarang file: hanya
     * lampirkan file yang terverifikasi ada di disk atau URL unduh
     * valid dari balasan — bila tidak ada, tidak ada kartu.
     */
    data class AttachedFile(
        val name: String,
        val sizeBytes: Long? = null,
        val localPath: String? = null,
        val downloadUrl: String? = null,
    ) {
        /** True bila file sudah ada di disk (buka langsung). */
        val isLocal: Boolean get() = !localPath.isNullOrBlank()

        /** True bila ini tautan unduh (unduh dulu, baru buka). */
        val isRemote: Boolean get() = !isLocal && !downloadUrl.isNullOrBlank()

        fun toJson(): JSONObject = JSONObject().apply {
            put("name", name)
            if (sizeBytes != null) put("sizeBytes", sizeBytes)
            if (localPath != null) put("localPath", localPath)
            if (downloadUrl != null) put("downloadUrl", downloadUrl)
        }

        companion object {
            fun fromJson(obj: JSONObject): AttachedFile? = try {
                val name = obj.optString("name", "")
                val localPath = obj.optString("localPath", "").ifBlank { null }
                val downloadUrl = obj.optString("downloadUrl", "").ifBlank { null }
                if (name.isBlank() || (localPath == null && downloadUrl == null)) {
                    null
                } else {
                    AttachedFile(
                        name = name,
                        sizeBytes = if (obj.has("sizeBytes")) obj.optLong("sizeBytes") else null,
                        localPath = localPath,
                        downloadUrl = downloadUrl,
                    )
                }
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * Satu entri transkrip room.
     *
     * [sender] = [SENDER_ADMIN] untuk pesan admin/user, atau slotId
     * anggota untuk satu giliran relay. [round] = nomor ronde (null
     * bila di luar ronde, mis. brief awal / pesan admin bebas).
     * [files] = kartu file hasil giliran ini (v1.0.19 — kosong bila
     * giliran tidak menghasilkan file; tidak pernah dikarang) atau
     * lampiran yang dikirim admin (v1.0.20 — gambar/file via [+];
     * entri boleh berteks KOSONG bila ada lampiran).
     * [replyToId]/[replyToSlotId]/[replyToText] = balasan (v1.0.20):
     * entri ini membalas entri [replyToId]; bila yang dibalas adalah
     * jawaban anggota, [replyToSlotId] = slot anggota itu (round
     * berikutnya hanya dijawab anggota itu — tanpa @mention);
     * balasan ke pesan admin/sistem punya [replyToSlotId] null
     * (broadcast biasa). [replyToText] = kutipan pesan yang dibalas
     * (maks 200 karakter saat dicatat).
     */
    data class TranscriptEntry(
        val id: String,
        val sender: String,
        val text: String,
        val timestamp: Long,
        val round: Int? = null,
        val files: List<AttachedFile> = emptyList(),
        val replyToId: String? = null,
        val replyToSlotId: String? = null,
        val replyToText: String? = null,
    ) {
        /** True bila entri ini pesan admin/user (bukan giliran agen). */
        val isAdmin: Boolean get() = sender == SENDER_ADMIN

        /** True bila entri ini membalas pesan lain. */
        val isReply: Boolean get() = replyToId != null

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("sender", sender)
            put("text", text)
            put("timestamp", timestamp)
            if (round != null) put("round", round)
            if (files.isNotEmpty()) {
                put("files", JSONArray().apply { files.forEach { put(it.toJson()) } })
            }
            if (replyToId != null) put("replyToId", replyToId)
            if (replyToSlotId != null) put("replyToSlotId", replyToSlotId)
            if (replyToText != null) put("replyToText", replyToText)
        }

        companion object {
            fun fromJson(obj: JSONObject): TranscriptEntry? = try {
                val id = obj.optString("id", "")
                val text = obj.optString("text", "")
                // v1.0.20: teks BOLEH kosong bila ada lampiran
                // (pesan admin yang hanya berisi gambar/file).
                val files = obj.optJSONArray("files")?.let { arr ->
                    buildList {
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { AttachedFile.fromJson(it) }
                                ?.let { add(it) }
                        }
                    }
                } ?: emptyList()
                if (id.isBlank() || (text.isBlank() && files.isEmpty())) null else TranscriptEntry(
                    id = id,
                    sender = obj.optString("sender", SENDER_ADMIN),
                    text = text,
                    timestamp = obj.optLong("timestamp", 0L),
                    round = if (obj.has("round")) obj.optInt("round") else null,
                    files = files,
                    replyToId = obj.optString("replyToId", "").ifBlank { null },
                    replyToSlotId = obj.optString("replyToSlotId", "").ifBlank { null },
                    replyToText = obj.optString("replyToText", "").ifBlank { null },
                )
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * Peran efektif satu anggota untuk prompt/brief (v1.0.18):
     * HANYA peran yang tersimpan (ditentukan admin). TIDAK ADA
     * tebakan dari nama akun — pemetaan nama→domain v1.0.13 sudah
     * dihapus. Peran kosong = "" (pemanggil memakai brief generik).
     */
    fun effectiveRole(storedRole: String): String = storedRole.trim()

    /** True bila anggota ini punya peran yang ditentukan admin. */
    fun hasRole(storedRole: String): Boolean = storedRole.trim().isNotBlank()

    /**
     * Satu pesan admin yang MENUNGGU giliran dijawab (v1.0.19 —
     * antrean pesan): admin boleh kirim kapan saja, termasuk saat
     * round sedang berjalan — pesan itu langsung tampil di transkrip
     * (dicatat [RelayRoomManager.sendAdminMessage]) dan masuk
     * antrean ini sampai ada round kosong yang menjawabnya (FIFO,
     * tertua dulu, lintas room). [queuedAt] = kapan pesan dikirim
     * (dipakai urutan antrean global); [id] unik per pesan.
     * [replyToSlotId]/[replyToText] = balasan (v1.0.20): bila pesan
     * ini membalas jawaban anggota, hanya slot itu yang menjawab
     * (tanpa @mention); null = aturan @mention biasa. [replyToText]
     * = kutipan pesan yang dibalas (masuk konteks prompt).
     * [attachmentNote] = catatan lampiran (v1.0.20), mis. "Lampiran:
     * foto.jpg (gambar, 1,2 MB)" — masuk konteks prompt + dipakai
     * sebagai teks antrean bila caption kosong.
     * Antrean PERSISTEN di file room yang sama (rooms.json) supaya
     * tidak hilang bila aplikasi ditutup/dibunuh di tengah antrean.
     */
    data class PendingMessage(
        val id: String,
        val text: String,
        val queuedAt: Long,
        val replyToSlotId: String? = null,
        val replyToText: String? = null,
        val attachmentNote: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("text", text)
            put("queuedAt", queuedAt)
            if (replyToSlotId != null) put("replyToSlotId", replyToSlotId)
            if (replyToText != null) put("replyToText", replyToText)
            if (attachmentNote != null) put("attachmentNote", attachmentNote)
        }

        companion object {
            fun fromJson(obj: JSONObject): PendingMessage? = try {
                val id = obj.optString("id", "")
                val text = obj.optString("text", "")
                if (id.isBlank() || text.isBlank()) null else PendingMessage(
                    id = id,
                    text = text,
                    queuedAt = obj.optLong("queuedAt", 0L),
                    replyToSlotId = obj.optString("replyToSlotId", "").ifBlank { null },
                    replyToText = obj.optString("replyToText", "").ifBlank { null },
                    attachmentNote = obj.optString("attachmentNote", "").ifBlank { null },
                )
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * Satu room relay.
     *
     * TIDAK ADA chatId native (temuan R2, 5 Des 2026 — terverifikasi
     * di kode): tidak ada endpoint /chat/create, tidak ada field
     * chatId di protokol native (grep chatId di modul native: nol
     * hasil). Kirim native hanya POST /chat/subscribe + /chat/stream
     * ke "chat aktif daemon" tanpa identitas chat, dan node_id adalah
     * UUID baru tiap kirim (ID PESAN, bukan ID chat) — JANGAN PERNAH
     * disimpan sebagai identitas chat.
     *
     * Maka [threadsBySlot] menyimpan, per slotId anggota:
     * - `"local:<roomId>"` — penanda lokal: room ini tidak punya chat
     *   di sisi native; REALITAS room = transkrip lokal ([transcript])
     *   + konteks yang disisipkan ke prompt tiap giliran (R2,
     *   [RelayRoomManager.memberPromptContext]).
     * - URL thread WebView (`https://…`) — HANYA bila terbukti pesan
     *   native mendarat di chat WebView itu (BELUM terbukti saat R1;
     *   R2 dilarang mengisinya sebelum ada bukti).
     * Nilai lain (mis. UUID telanjang / node_id) DITOLAK store.
     *
     * [transcript] = transkrip LENGKAP room, urut waktu menaik.
     *
     * [topic] = topik/deskripsi room, teks bebas dari admin (v1.0.18,
     * opsional, boleh kosong) — konteks bersama untuk semua anggota.
     *
     * [pendingMessages] = antrean pesan admin yang BELUM dijawab
     * (v1.0.19 — lihat [PendingMessage]): pesan yang dikirim saat
     * round sedang berjalan menunggu di sini (FIFO, tertua dulu)
     * sampai ada round kosong. Kosong = tidak ada yang menunggu.
     * Room lama (tanpa kunci ini di JSON) dibaca sebagai antrean
     * kosong — migrasi aman tanpa crash.
     *
     * [rolesAdminSet] = true bila peran anggota di room ini sudah
     * diputuskan admin (room v1.0.18+). Room lama (v1.0.13–v1.0.17)
     * tidak membawa kunci ini → false: peran tersimpan di file lama
     * adalah hasil tebakan sistem (pemetaan nama→domain yang sudah
     * dihapus), jadi DIABAIKAN saat parse — anggota room lama
     * berperang kosong (generik) sampai admin mengisinya dari detail
     * room. Transkrip + anggota tetap utuh.
     *
     * v1.0.13: TANPA LEADER (field leaderId dihapus dari model).
     * JSON room lama yang masih membawa kunci "leaderId" tetap
     * di-parse tanpa crash — kuncinya diabaikan di [fromJson].
     */
    data class Room(
        val id: String,
        val name: String,
        val members: List<Member>,
        val threadsBySlot: Map<String, String> = emptyMap(),
        val transcript: List<TranscriptEntry> = emptyList(),
        val createdAt: Long,
        val updatedAt: Long,
        val roundStatus: RoundStatus = RoundStatus.IDLE,
        val topic: String = "",
        val rolesAdminSet: Boolean = false,
        val pendingMessages: List<PendingMessage> = emptyList(),
    ) {
        /** Jumlah anggota — dipakai header "N Akun Aktif" (R3). */
        val activeMemberCount: Int get() = members.size

        /** Subjudul header room, mis. "3 Akun Aktif". */
        val activeLabel: String get() = "$activeMemberCount Akun Aktif"

        /** Penanda/URL thread room untuk satu slot, atau null bila belum ada. */
        fun threadFor(slotId: String): String? = threadsBySlot[slotId]

        /** True bila slot ini sudah punya penanda lokal "local:<roomId>". */
        fun hasLocalMarker(slotId: String): Boolean =
            threadsBySlot[slotId] == localMarker(id)

        /** True bila slot ini punya threadUrl WebView yang terbukti. */
        fun hasProvenThreadUrl(slotId: String): Boolean =
            threadsBySlot[slotId]?.let(::isThreadUrl) == true

        /** True bila SEMUA anggota sudah punya penanda lokal (siap relay). */
        val allMembersMarked: Boolean get() =
            members.isNotEmpty() && members.all { hasLocalMarker(it.slotId) }

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("topic", topic)
            put("rolesAdminSet", rolesAdminSet)
            put("members", JSONArray().apply { members.forEach { put(it.toJson()) } })
            put(
                "threadsBySlot",
                JSONObject().apply { threadsBySlot.forEach { (k, v) -> put(k, v) } },
            )
            put(
                "transcript",
                JSONArray().apply { transcript.forEach { put(it.toJson()) } },
            )
            put(
                "pendingMessages",
                JSONArray().apply { pendingMessages.forEach { put(it.toJson()) } },
            )
            put("createdAt", createdAt)
            put("updatedAt", updatedAt)
            put("roundStatus", roundStatus.name)
            // v1.0.13: leaderId TIDAK ditulis lagi. Room lama yang
            // masih membawa kunci itu diabaikan saat parse (di bawah).
        }

        companion object {
            fun fromJson(obj: JSONObject): Room? {
                return try {
                val id = obj.optString("id", "")
                val name = obj.optString("name", "")
                if (id.isBlank() || name.isBlank()) return null
                val members = mutableListOf<Member>()
                // v1.0.18: peran tersimpan hanya dipakai bila room ini
                // membawa penanda rolesAdminSet=true. Room lama (tanpa
                // penanda) menyimpan peran hasil tebakan sistem
                // (pemetaan nama→domain yang sudah dihapus) — peran
                // itu DIABAIKAN, anggota jadi tanpa peran (generik).
                val rolesAdminSet = obj.optBoolean("rolesAdminSet", false)
                obj.optJSONArray("members")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { Member.fromJson(it) }?.let {
                            members += if (rolesAdminSet) it else it.copy(role = "")
                        }
                    }
                }
                if (members.isEmpty()) return null
                val threads = mutableMapOf<String, String>()
                obj.optJSONObject("threadsBySlot")?.let { c ->
                    c.keys().forEach { k ->
                        val v = c.optString(k, "")
                        if (v.isNotBlank()) threads[k] = v
                    }
                }
                val transcript = mutableListOf<TranscriptEntry>()
                obj.optJSONArray("transcript")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { TranscriptEntry.fromJson(it) }
                            ?.let { transcript += it }
                    }
                }
                // v1.0.19: antrean pesan yang belum dijawab. Room lama
                // (tanpa kunci ini) dibaca sebagai antrean kosong.
                val pending = mutableListOf<PendingMessage>()
                obj.optJSONArray("pendingMessages")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { PendingMessage.fromJson(it) }
                            ?.let { pending += it }
                    }
                }
                Room(
                    id = id,
                    name = name,
                    members = members,
                    threadsBySlot = threads,
                    transcript = transcript,
                    createdAt = obj.optLong("createdAt", 0L),
                    updatedAt = obj.optLong("updatedAt", 0L),
                    roundStatus = try {
                        RoundStatus.valueOf(obj.optString("roundStatus", "IDLE"))
                    } catch (e: IllegalArgumentException) {
                        RoundStatus.IDLE
                    },
                    topic = obj.optString("topic", ""),
                    rolesAdminSet = rolesAdminSet,
                    pendingMessages = pending,
                    // v1.0.13: kunci "leaderId" dari room lama (v1.0.9–
                    // v1.0.12) sengaja TIDAK dibaca — diabaikan, bukan
                    // error. Room lama tetap terbuka, anggotanya tetap.
                )
            } catch (e: Exception) {
                null
            }
            }
        }
    }

    /** Id unik room baru ("room_" + UUID). */
    fun newId(): String = "room_" + UUID.randomUUID().toString()

    /** Id unik entri transkrip baru. */
    fun newEntryId(): String = "msg_" + UUID.randomUUID().toString()

    /** Id unik pesan antrean baru. */
    fun newPendingId(): String = "pend_" + UUID.randomUUID().toString()

    /**
     * Key item LazyColumn form buat room (regresi crash v1.0.10,
     * 6 Des 2026 06:10:25: `IllegalArgumentException: Key "acc_dhy"
     * was already used`).
     *
     * Penyebab lama: satu LazyColumn form berisi DUA items() — daftar
     * anggota dan pemilih leader — yang sama-sama memakai key slotId
     * mentah. v1.0.13 menghapus pemilih leader (dan checklist anggota
     * — buat room kini auto-anggota), jadi LazyColumn form hanya punya
     * SATU seksi akun; kelas bug key ganda itu hilang bersama
     * seksinya. Key tetap diberi namespace "member:" supaya tetap
     * unik bila satu daftar memuat akun yang sama di dua peran.
     */
    fun memberItemKey(slotId: String): String = "member:$slotId"

    /**
     * Penanda lokal thread room (R2): "local:<roomId>".
     * BUKAN chatId — tidak ada chatId native (lihat dok [Room]).
     */
    const val LOCAL_MARKER_PREFIX = "local:"

    /** Penanda lokal untuk satu room. */
    fun localMarker(roomId: String): String = LOCAL_MARKER_PREFIX + roomId

    /** True bila nilai ini penanda lokal "local:…". */
    fun isLocalMarker(value: String): Boolean = value.startsWith(LOCAL_MARKER_PREFIX)

    /** True bila nilai ini URL thread WebView (http/https). */
    fun isThreadUrl(value: String): Boolean =
        value.startsWith("https://") || value.startsWith("http://")
}
