package com.masdien.musehub.core

import com.masdien.musehub.ui.chat.ChatAcc04Activity
import com.masdien.musehub.ui.chat.ChatAcc05Activity
import com.masdien.musehub.ui.chat.ChatAcc06Activity
import com.masdien.musehub.ui.chat.ChatAcc07Activity
import com.masdien.musehub.ui.chat.ChatAcc08Activity
import com.masdien.musehub.ui.chat.ChatAcc09Activity
import com.masdien.musehub.ui.chat.ChatAcc10Activity
import com.masdien.musehub.ui.chat.ChatDhyActivity
import com.masdien.musehub.ui.chat.ChatElioActivity
import com.masdien.musehub.ui.chat.ChatMyonActivity

/**
 * Daftar slot akun tetap — 10 slot, sesuai audit §4.3.
 *
 * - 3 slot pertama memakai suffix lama (`acc_dhy` / `acc_elio` /
 *   `acc_myon`) supaya sesi yang sudah login di versi lama tidak hilang.
 * - Slot proses 0..9 = indeks di [slots]. Proses Android hanya bisa
 *   dideklarasikan di Manifest — slot tidak bisa dibuat sambil jalan.
 *   Kalau butuh > 10 akun: tambah slot di sini + activity di manifest
 *   + satu subclass di ChatActivity.kt.
 * - WAJIB beda class activity per slot (bukan activity-alias):
 *   `FLAG_ACTIVITY_REORDER_TO_FRONT` mencocokkan activity lewat class
 *   target — kalau semua akun berbagi satu class, tap akun lain malah
 *   memajukan instance akun yang sudah kebuka duluan (bug 1 Des).
 */
object AccountRegistry {

    data class Slot(
        val id: String,
        val defaultName: String,
        val activity: Class<out com.masdien.musehub.ui.chat.ChatActivity>,
    ) {
        /** Nama proses Android untuk slot ini, mis. ":acc_dhy". */
        val processName: String get() = ":$id"
    }

    val slots = listOf(
        Slot("acc_dhy", "Dhy", ChatDhyActivity::class.java),
        Slot("acc_elio", "Elio", ChatElioActivity::class.java),
        Slot("acc_myon", "Myon", ChatMyonActivity::class.java),
        Slot("acc_04", "Akun 4", ChatAcc04Activity::class.java),
        Slot("acc_05", "Akun 5", ChatAcc05Activity::class.java),
        Slot("acc_06", "Akun 6", ChatAcc06Activity::class.java),
        Slot("acc_07", "Akun 7", ChatAcc07Activity::class.java),
        Slot("acc_08", "Akun 8", ChatAcc08Activity::class.java),
        Slot("acc_09", "Akun 9", ChatAcc09Activity::class.java),
        Slot("acc_10", "Akun 10", ChatAcc10Activity::class.java),
    )

    fun slotById(id: String): Slot? = slots.firstOrNull { it.id == id }

    /**
     * Label kursi netral satu slot — "Slot N" (1-based, nomor urut
     * kursi di [slots]).
     *
     * R4 (kesimpulan verifikasi 6 Des 00:43 WIB): suffix slot
     * mentah (acc_dhy / acc_elio / acc_myon) adalah label lama dari
     * versi dulu supaya sesi lama tidak hilang — BUKAN identitas
     * penghuni kursi. Kursi TETAP, penghuninya bergeser sesuai
     * urutan tambah akun (Myong→acc_dhy, Dhy→acc_elio,
     * Elio→acc_myon adalah DESAIN, bukan bug). Karena itu suffix
     * mentah TIDAK PERNAH tampil sebagai identitas di layar —
     * pakai label netral ini bila kursi perlu disebut, dan nama
     * tampil live (detectedName) sebagai identitas. Slot tak
     * dikenal → id mentahnya (jangan "Slot ?" — pemanggil butuh
     * jejak untuk debug).
     *
     * Catatan: [com.masdien.musehub.ui.relay.RoomDisplay] punya
     * label "Slot N" sendiri yang relatif terhadap urutan anggota
     * room (bukan registry) — keduanya sengaja beda ranah.
     */
    fun slotLabel(slotId: String): String {
        val idx = slots.indexOfFirst { it.id == slotId }
        return if (idx >= 0) "Slot ${idx + 1}" else slotId
    }

    /**
     * Cari slot untuk sebuah id akun. Menerima id slot langsung
     * (`"acc_dhy"`), id pendek (`"dhy"` → `"acc_dhy"`), atau nama
     * default (`"Dhy"`). Return null bila tidak ada yang cocok.
     */
    fun slotForAccount(accountId: String): Slot? {
        slotById(accountId)?.let { return it }
        slotById("acc_$accountId")?.let { return it }
        return slots.firstOrNull { it.defaultName.equals(accountId, ignoreCase = true) }
    }
}
