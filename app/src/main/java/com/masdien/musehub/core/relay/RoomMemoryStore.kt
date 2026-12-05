package com.masdien.musehub.core.relay

import android.content.Context
import com.masdien.musehub.core.store.AtomicJsonStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Store memori room (R1b/R2b — v1.0.9).
 *
 * KEPUTUSAN LOKASI FILE: memori disimpan di file TERPISAH
 * `filesDir/relay/memories.json` (bukan di dalam `rooms.json`):
 * - `rooms.json` adalah rekaman R1/R3 (room + transkrip) yang sudah
 *   stabil dan sering dibaca UI; memori + audit log ditulis dengan
 *   frekuensi sendiri (record/pin/retract/ganti leader) — file
 *   terpisah mencegah tulis memori menimpa transkrip dan sebaliknya,
 *   dan menjaga ukuran kedua file tetap terkendali (transkrip bisa
 *   panjang, audit log terus bertambah).
 * - Memori di-key by roomId (bukan leader) — ganti leader tidak
 *   memindahkan apa pun; hapus room menghapus state memorinya.
 * - Format: satu objek JSON `{ roomId: { "memories": [...],
 *   "audit": [...] } }`.
 *
 * Pola yang sama seperti [RoomStore]: tulis atomik (tmp + rename),
 * baca toleran terhadap file rusak — file rusak / tidak bisa di-parse
 * = state kosong, JANGAN crash; entri room/fakta/audit yang rusak
 * dilewati satu per satu. Semua operasi `synchronized`
 * (baca-modifikasi-tulis satu kunci) supaya dua pemanggil tidak
 * saling menimpa (lost-update).
 *
 * Konstruktor utama memakai [File] langsung supaya bisa di-unit-test
 * di JVM tanpa Context Android; [forContext] adalah jalan masuk
 * produksi (file `filesDir/relay/memories.json`).
 */
class RoomMemoryStore(private val storeFile: File) {

    companion object {
        /** Nama file memori di dalam direktori relay (lihat [RoomStore.DIR]). */
        const val FILE_NAME = "memories.json"

        /** Store produksi: `filesDir/relay/memories.json`. */
        fun forContext(context: Context): RoomMemoryStore =
            RoomMemoryStore(AtomicJsonStore.file(context, RoomStore.DIR, FILE_NAME))
    }

    /** State memori + audit satu room. */
    data class RoomState(
        val memories: List<RoomMemory.Fact> = emptyList(),
        val audit: List<RoomMemory.AuditEntry> = emptyList(),
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("memories", JSONArray().apply { memories.forEach { put(it.toJson()) } })
            put("audit", JSONArray().apply { audit.forEach { put(it.toJson()) } })
        }

        companion object {
            fun fromJson(obj: JSONObject): RoomState? = try {
                val memories = mutableListOf<RoomMemory.Fact>()
                obj.optJSONArray("memories")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { RoomMemory.Fact.fromJson(it) }
                            ?.let { memories += it }
                    }
                }
                val audit = mutableListOf<RoomMemory.AuditEntry>()
                obj.optJSONArray("audit")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { RoomMemory.AuditEntry.fromJson(it) }
                            ?.let { audit += it }
                    }
                }
                RoomState(memories = memories, audit = audit)
            } catch (e: Exception) {
                null
            }
        }
    }

    // ------------------------------------------------------------------
    // Baca
    // ------------------------------------------------------------------

    /**
     * Fakta memori satu room, urut createdAt menaik (tertua dulu).
     * Bawaan hanya fakta AKTIF (belum di-retract); dengan
     * [includeRetracted] = true, fakta yang di-retract ikut tampil
     * (tombstone tetap tersimpan — lihat [RoomMemory]).
     */
    @Synchronized
    fun listMemories(
        roomId: String,
        includeRetracted: Boolean = false,
    ): List<RoomMemory.Fact> {
        val state = readAll()[roomId] ?: return emptyList()
        return state.memories
            .filter { includeRetracted || it.isActive }
            .sortedBy { it.createdAt }
    }

    /** Satu fakta by id, atau null bila tidak ada (termasuk yang di-retract). */
    @Synchronized
    fun getMemory(roomId: String, memoryId: String): RoomMemory.Fact? =
        readAll()[roomId]?.memories?.firstOrNull { it.id == memoryId }

    /** Audit log satu room, urut waktu menaik (tertua dulu). */
    @Synchronized
    fun listAudit(roomId: String): List<RoomMemory.AuditEntry> =
        (readAll()[roomId]?.audit ?: emptyList()).sortedBy { it.timestamp }

    /**
     * Cari tombstone: fakta yang DI-RETRACT di room ini dengan teks
     * yang sama persis (setelah [RoomMemory.normalizeText]) dan
     * kategori yang sama. Dipakai [RelayRoomManager.recordMemory]
     * untuk menolak pencatatan ulang pernyataan yang pernah ditarik
     * (ala Ingatan RETRACTION.md — pencocokan sengaja EKSAK, bukan
     * fuzzy, supaya koreksi nilai tetap bisa dicatat).
     */
    @Synchronized
    fun findRetracted(
        roomId: String,
        normalizedText: String,
        category: RoomMemory.MemoryCategory,
    ): RoomMemory.Fact? {
        val state = readAll()[roomId] ?: return null
        return state.memories.firstOrNull { fact ->
            fact.isRetracted &&
                fact.category == category &&
                RoomMemory.normalizeText(fact.text) == normalizedText
        }
    }

    // ------------------------------------------------------------------
    // Tulis (fakta + audit ditulis bersamaan, satu tulis atomik)
    // ------------------------------------------------------------------

    /**
     * Simpan fakta (upsert by id) + tambahkan SATU entri audit.
     * Return true bila berhasil ditulis. Dipakai record / retract /
     * pin-unpin — pemanggil yang membangun entri auditnya.
     */
    @Synchronized
    fun saveMemory(
        roomId: String,
        fact: RoomMemory.Fact,
        auditEntry: RoomMemory.AuditEntry,
    ): Boolean {
        val all = readAll().toMutableMap()
        val state = all[roomId] ?: RoomState()
        val memories = state.memories.toMutableList()
        val idx = memories.indexOfFirst { it.id == fact.id }
        if (idx >= 0) memories[idx] = fact else memories += fact
        all[roomId] = state.copy(
            memories = memories,
            audit = state.audit + auditEntry,
        )
        return writeAll(all)
    }

    /** Tambah satu entri audit tanpa mengubah fakta (mis. ganti leader). */
    @Synchronized
    fun appendAudit(roomId: String, auditEntry: RoomMemory.AuditEntry): Boolean {
        val all = readAll().toMutableMap()
        val state = all[roomId] ?: RoomState()
        all[roomId] = state.copy(audit = state.audit + auditEntry)
        return writeAll(all)
    }

    /** Hapus seluruh state memori + audit satu room (dipakai hapus room). */
    @Synchronized
    fun deleteRoomState(roomId: String): Boolean {
        val all = readAll()
        if (!all.containsKey(roomId)) return false
        return writeAll(all - roomId)
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    /**
     * Baca semua state. File tidak ada / kosong / rusak = map kosong
     * (jangan crash, jangan lempar). Entri room yang tidak bisa
     * di-parse dilewati — satu room rusak tidak menghapus room lain.
     */
    private fun readAll(): Map<String, RoomState> {
        val raw = AtomicJsonStore.read(storeFile) ?: return emptyMap()
        if (raw.isBlank()) return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val out = mutableMapOf<String, RoomState>()
            obj.keys().forEach { roomId ->
                obj.optJSONObject(roomId)?.let { RoomState.fromJson(it) }
                    ?.let { out[roomId] = it }
            }
            out
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun writeAll(states: Map<String, RoomState>): Boolean {
        val obj = JSONObject()
        states.forEach { (roomId, state) -> obj.put(roomId, state.toJson()) }
        return AtomicJsonStore.writeAtomic(storeFile, obj.toString())
    }
}
