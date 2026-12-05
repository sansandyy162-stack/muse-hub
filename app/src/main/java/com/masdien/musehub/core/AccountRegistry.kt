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
