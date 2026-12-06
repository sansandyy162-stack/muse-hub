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
 * v1.0.13 — ROOM PARALEL PER-DOMAIN: tiap anggota = agen dengan
 * domainnya sendiri (lihat [Domain]). Domain di-resolve dari NAMA
 * TERDETEKSI akun (bukan slotId — slot adalah kursi tetap, nama
 * penghuninya yang bergeser, R4b), disimpan sebagai [Member.role]
 * saat room dibuat, dan dipakai sebagai brief domain tiap giliran.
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
     * [role] = peran teks bebas di room ini. v1.0.13: saat room dibuat
     * otomatis, peran diisi domain agen itu ([Domain.domainFor] dari
     * nama terdeteksi) — mis. "YouTube + FP PodClips". Bila peran
     * kosong, prompt memakai domain live saat itu
     * ([Domain.effectiveRole]).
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
     * Domain tiap agen (v1.0.13 — revisi disetujui user 6 Des 2026
     * 11:09 WIB). Room paralel: tiap akun mengerjakan domainnya
     * sendiri-sendiri, barengan, tanpa tunggu-tungguan.
     *
     * Domain di-resolve dari NAMA TERDETEKSI akun — BUKAN slotId.
     * Slot adalah kursi tetap (R4b): label kursi (acc_dhy/acc_elio/
     * acc_myon) adalah nama lama, penghuninya yang bergeser
     * (Myong→acc_dhy, Dhy→acc_elio, Elio→acc_myon). Yang stabil
     * adalah nama orangnya, jadi pemetaan domain memakai nama depan
     * terdeteksi (case-insensitive). Nama yang tidak dikenal -> ""
     * (tanpa domain — anggota itu tetap jalan sebagai anggota umum).
     */
    object Domain {
        /** Dhy: YouTube + FP PodClips. */
        const val DHY = "YouTube + FP PodClips"

        /** Myong/Myon: Shopee affiliate + Neo Fix. */
        const val MYONG = "Shopee affiliate + Neo Fix"

        /** Elio: AI UGC + Shutterstock. */
        const val ELIO = "AI UGC + Shutterstock"

        /** Domain dari nama terdeteksi (nama depan, tanpa memperhatikan huruf besar-kecil). */
        fun domainFor(detectedName: String?): String {
            val first = detectedName?.trim()?.substringBefore(" ")
                ?.lowercase().orEmpty()
            return when (first) {
                "dhy" -> DHY
                // Nama akun ini dieja "Myon" dan "Myong" di tempat
                // berbeda (slot acc_myon, nama tampil "Myon Asli") —
                // terima keduanya supaya domain tidak hilang.
                "myon", "myong" -> MYONG
                "elio" -> ELIO
                else -> ""
            }
        }

        /**
         * Peran efektif satu anggota untuk prompt/brief: peran yang
         * tersimpan di room menang; bila kosong, pakai domain dari
         * nama terdeteksi live saat itu; bila keduanya kosong,
         * "anggota".
         */
        fun effectiveRole(storedRole: String, detectedName: String?): String {
            val stored = storedRole.trim()
            if (stored.isNotBlank()) return stored
            val domain = domainFor(detectedName)
            if (domain.isNotBlank()) return domain
            return "anggota"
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
