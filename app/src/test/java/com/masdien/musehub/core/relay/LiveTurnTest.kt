package com.masdien.musehub.core.relay

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresi tampilan streaming live (v1.0.12): kartu giliran yang sedang
 * berjalan harus muncul saat giliran mulai, teks parsial bertambah
 * live, dan berubah jadi entri final saat giliran selesai — tanpa
 * pernah duplikat dengan kartu transkrip.
 *
 * Holder ini global per proses, jadi tiap test memakai roomId unik
 * dan membersihkannya di @After supaya tidak saling mengotori.
 */
class LiveTurnTest {

    private val usedRooms = mutableListOf<String>()

    private fun roomId(tag: String): String {
        val id = "room-live-$tag"
        usedRooms += id
        return id
    }

    @After
    fun tearDown() {
        usedRooms.forEach { LiveTurnStateHolder.clear(it) }
    }

    // ------------------------------------------------------------------
    // Transisi state holder
    // ------------------------------------------------------------------

    @Test
    fun started_menampilkan_kartu_kosong_streaming() {
        val room = roomId("start")
        LiveTurnStateHolder.started(room, "acc_dhy", 1)
        val live = LiveTurnStateHolder.liveTurn.value
        assertEquals(room, live?.roomId)
        assertEquals("acc_dhy", live?.slotId)
        assertEquals(1, live?.turnNumber)
        assertEquals("", live?.text)
        assertEquals(LiveTurnState.STREAMING, live?.state)
    }

    @Test
    fun progress_memperbarui_teks_kumulatif() {
        val room = roomId("progress")
        LiveTurnStateHolder.started(room, "acc_dhy", 2)
        LiveTurnStateHolder.progress(room, "acc_dhy", "Halo")
        LiveTurnStateHolder.progress(room, "acc_dhy", "Halo tim, gue Dhy")
        val live = LiveTurnStateHolder.liveTurn.value
        assertEquals("Halo tim, gue Dhy", live?.text)
        assertEquals(LiveTurnState.STREAMING, live?.state)
    }

    @Test
    fun progress_room_atau_slot_lain_diabaikan() {
        val room = roomId("stale-progress")
        LiveTurnStateHolder.started(room, "acc_dhy", 1)
        // Callback terlambat dari giliran/room lain — jangan timpa.
        LiveTurnStateHolder.progress(room, "acc_elio", "basi")
        LiveTurnStateHolder.progress("room-lain", "acc_dhy", "basi")
        LiveTurnStateHolder.progress(room, "acc_dhy", "asli")
        assertEquals("asli", LiveTurnStateHolder.liveTurn.value?.text)
    }

    @Test
    fun progress_tanpa_started_diabaikan() {
        val room = roomId("no-start")
        LiveTurnStateHolder.progress(room, "acc_dhy", "basi")
        assertNull(LiveTurnStateHolder.liveTurn.value)
    }

    @Test
    fun finished_menandai_selesai_dan_mempertahankan_teks() {
        val room = roomId("finish")
        LiveTurnStateHolder.started(room, "acc_elio", 3)
        LiveTurnStateHolder.progress(room, "acc_elio", "Siap, brief diterima.")
        LiveTurnStateHolder.finished(room, "acc_elio")
        val live = LiveTurnStateHolder.liveTurn.value
        assertEquals(LiveTurnState.FINISHED, live?.state)
        assertEquals("Siap, brief diterima.", live?.text)
    }

    @Test
    fun finished_tanpa_started_diabaikan() {
        val room = roomId("no-finish")
        LiveTurnStateHolder.finished(room, "acc_dhy")
        assertNull(LiveTurnStateHolder.liveTurn.value)
    }

    @Test
    fun started_baru_menggantikan_giliran_sebelumnya() {
        val room = roomId("replace")
        LiveTurnStateHolder.started(room, "acc_dhy", 1)
        LiveTurnStateHolder.progress(room, "acc_dhy", "lama")
        LiveTurnStateHolder.started(room, "acc_elio", 2)
        val live = LiveTurnStateHolder.liveTurn.value
        assertEquals("acc_elio", live?.slotId)
        assertEquals(2, live?.turnNumber)
        assertEquals("", live?.text)
        assertEquals(LiveTurnState.STREAMING, live?.state)
    }

    @Test
    fun clear_hanya_menghapus_room_yang_diminta() {
        val roomA = roomId("clear-a")
        val roomB = roomId("clear-b")
        LiveTurnStateHolder.started(roomA, "acc_dhy", 1)
        LiveTurnStateHolder.clear(roomB)
        assertEquals(roomA, LiveTurnStateHolder.liveTurn.value?.roomId)
        LiveTurnStateHolder.clear(roomA)
        assertNull(LiveTurnStateHolder.liveTurn.value)
    }

    // ------------------------------------------------------------------
    // Deteksi entri final sudah masuk transkrip (isTurnResolved)
    // ------------------------------------------------------------------

    private fun turn(startedAtMs: Long = 1_000L) = LiveTurn(
        roomId = "room-resolve",
        slotId = "acc_dhy",
        turnNumber = 1,
        text = "Halo",
        state = LiveTurnState.STREAMING,
        startedAtMs = startedAtMs,
        updatedAtMs = startedAtMs,
    )

    private fun entry(
        sender: String,
        text: String,
        timestamp: Long,
    ) = RelayRoom.TranscriptEntry(
        id = "e-$sender-$timestamp",
        sender = sender,
        text = text,
        timestamp = timestamp,
    )

    @Test
    fun resolve_balasan_anggota_setelah_mulai() {
        val entries = listOf(
            entry("acc_dhy", "Halo tim", 2_000L),
        )
        assertTrue(LiveTurnStateHolder.isTurnResolved(turn(), entries))
    }

    @Test
    fun resolve_pesan_lama_sebelum_mulai_tidak_terhitung() {
        val entries = listOf(
            entry("acc_dhy", "pesan ronde lalu", 500L),
        )
        assertFalse(LiveTurnStateHolder.isTurnResolved(turn(), entries))
    }

    @Test
    fun resolve_pesan_admin_pembuka_yang_sama_milidetik_tidak_terhitung() {
        // Pesan admin pembuka round dicatat tepat sebelum giliran
        // pertama — timestamp bisa sama persis dengan startedAtMs.
        // Perbandingan ketat (>) mencegah kartu hilang seketika.
        val entries = listOf(
            entry(RelayRoom.SENDER_ADMIN, "halo tim", 1_000L),
        )
        assertFalse(LiveTurnStateHolder.isTurnResolved(turn(), entries))
    }

    @Test
    fun resolve_catatan_sistem_gagal_setelah_mulai() {
        val entries = listOf(
            entry(RelayRoom.SENDER_ADMIN, "[Sistem] Giliran Dhy gagal: timeout.", 3_000L),
        )
        assertTrue(LiveTurnStateHolder.isTurnResolved(turn(), entries))
    }

    @Test
    fun resolve_catatan_sistem_izin_ditolak_setelah_mulai() {
        val entries = listOf(
            entry(
                RelayRoom.SENDER_ADMIN,
                "[Sistem] Dhy meminta izin (buka file) — ditolak otomatis.",
                3_000L,
            ),
        )
        assertTrue(LiveTurnStateHolder.isTurnResolved(turn(), entries))
    }

    @Test
    fun resolve_ganti_leader_bukan_hasil_giliran() {
        // Ganti leader di tengah giliran tidak boleh menyembunyikan
        // kartu live — giliran itu masih berjalan.
        val entries = listOf(
            entry(
                RelayRoom.SENDER_ADMIN,
                "[Sistem] Leader room diganti ke Elio. Memori room tetap tersimpan.",
                3_000L,
            ),
        )
        assertFalse(LiveTurnStateHolder.isTurnResolved(turn(), entries))
    }

    // ------------------------------------------------------------------
    // Kartu FINISHED yang basi
    // ------------------------------------------------------------------

    @Test
    fun stale_finished_lama_disembunyikan() {
        val finished = turn().copy(
            state = LiveTurnState.FINISHED,
            updatedAtMs = 1_000L,
        )
        assertTrue(
            LiveTurnStateHolder.isStaleFinished(
                finished, nowMs = 1_000L + LiveTurnStateHolder.FINISHED_STALE_MS + 1,
            ),
        )
    }

    @Test
    fun stale_finished_baru_tidak_disembunyikan() {
        val finished = turn().copy(
            state = LiveTurnState.FINISHED,
            updatedAtMs = 5_000L,
        )
        assertFalse(LiveTurnStateHolder.isStaleFinished(finished, nowMs = 5_001L))
    }

    @Test
    fun stale_streaming_lama_tidak_disembunyikan() {
        // Giliran STREAMING yang lama (model lambat) bukan basi —
        // hanya FINISHED yang bisa basi.
        val streaming = turn().copy(updatedAtMs = 1_000L)
        assertFalse(
            LiveTurnStateHolder.isStaleFinished(
                streaming, nowMs = 1_000L + LiveTurnStateHolder.FINISHED_STALE_MS + 60_000L,
            ),
        )
    }
}
