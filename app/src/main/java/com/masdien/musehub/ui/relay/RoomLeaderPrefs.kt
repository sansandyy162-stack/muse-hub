package com.masdien.musehub.ui.relay

import android.content.Context

/**
 * Pilihan leader room — PENYIMPANAN LOKAL SEMENTARA di lapisan UI (R3).
 *
 * Konteks: keputusan user 6 Des 2026 00:25 WIB — tiap room punya akun
 * LEADER (peran per-room, bisa akun mana saja, bisa diganti kapan saja
 * tanpa kehilangan memori) dan memori room disimpan di aplikasi
 * (source of truth), bukan di chat akun mana pun. Domain API-nya
 * (`createRoom` dengan leaderSlotId + `setLeader`/`changeLeader` +
 * store memori) sedang dibangun paralel oleh worker memori di
 * `core/relay/` (dokumen `docs/relay-room-memory.md`) dan BELUM
 * mendarat saat R3 ini ditulis (dicek 6 Des 00:27 WIB: tidak ada
 * `docs/relay-room-memory.md`, tidak ada kata "leader" di
 * `core/relay/`).
 *
 * Sementara API itu belum ada, picker leader UI menyimpan pilihan di
 * SharedPreferences ini (per roomId) supaya fitur sudah bisa dipakai
 * ujung-ke-ujung. Begitu API memori tersedia, wiring diganti:
 * leader dikirim ke `createRoom(leaderSlotId = …)`, ganti leader
 * memanggil `setLeader`/`changeLeader`, dan class ini DIHAPUS —
 * jangan jadikan prefs ini sumber kebenaran jangka panjang.
 *
 * TIDAK menyentuh file di `core/relay/` (wilayah worker memori).
 */
object RoomLeaderPrefs {
    private const val PREFS_NAME = "relay_room_leader"

    /** SlotId leader pilihan user untuk room ini, atau null bila belum dipilih. */
    fun getLeaderSlotId(context: Context, roomId: String): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(roomId, null)

    /** Simpan pilihan leader untuk room ini (dipanggil saat buat room + ganti leader). */
    fun setLeaderSlotId(context: Context, roomId: String, slotId: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(roomId, slotId).apply()
    }
}
