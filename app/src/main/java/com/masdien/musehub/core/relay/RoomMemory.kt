package com.masdien.musehub.core.relay

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Model MEMORI ROOM (R1b/R2b — v1.0.9; keputusan arsitektur user
 * 6 Des 2026, jangan diubah).
 *
 * Penyimpanan memori = DI APLIKASI (source of truth): hanya aplikasi
 * yang melihat SEMUA pesan dari SEMUA anggota (tiap anggota hanya
 * melihat chat room-nya sendiri), dan memori tidak boleh hilang kalau
 * akun leader logout/diganti. Memori di-key by roomId, BUKAN leader —
 * ganti leader tidak menghapus memori.
 *
 * Desain dipinjam dari Ingatan (studi desain saja — TIDAK ada kode
 * Ingatan yang dijalankan/dikopi ke repo ini):
 * - Fakta punya kategori (`fact`/`rule`/`procedure`/`preference`),
 *   tanggal tinjau (`reviewDate`, bawaan +30 hari), dan pin.
 * - `retract` menarik fakta yang ternyata TIDAK PERNAH benar: fakta
 *   ditutup dan disimpan sebagai TOMBSTONE (barisnya tetap ada,
 *   dengan `retractedAt` + alasan) — bukan dihapus. Fakta yang
 *   di-retract TIDAK ikut recall, tapi tetap tersimpan dan bisa
 *   dilihat lewat `listMemories(includeRetracted = true)`.
 * - Teks yang sama persis (normalisasi: huruf kecil, spasi diringkas,
 *   tanda baca akhir dibuang — ala Ingatan `fact_text_key`) dengan
 *   kategori yang sama TIDAK bisa dicatat lagi selama tombstone-nya
 *   ada: penulisan ditolak dengan menyebut kapan + kenapa ditarik.
 *   Ini sengaja EKSAK, bukan fuzzy: dua pernyataan yang beda hanya
 *   di angka ("Rp 15.000" vs "Rp 18.000") harus tetap bisa dicatat —
 *   yang diblokir hanya pengulangan kalimat yang sama dari sumber
 *   yang sama-sama salah.
 * - Setiap perubahan masuk AUDIT LOG append-only per room (dibuat /
 *   pin / unpin / retract / ganti leader — kapan, oleh siapa/sumber
 *   apa). Tidak ada `forget` (hapus permanen) di v1 — penghapusan
 *   permanen butuh keputusan user tersendiri; hapus room ikut
 *   menghapus state memorinya ([RoomMemoryStore.deleteRoomState]).
 *
 * Modul ini murni model + JSON codec (tanpa Context Android) supaya
 * bisa di-unit-test di JVM. Penyimpanan ada di [RoomMemoryStore],
 * alur domain (leader, record, recall, rollover) ada di
 * [RelayRoomManager]. Tidak ada ketergantungan ke alur WebView /
 * Dashboard / Chat yang sudah jalan.
 */
object RoomMemory {

    /** Tag fakta keputusan — dipakai scoping brief + hook engine. */
    const val DECISION_TAG = "keputusan"

    /** Awalan tag peran: "peran:<teks peran, huruf kecil>". */
    const val ROLE_TAG_PREFIX = "peran:"

    /** Awalan tag topik: "topik:<topik, huruf kecil>". */
    const val TOPIC_TAG_PREFIX = "topik:"

    /**
     * Penanda eksplisit keputusan di balasan leader (heuristik v1,
     * lihat [RelayEngine]): baris yang diawali ini dicatat sebagai
     * fakta keputusan. Tanpa penanda ini TIDAK ADA yang auto-dicatat.
     */
    const val DECISION_MARKER = "KEPUTUSAN:"

    /** Jarak tanggal tinjau bawaan dari tanggal dibuat (hari). */
    const val DEFAULT_REVIEW_AFTER_DAYS = 30L

    /** 1 hari dalam milidetik — dipakai hitung tanggal tinjau. */
    const val DAY_MS = 86_400_000L

    /** Kategori fakta (dipinjam dari Ingatan). */
    enum class MemoryCategory {
        FACT, RULE, PROCEDURE, PREFERENCE;

        companion object {
            fun fromName(name: String): MemoryCategory = try {
                valueOf(name.uppercase())
            } catch (e: IllegalArgumentException) {
                FACT
            }
        }
    }

    /** Aksi yang tercatat di audit log memori room. */
    enum class AuditAction {
        CREATED, PINNED, UNPINNED, RETRACTED, LEADER_CHANGED;

        companion object {
            fun fromName(name: String): AuditAction? = try {
                valueOf(name.uppercase())
            } catch (e: IllegalArgumentException) {
                null
            }
        }
    }

    /**
     * Satu fakta memori room.
     *
     * [source] = asal pencatatan: "usulan leader" (leader mengusulkan
     * di chatnya), "pesan ditandai keputusan" (pesan ditandai user /
     * API [RelayRoomManager.recordDecision]), atau "KEPUTUSAN: dari
     * balasan leader" (hook engine). [createdBy] = slotId leader yang
     * mencatat, atau "admin" bila user yang mencatat langsung.
     * [tags] = tag scoping: "keputusan", "peran:<peran>",
     * "topik:<topik>"; TANPA tag = fakta umum (terlihat semua anggota).
     * [reviewDate] = tanggal tinjau (epoch ms); fakta yang lewat
     * tanggal tinjau tetap aktif tapi ditandai "perlu ditinjau" di
     * recall (ala Ingatan "check first") — tidak auto-hilang.
     */
    data class Fact(
        val id: String,
        val text: String,
        val category: MemoryCategory = MemoryCategory.FACT,
        val createdAt: Long,
        /** Tanggal tinjau (epoch ms). Bawaan = createdAt + 30 hari. */
        val reviewDate: Long,
        val pinned: Boolean = false,
        /** Terisi bila fakta di-retract (tombstone) — tetap tersimpan. */
        val retractedAt: Long? = null,
        val retractReason: String? = null,
        val source: String = "",
        val createdBy: String = "",
        val tags: List<String> = emptyList(),
    ) {
        /** True bila fakta di-retract (tombstone). */
        val isRetracted: Boolean get() = retractedAt != null

        /** True bila fakta aktif (boleh ikut recall). */
        val isActive: Boolean get() = !isRetracted

        /** True bila fakta keputusan (tag "keputusan"). */
        val isDecision: Boolean get() = DECISION_TAG in tags

        /** True bila fakta aktif dan sudah lewat tanggal tinjau. */
        fun isOverdue(now: Long): Boolean = isActive && reviewDate < now

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("text", text)
            put("category", category.name)
            put("createdAt", createdAt)
            put("reviewDate", reviewDate)
            put("pinned", pinned)
            if (retractedAt != null) put("retractedAt", retractedAt)
            if (retractReason != null) put("retractReason", retractReason)
            put("source", source)
            put("createdBy", createdBy)
            put("tags", JSONArray().apply { tags.forEach { put(it) } })
        }

        companion object {
            fun fromJson(obj: JSONObject): Fact? = try {
                val id = obj.optString("id", "")
                val text = obj.optString("text", "")
                if (id.isBlank() || text.isBlank()) null else Fact(
                    id = id,
                    text = text,
                    category = MemoryCategory.fromName(
                        obj.optString("category", "FACT"),
                    ),
                    createdAt = obj.optLong("createdAt", 0L),
                    reviewDate = obj.optLong(
                        "reviewDate",
                        defaultReviewDate(obj.optLong("createdAt", 0L)),
                    ),
                    pinned = obj.optBoolean("pinned", false),
                    retractedAt = if (obj.has("retractedAt")) {
                        obj.optLong("retractedAt")
                    } else {
                        null
                    },
                    retractReason = obj.optString("retractReason", "").ifBlank { null },
                    source = obj.optString("source", ""),
                    createdBy = obj.optString("createdBy", ""),
                    tags = mutableListOf<String>().apply {
                        obj.optJSONArray("tags")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val t = arr.optString(i, "").trim()
                                if (t.isNotBlank()) add(t)
                            }
                        }
                    },
                )
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * Satu entri audit log memori room (append-only).
     * [memoryId] null untuk aksi tingkat room ([AuditAction.LEADER_CHANGED]).
     */
    data class AuditEntry(
        val id: String,
        val roomId: String,
        val memoryId: String?,
        val timestamp: Long,
        val action: AuditAction,
        /** Siapa/sumber apa: slotId leader, atau "admin" (user). */
        val actor: String,
        val detail: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("roomId", roomId)
            if (memoryId != null) put("memoryId", memoryId)
            put("timestamp", timestamp)
            put("action", action.name)
            put("actor", actor)
            put("detail", detail)
        }

        companion object {
            fun fromJson(obj: JSONObject): AuditEntry? = try {
                val id = obj.optString("id", "")
                val roomId = obj.optString("roomId", "")
                val action = AuditAction.fromName(obj.optString("action", ""))
                    ?: return null
                if (id.isBlank() || roomId.isBlank()) null else AuditEntry(
                    id = id,
                    roomId = roomId,
                    memoryId = obj.optString("memoryId", "").ifBlank { null },
                    timestamp = obj.optLong("timestamp", 0L),
                    action = action,
                    actor = obj.optString("actor", ""),
                    detail = obj.optString("detail", ""),
                )
            } catch (e: Exception) {
                null
            }
        }
    }

    /** Id unik fakta memori baru ("mem_" + UUID). */
    fun newFactId(): String = "mem_" + UUID.randomUUID().toString()

    /** Id unik entri audit baru ("maudit_" + UUID). */
    fun newAuditId(): String = "maudit_" + UUID.randomUUID().toString()

    /** Tanggal tinjau bawaan: dibuat + [days] hari (default 30). */
    fun defaultReviewDate(createdAt: Long, days: Long = DEFAULT_REVIEW_AFTER_DAYS): Long =
        createdAt + days * DAY_MS

    /**
     * Normalisasi teks untuk cek tombstone (ala Ingatan
     * `fact_text_key`): huruf kecil, spasi diringkas, tanda baca
     * akhir (`.!?`) dibuang. Dua teks yang sama setelah normalisasi
     * dianggap pernyataan yang sama.
     */
    fun normalizeText(text: String): String =
        text.trim().lowercase()
            .replace(Regex("\\s+"), " ")
            .trimEnd('.', '!', '?', ' ', '\t', '\n')

    /** Tag peran dari teks peran anggota (huruf kecil, dipangkas). */
    fun roleTag(role: String): String =
        ROLE_TAG_PREFIX + role.trim().lowercase()

    /** Tag topik dari teks topik (huruf kecil, dipangkas). */
    fun topicTag(topic: String): String =
        TOPIC_TAG_PREFIX + topic.trim().lowercase()

    /**
     * Aturan scoping brief anggota (R1b — sederhana, didokumentasikan):
     * fakta terlihat oleh anggota bila SALAH SATU terpenuhi:
     * 1. pin — fakta pin terlihat SEMUA anggota;
     * 2. keputusan — fakta bertag "keputusan" terlihat SEMUA anggota
     *    (keputusan leader harus diketahui semua anggota);
     * 3. umum — fakta TANPA tag peran terlihat SEMUA anggota
     *    (termasuk yang hanya bertag topik: topik itu topik room);
     * 4. peran cocok — fakta bertag "peran:<peran>" HANYA terlihat
     *    anggota yang perannya cocok (huruf kecil, dipangkas).
     * Fakta bertag peran anggota LAIN tidak terlihat anggota ini.
     * Leader TIDAK kena scoping ini — leader selalu dapat recall
     * lengkap ([RelayRoomManager.buildLeaderRecall]).
     */
    fun isVisibleToMember(fact: Fact, memberRole: String): Boolean {
        if (fact.pinned || fact.isDecision) return true
        val roleTags = fact.tags.filter { it.startsWith(ROLE_TAG_PREFIX) }
        if (roleTags.isEmpty()) return true
        return roleTags.any { it == roleTag(memberRole) }
    }
}
