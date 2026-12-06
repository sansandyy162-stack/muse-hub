package com.masdien.musehub.core.relay

import android.content.Context
import com.masdien.musehub.core.store.AtomicJsonStore
import org.json.JSONArray
import java.io.File

/**
 * Store room relay (R1 — v1.0.9).
 *
 * Pola yang sama seperti store yang sudah ada ([AtomicJsonStore] +
 * `DashboardStore`): satu file JSON di filesDir aplikasi, tulis atomik
 * (tmp + rename), baca toleran terhadap file rusak — file rusak /
 * tidak bisa di-parse = daftar kosong, JANGAN crash.
 *
 * Konstruktor utama memakai [File] langsung supaya bisa di-unit-test
 * di JVM tanpa Context Android; [forContext] adalah jalan masuk
 * produksi (file `filesDir/relay/rooms.json`, terlihat semua proses
 * aplikasi — UID sama — seperti store dashboard).
 *
 * Semua operasi disinkronkan (satu instance dipakai dari proses
 * dashboard; R2/R3 memanggil dari thread UI / worker bergantian).
 * Tulis baca-modifikasi-tulis dalam satu kunci `synchronized` supaya
 * dua pemanggil tidak saling menimpa (lost-update).
 */
class RoomStore(private val storeFile: File) {

    companion object {
        const val DIR = "relay"
        const val FILE_NAME = "rooms.json"

        /** Store produksi: `filesDir/relay/rooms.json`. */
        fun forContext(context: Context): RoomStore =
            RoomStore(AtomicJsonStore.file(context, DIR, FILE_NAME))
    }

    // ------------------------------------------------------------------
    // Baca
    // ------------------------------------------------------------------

    /** Semua room, urut createdAt menaik (room tertua dulu). */
    @Synchronized
    fun listRooms(): List<RelayRoom.Room> = readAll()

    /** Satu room by id, atau null bila tidak ada. */
    @Synchronized
    fun getRoom(roomId: String): RelayRoom.Room? =
        readAll().firstOrNull { it.id == roomId }

    // ------------------------------------------------------------------
    // Tulis
    // ------------------------------------------------------------------

    /**
     * Simpan room (upsert by id). Return true bila berhasil ditulis.
     * `updatedAt` TIDAK diubah di sini — pemanggil yang mengatur
     * stempel waktu (lihat [RelayRoomManager]).
     */
    @Synchronized
    fun saveRoom(room: RelayRoom.Room): Boolean {
        val all = readAll().toMutableList()
        val idx = all.indexOfFirst { it.id == room.id }
        if (idx >= 0) all[idx] = room else all += room
        return writeAll(all)
    }

    /** Hapus room by id. Return true bila room ada dan terhapus. */
    @Synchronized
    fun deleteRoom(roomId: String): Boolean {
        val all = readAll()
        if (all.none { it.id == roomId }) return false
        return writeAll(all.filter { it.id != roomId })
    }

    /**
     * Tambah satu entri ke transkrip room. Return room terbaru, atau
     * null bila room tidak ada / tulis gagal. `updatedAt` ikut naik.
     */
    @Synchronized
    fun addTranscriptEntry(
        roomId: String,
        entry: RelayRoom.TranscriptEntry,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? {
        val room = readAll().firstOrNull { it.id == roomId } ?: return null
        val updated = room.copy(
            transcript = room.transcript + entry,
            updatedAt = now,
        )
        return if (saveRoomInternal(updated)) updated else null
    }

    /**
     * Tandai slot anggota dengan penanda lokal "local:<roomId>".
     * Dipakai saat room dibuat: tiap anggota langsung punya penanda
     * lokal (realitas room = transkrip lokal + konteks-di-prompt, R2).
     * Return room terbaru, atau null bila room tidak ada / slot bukan
     * anggota / tulis gagal.
     */
    @Synchronized
    fun markLocal(
        roomId: String,
        slotId: String,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? =
        setThread(roomId, slotId, RelayRoom.localMarker(roomId), now = now)

    /**
     * Isi/ubah penanda thread room untuk satu akun anggota.
     *
     * Nilai yang DITERIMA hanya dua macam (temuan R2):
     * - penanda lokal "local:<roomId>" untuk room ini;
     * - URL thread WebView (http/https) — HANYA bila terbukti pesan
     *   native mendarat di chat WebView itu (belum terbukti saat R1).
     * Nilai lain DITOLAK (return null) — terutama UUID telanjang /
     * node_id: itu ID pesan, bukan ID chat, jangan pernah disimpan
     * sebagai identitas thread.
     *
     * Aturan timpa: nilai sama = no-op (return room); penanda lokal
     * boleh naik tingkat ke threadUrl yang terbukti; threadUrl yang
     * sudah ada tidak boleh diganti nilai lain; penanda lokal room
     * lain tidak boleh masuk.
     */
    @Synchronized
    fun setThread(
        roomId: String,
        slotId: String,
        thread: String,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? {
        if (thread.isBlank()) return null
        val isLocal = RelayRoom.isLocalMarker(thread)
        val isUrl = RelayRoom.isThreadUrl(thread)
        if (!isLocal && !isUrl) return null // UUID telanjang / node_id / lainnya: tolak.
        if (isLocal && thread != RelayRoom.localMarker(roomId)) return null
        val room = readAll().firstOrNull { it.id == roomId } ?: return null
        if (room.members.none { it.slotId == slotId }) return null
        val existing = room.threadsBySlot[slotId]
        if (existing == thread) return room
        if (existing != null && RelayRoom.isThreadUrl(existing)) return null
        val updated = room.copy(
            threadsBySlot = room.threadsBySlot + (slotId to thread),
            updatedAt = now,
        )
        return if (saveRoomInternal(updated)) updated else null
    }

    /** Ubah status ronde room. Return room terbaru, atau null bila gagal. */
    @Synchronized
    fun setRoundStatus(
        roomId: String,
        status: RelayRoom.RoundStatus,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? {
        val room = readAll().firstOrNull { it.id == roomId } ?: return null
        if (room.roundStatus == status) return room
        val updated = room.copy(roundStatus = status, updatedAt = now)
        return if (saveRoomInternal(updated)) updated else null
    }

    // ------------------------------------------------------------------
    // Antrean pesan (v1.0.19) — SATU baca-modifikasi-tulis per operasi,
    // di bawah kunci yang sama dengan operasi lain di store ini.
    // ------------------------------------------------------------------

    /**
     * Tambah satu entri transkrip DAN satu pesan antrean sekaligus,
     * dalam SATU tulis (dipakai [RelayRoomManager.sendAdminMessage]):
     * pesan admin langsung tampil di transkrip dan langsung masuk
     * antrean — tidak ada jendela di tengah jalan di mana pesan
     * sudah tampil tapi belum terantre (atau sebaliknya).
     * Return room terbaru, atau null bila room tidak ada / tulis gagal.
     */
    @Synchronized
    fun appendAndEnqueue(
        roomId: String,
        entry: RelayRoom.TranscriptEntry,
        pending: RelayRoom.PendingMessage,
        now: Long = System.currentTimeMillis(),
    ): RelayRoom.Room? {
        val room = readAll().firstOrNull { it.id == roomId } ?: return null
        val updated = room.copy(
            transcript = room.transcript + entry,
            pendingMessages = room.pendingMessages + pending,
            updatedAt = now,
        )
        return if (saveRoomInternal(updated)) updated else null
    }

    /**
     * Ambil + HAPUS pesan antrean TERTUA di SEMUA room (FIFO global:
     * [RelayRoom.PendingMessage.queuedAt] terkecil dulu; seri =
     * room yang dibuat lebih dulu). Dipakai penguras antrean
     * ([MessageQueueDrainer]) — satu pesan diambil sekali saja,
     * tidak bisa dijawab dua kali. Return pasangan (roomId, pesan),
     * atau null bila tidak ada antrean di mana pun.
     */
    @Synchronized
    fun takeOldestPending(): Pair<String, RelayRoom.PendingMessage>? {
        val all = readAll()
        var bestRoom: RelayRoom.Room? = null
        var best: RelayRoom.PendingMessage? = null
        for (room in all) {
            val head = room.pendingMessages.firstOrNull() ?: continue
            if (best == null ||
                head.queuedAt < best.queuedAt ||
                (head.queuedAt == best.queuedAt && room.createdAt < bestRoom!!.createdAt)
            ) {
                bestRoom = room
                best = head
            }
        }
        if (bestRoom == null || best == null) return null
        val updated = bestRoom.copy(
            pendingMessages = bestRoom.pendingMessages.drop(1),
            updatedAt = System.currentTimeMillis(),
        )
        return if (saveRoomInternal(updated)) bestRoom.id to best else null
    }

    /**
     * Kembalikan satu pesan antrean ke DEPAN antrean room-nya
     * (dipakai penguras bila round tidak jadi jalan karena round
     * lain ternyata sedang berjalan — pesan itu tetap yang pertama
     * dijawab berikutnya, bukan pindah ke belakang).
     * Return true bila room ada dan pesan dimasukkan kembali.
     */
    @Synchronized
    fun requeueFront(
        roomId: String,
        pending: RelayRoom.PendingMessage,
    ): Boolean {
        val room = readAll().firstOrNull { it.id == roomId } ?: return false
        if (room.pendingMessages.any { it.id == pending.id }) return true
        val updated = room.copy(
            pendingMessages = listOf(pending) + room.pendingMessages,
            updatedAt = System.currentTimeMillis(),
        )
        return saveRoomInternal(updated)
    }

    /** True bila room ini punya pesan antrean yang belum dijawab. */
    @Synchronized
    fun hasPending(roomId: String): Boolean =
        readAll().firstOrNull { it.id == roomId }
            ?.pendingMessages?.isNotEmpty() == true

    /** True bila ADA room mana pun yang punya pesan antrean. */
    @Synchronized
    fun hasAnyPending(): Boolean =
        readAll().any { it.pendingMessages.isNotEmpty() }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    /**
     * Baca semua room. File tidak ada / kosong / rusak = daftar kosong
     * (jangan crash, jangan lempar). Entri yang tidak bisa di-parse
     * dilewati satu per satu — satu room rusak tidak menghapus room lain.
     */
    private fun readAll(): List<RelayRoom.Room> {
        val raw = AtomicJsonStore.read(storeFile) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<RelayRoom.Room>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { RelayRoom.Room.fromJson(it) }?.let { out += it }
            }
            out.sortedBy { it.createdAt }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Tulis seluruh daftar secara atomik. Dipakai saveRoom/deleteRoom. */
    private fun saveRoomInternal(room: RelayRoom.Room): Boolean {
        val all = readAll().toMutableList()
        val idx = all.indexOfFirst { it.id == room.id }
        if (idx >= 0) all[idx] = room else all += room
        return writeAll(all)
    }

    private fun writeAll(rooms: List<RelayRoom.Room>): Boolean {
        val arr = JSONArray()
        rooms.forEach { arr.put(it.toJson()) }
        return AtomicJsonStore.writeAtomic(storeFile, arr.toString())
    }
}
