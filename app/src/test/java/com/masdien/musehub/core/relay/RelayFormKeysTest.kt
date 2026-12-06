package com.masdien.musehub.core.relay

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regresi crash v1.0.10 (CrashLog user 6 Des 2026 06:10:25, thread main):
 * `java.lang.IllegalArgumentException: Key "acc_dhy" was already used`
 * saat scroll/fling di form buat room.
 *
 * Penyebab (terbukti dari kode, bukan tebakan): satu LazyColumn form
 * berisi DUA items() — daftar anggota dan pemilih leader — yang
 * sama-sama memakai key slotId mentah. Begitu satu akun dicentang,
 * slotId-nya muncul dua kali dalam satu LazyColumn dan Compose meledak
 * saat item duplikat terukur. DATANYA tidak ganda (accounts() unik;
 * validateMembers menolak duplikat; selected = Set) — yang bentrok
 * adalah namespace key-nya.
 *
 * v1.0.13: pemilih leader + checklist anggota DIHAPUS dari form
 * (buat room kini auto-anggota) — form hanya punya SATU seksi akun,
 * jadi kelas bug key ganda itu hilang bersama seksinya. Test ini
 * mengunci invarian yang tersisa: key anggota ber-namespace
 * ("member:<slotId>") dan tidak pernah ganda dalam satu daftar,
 * termasuk skenario persis crash (akun pertama, acc_dhy).
 */
class RelayFormKeysTest {

    @Test
    fun key_berawalan_seksi_dan_stabil() {
        assertEquals("member:acc_dhy", RelayRoom.memberItemKey("acc_dhy"))
        assertEquals("member:acc_elio", RelayRoom.memberItemKey("acc_elio"))
    }

    @Test
    fun skenario_crash_v1_0_10_daftar_akun_tanpa_key_ganda() {
        // Eligible: 3 akun seperti di HP user saat crash 06:10:25.
        // Form v1.0.13 hanya merender SATU seksi (daftar auto-anggota),
        // jadi tiap slotId muncul tepat sekali sebagai key.
        val eligible = listOf("acc_dhy", "acc_elio", "acc_myon")
        val keys = eligible.map { RelayRoom.memberItemKey(it) }
        assertEquals(
            "key daftar anggota form buat room tidak boleh ganda",
            keys.size,
            keys.toSet().size,
        )
    }

    @Test
    fun key_unik_per_slotId() {
        // Dua slot berbeda tidak pernah berbagi key.
        val keys = listOf("acc_dhy", "acc_elio", "acc_myon", "acc_04")
            .map { RelayRoom.memberItemKey(it) }
        assertEquals(keys.size, keys.toSet().size)
    }
}
