package com.masdien.musehub.core.relay

import android.content.Context

/**
 * Hapus room grup (v1.0.14, 6 Des 2026) — SATU-SATUNYA jalan hapus
 * room yang lengkap. Dipanggil HANYA dari UI atas perintah user
 * (dialog konfirmasi dulu) — TIDAK ADA hapus otomatis di mana pun.
 *
 * Urutan hapus (sengaja begini):
 * 1. **Hentikan round dulu** ([stopRound]) bila ada round yang
 *    sedang berjalan di room ini — giliran yang sudah streaming
 *    diselesaikan dulu oleh engine (klien native tidak menyediakan
 *    pembatalan streaming), giliran yang belum sempat dimulai tidak
 *    jadi jalan. Engine sendiri SUDAH toleran terhadap room yang
 *    hilang di tengah round ([RelayEngine.startRound] → outcome
 *    ROOM_NOT_FOUND, `appendMessage` null = jangan crash), jadi
 *    tidak ada balapan tulis ke room yang sudah dihapus.
 * 2. **Bersihkan state live** ([LiveTurnStateHolder.clear]) supaya
 *    kartu streaming room ini tidak tertinggal di UI.
 * 3. **Hapus entri memori room itu** dari file bersama
 *    `relay/memories.json` ([RoomMemoryStore.deleteRoomState]) —
 *    file ditulis ulang TANPA entri room ini saja; entri room lain
 *    tidak disentuh. Sejak v1.0.13 memori tidak lagi ditulis, tapi
 *    file lama dari v1.0.9–v1.0.12 masih bisa ada di disk — di sinilah
 *    ia dibersihkan.
 * 4. **Hapus room dari store** (`relay/rooms.json`, beserta
 *    transkrip yang tersimpan di dalam JSON room itu).
 *
 * Tidak ada file per-room lain: transkrip hidup di dalam
 * `rooms.json`, memori hidup di `memories.json` bersama.
 *
 * Return true bila room ada dan terhapus dari store (langkah 1–3
 * best-effort: stop round tidak ada = bukan kegagalan, tidak ada
 * entri memori = bukan kegagalan).
 *
 * Konstruktor memakai dependensi langsung supaya bisa di-unit-test
 * di JVM tanpa Context Android; [forContext] adalah jalan masuk
 * produksi.
 */
class RelayRoomDeletion(
    private val store: RoomStore,
    private val memoryStore: RoomMemoryStore? = null,
    /** Hentikan round di room itu; return true bila ada round berjalan. */
    private val stopRound: (String) -> Boolean = { false },
) {

    companion object {
        /** Jalan masuk produksi (store + memori + stop via service). */
        fun forContext(context: Context): RelayRoomDeletion {
            val appContext = context.applicationContext
            return RelayRoomDeletion(
                store = RoomStore.forContext(appContext),
                memoryStore = RoomMemoryStore.forContext(appContext),
                stopRound = { roomId ->
                    // Intent ke service (async): flag stop di engine
                    // diset saat service memproses intent — giliran
                    // yang sedang streaming tetap diselesaikan dulu,
                    // dan engine toleran bila room sudah hilang.
                    RelayService.stopRound(appContext, roomId)
                    true
                },
            )
        }
    }

    fun deleteRoom(roomId: String): Boolean {
        stopRound(roomId)
        LiveTurnStateHolder.clear(roomId)
        memoryStore?.deleteRoomState(roomId)
        return store.deleteRoom(roomId)
    }
}
