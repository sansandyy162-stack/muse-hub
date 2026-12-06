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
 * Modul ini murni model + JSON codec (tanpa Context Android) supaya
 * bisa di-unit-test di JVM. Penyimpanan ada di [RoomStore], alur buat
 * room + validasi ada di [RelayRoomManager]. Tidak ada ketergantungan
 * ke alur WebView / Dashboard / Chat yang sudah jalan.
 */
object RelayRoom {

    /** Pengirim admin (user) — bedakan dari slotId anggota. */
    const val SENDER_ADMIN = "admin"

    /** Panjang nama room maksimum (karakter). */
    const val MAX_NAME_LENGTH = 60

    /** Panjang peran maksimum per anggota (karakter). */
    const val MAX_ROLE_LENGTH = 200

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
     * [role] = peran teks bebas di room ini (mis. "penulis naskah").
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
     * Satu entri transkrip room.
     *
     * [sender] = [SENDER_ADMIN] untuk pesan admin/user, atau slotId
     * anggota untuk satu giliran relay. [round] = nomor ronde (null
     * bila di luar ronde, mis. brief awal / pesan admin bebas).
     */
    data class TranscriptEntry(
        val id: String,
        val sender: String,
        val text: String,
        val timestamp: Long,
        val round: Int? = null,
    ) {
        /** True bila entri ini pesan admin/user (bukan giliran agen). */
        val isAdmin: Boolean get() = sender == SENDER_ADMIN

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("sender", sender)
            put("text", text)
            put("timestamp", timestamp)
            if (round != null) put("round", round)
        }

        companion object {
            fun fromJson(obj: JSONObject): TranscriptEntry? = try {
                val id = obj.optString("id", "")
                val text = obj.optString("text", "")
                if (id.isBlank() || text.isBlank()) null else TranscriptEntry(
                    id = id,
                    sender = obj.optString("sender", SENDER_ADMIN),
                    text = text,
                    timestamp = obj.optLong("timestamp", 0L),
                    round = if (obj.has("round")) obj.optInt("round") else null,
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
        /**
         * SlotId LEADER room (R1b/R2b — keputusan user 6 Des 2026).
         * Leader = pengelola memori room: merangkum, memutuskan mana
         * yang jadi fakta/keputusan; chat leader menerima brief
         * lengkap (recall) dari memori room. Peran per-room, dipilih
         * user saat buat room; bisa diganti kapan saja via
         * [RelayRoomManager.setLeader] TANPA kehilangan memori —
         * memori di-key by roomId, bukan leader.
         *
         * R1c (keputusan user 6 Des 2026 00:42 WIB — tidak ada leader
         * default): room BARU selalu punya leaderId eksplisit —
         * [RelayRoomManager.createRoom] MENOLAK room tanpa leader.
         * Null = HANYA room lama (sebelum R1b) yang belum punya
         * leader; jalurnya [effectiveLeaderId] (migrasi, bukan
         * default produk).
         */
        val leaderId: String? = null,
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

        /**
         * SlotId leader yang berlaku (R1b).
         *
         * JALUR MIGRASI SAJA (R1c): fallback ke anggota pertama
         * HANYA berlaku untuk room lama sebelum R1b (leaderId null
         * / leader bukan anggota lagi) supaya room lama tetap jalan
         * tanpa migrasi paksa file. Ini BUKAN default produk:
         * room baru SELALU punya leaderId eksplisit (createRoom
         * menolak tanpa leader), dan UI TIDAK PERNAH menampilkan
         * hasil fallback ini sebagai pilihan default / pre-select
         * saat buat room.
         */
        fun effectiveLeaderId(): String =
            leaderId?.takeIf { id -> members.any { it.slotId == id } }
                ?: members.first().slotId

        /** True bila slot ini leader room yang berlaku. */
        fun isLeader(slotId: String): Boolean = effectiveLeaderId() == slotId

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("members", JSONArray().apply { members.forEach { put(it.toJson()) } })
            put(
                "threadsBySlot",
                JSONObject().apply { threadsBySlot.forEach { (k, v) -> put(k, v) } },
            )
            put(
                "transcript",
                JSONArray().apply { transcript.forEach { put(it.toJson()) } },
            )
            put("createdAt", createdAt)
            put("updatedAt", updatedAt)
            put("roundStatus", roundStatus.name)
            // leaderId null = room lama (sebelum R1b) — jangan tulis
            // kunci kosong; fromJson memperlakukannya sama.
            if (leaderId != null) put("leaderId", leaderId)
        }

        companion object {
            fun fromJson(obj: JSONObject): Room? {
                return try {
                val id = obj.optString("id", "")
                val name = obj.optString("name", "")
                if (id.isBlank() || name.isBlank()) return null
                val members = mutableListOf<Member>()
                obj.optJSONArray("members")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { Member.fromJson(it) }?.let { members += it }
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
                    // Room lama tanpa leaderId -> null; migrasi di
                    // effectiveLeaderId() (anggota pertama).
                    leaderId = obj.optString("leaderId", "").ifBlank { null },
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

    /**
     * Key item LazyColumn form buat room (regresi crash v1.0.10,
     * 6 Des 2026 06:10:25: `IllegalArgumentException: Key "acc_dhy"
     * was already used`).
     *
     * Satu LazyColumn form berisi DUA items() — daftar anggota dan
     * pemilih leader — yang sama-sama memakai key slotId mentah.
     * Begitu satu akun dicentang, slotId-nya muncul dua kali dalam
     * satu LazyColumn dan Compose meledak saat item duplikat terukur
     * (scroll/fling). DATANYA tidak ganda (accounts() unik karena
     * registry slot tetap + Map; validateMembers menolak duplikat;
     * selected = Set) — yang bentrok adalah namespace key-nya.
     * Maka key dibedakan per seksi: "member:<slotId>" vs
     * "leader:<slotId>". Jangan pernah memakai slotId mentah sebagai
     * key bila satu LazyColumn memuat akun yang sama di dua seksi.
     */
    fun memberItemKey(slotId: String): String = "member:$slotId"

    /** Key item pemilih leader di form buat room (lihat [memberItemKey]). */
    fun leaderItemKey(slotId: String): String = "leader:$slotId"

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
