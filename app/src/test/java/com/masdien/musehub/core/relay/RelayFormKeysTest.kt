package com.masdien.musehub.core.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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
 * adalah namespace key-nya. Perbaikan: key dibedakan per seksi
 * ([RelayRoom.memberItemKey] vs [RelayRoom.leaderItemKey]).
 *
 * Test ini mengunci invarian itu: untuk slotId apa pun, key anggota
 * dan key leader tidak pernah sama, dan gabungan key form tidak
 * pernah mengandung duplikat — termasuk skenario persis crash
 * (akun pertama, acc_dhy, dicentang lalu daftar di-scroll).
 */
class RelayFormKeysTest {

    @Test
    fun member_dan_leader_key_berbeda_untuk_slotId_yang_sama() {
        for (slotId in listOf("acc_dhy", "acc_elio", "acc_myon", "acc_04")) {
            assertNotEquals(
                "member dan leader key harus beda untuk $slotId",
                RelayRoom.memberItemKey(slotId),
                RelayRoom.leaderItemKey(slotId),
            )
        }
    }

    @Test
    fun key_berawalan_seksi_dan_stabil() {
        assertEquals("member:acc_dhy", RelayRoom.memberItemKey("acc_dhy"))
        assertEquals("leader:acc_dhy", RelayRoom.leaderItemKey("acc_dhy"))
    }

    @Test
    fun skenario_crash_v1_0_10_akun_pertama_dicentang_tanpa_key_ganda() {
        // Eligible: 3 akun seperti di HP user; selected: acc_dhy —
        // akun pertama yang diketuk user sebelum crash 06:10:25.
        val eligible = listOf("acc_dhy", "acc_elio", "acc_myon")
        val selected = setOf("acc_dhy")
        val keys = eligible.map { RelayRoom.memberItemKey(it) } +
            eligible.filter { it in selected }.map { RelayRoom.leaderItemKey(it) }
        assertEquals(
            "gabungan key daftar anggota + pemilih leader tidak boleh ganda",
            keys.size,
            keys.toSet().size,
        )
        assertTrue(keys.contains("member:acc_dhy"))
        assertTrue(keys.contains("leader:acc_dhy"))
    }

    @Test
    fun semua_akun_dicentang_tanpa_key_ganda() {
        // Kasus terburuk: semua eligible terpilih — tiap slotId muncul
        // di kedua seksi sekaligus.
        val eligible = listOf("acc_dhy", "acc_elio", "acc_myon")
        val selected = eligible.toSet()
        val keys = eligible.map { RelayRoom.memberItemKey(it) } +
            eligible.filter { it in selected }.map { RelayRoom.leaderItemKey(it) }
        assertEquals(keys.size, keys.toSet().size)
    }
}
