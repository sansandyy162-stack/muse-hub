package com.masdien.musehub.core.relay

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresi tampilan streaming live (v1.0.12, multi-slot sejak v1.0.13):
 * kartu giliran yang sedang berjalan harus muncul saat giliran mulai,
 * teks parsial bertambah live, dan berubah jadi entri final saat
 * giliran selesai — tanpa pernah duplikat dengan kartu transkrip.
 *
 * v1.0.13: satu round paralel = BEBERAPA giliran streaming bersamaan
 * (satu per slot anggota) — holder menampung semuanya sekaligus,
 * dan progres satu slot tidak boleh menimpa slot lain.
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

    private fun live(room: String, slotId: String): LiveTurn? =
        LiveTurnStateHolder.liveTurnsFor(room).firstOrNull { it.slotId == slotId }

    // ------------------------------------------------------------------
    // Transisi state holder (satu slot)
    // ------------------------------------------------------------------

    @Test
    fun started_menampilkan_kartu_kosong_streaming() {
        val room = roomId("start")
        LiveTurnStateHolder.started(room, "acc_dhy", 1)
        val turn = live(room, "acc_dhy")
        assertEquals(room, turn?.roomId)
        assertEquals("acc_dhy", turn?.slotId)
        assertEquals(1, turn?.turnNumber)
        assertEquals("", turn?.text)
        assertEquals(LiveTurnState.STREAMING, turn?.state)
    }

    @Test
    fun progress_memperbarui_teks_kumulatif() {
        val room = roomId("progress")
        LiveTurnStateHolder.started(room, "acc_dhy", 2)
        LiveTurnStateHolder.progress(room, "acc_dhy", "Halo")
        LiveTurnStateHolder.progress(room, "acc_dhy", "Halo tim, gue Dhy")
        val turn = live(room, "acc_dhy")
        assertEquals("Halo tim, gue Dhy", turn?.text)
        assertEquals(LiveTurnState.STREAMING, turn?.state)
    }

    @Test
    fun progress_room_atau_slot_lain_diabaikan() {
        val room = roomId("stale-progress")
        LiveTurnStateHolder.started(room, "acc_dhy", 1)
        // Callback terlambat dari giliran/room lain — jangan timpa.
        LiveTurnStateHolder.progress(room, "acc_elio", "basi")
        LiveTurnStateHolder.progress("room-lain", "acc_dhy", "basi")
        LiveTurnStateHolder.progress(room, "acc_dhy", "asli")
        assertEquals("asli", live(room, "acc_dhy")?.text)
    }

    @Test
    fun progress_tanpa_started_diabaikan() {
        val room = roomId("no-start")
        LiveTurnStateHolder.progress(room, "acc_dhy", "basi")
        assertTrue(LiveTurnStateHolder.liveTurnsFor(room).isEmpty())
    }

    @Test
    fun finished_menandai_selesai_dan_mempertahankan_teks() {
        val room = roomId("finish")
        LiveTurnStateHolder.started(room, "acc_elio", 3)
        LiveTurnStateHolder.progress(room, "acc_elio", "Siap, brief diterima.")
        LiveTurnStateHolder.finished(room, "acc_elio")
        val turn = live(room, "acc_elio")
        assertEquals(LiveTurnState.FINISHED, turn?.state)
        assertEquals("Siap, brief diterima.", turn?.text)
    }

    @Test
    fun finished_tanpa_started_diabaikan() {
        val room = roomId("no-finish")
        LiveTurnStateHolder.finished(room, "acc_dhy")
        assertTrue(LiveTurnStateHolder.liveTurnsFor(room).isEmpty())
    }

    @Test
    fun started_baru_slot_yang_sama_menggantikan_giliran_sebelumnya() {
        val room = roomId("replace")
        LiveTurnStateHolder.started(room, "acc_dhy", 1)
        LiveTurnStateHolder.progress(room, "acc_dhy", "lama")
        LiveTurnStateHolder.started(room, "acc_dhy", 2)
        val turn = live(room, "acc_dhy")
        assertEquals(2, turn?.turnNumber)
        assertEquals("", turn?.text)
        assertEquals(LiveTurnState.STREAMING, turn?.state)
    }

    @Test
    fun clear_hanya_menghapus_room_yang_diminta() {
        val roomA = roomId("clear-a")
        val roomB = roomId("clear-b")
        LiveTurnStateHolder.started(roomA, "acc_dhy", 1)
        LiveTurnStateHolder.clear(roomB)
        assertEquals(roomA, live(roomA, "acc_dhy")?.roomId)
        LiveTurnStateHolder.clear(roomA)
        assertTrue(LiveTurnStateHolder.liveTurnsFor(roomA).isEmpty())
    }

    // ------------------------------------------------------------------
    // Multi-slot: beberapa giliran paralel dalam satu room (v1.0.13)
    // ------------------------------------------------------------------

    @Test
    fun multiSlot_tiga_giliran_paralel_hidup_bersamaan() {
        val room = roomId("multi")
        LiveTurnStateHolder.started(room, "acc_dhy", 1)
        LiveTurnStateHolder.started(room, "acc_elio", 2)
        LiveTurnStateHolder.started(room, "acc_myon", 3)

        val turns = LiveTurnStateHolder.liveTurnsFor(room)
        assertEquals(3, turns.size)
        assertEquals(
            listOf("acc_dhy", "acc_elio", "acc_myon"),
            turns.map { it.slotId },
        )
        // Urut waktu mulai menaik (yang mulai dulu tampil dulu).
        assertTrue(turns.zipWithNext().all { (a, b) -> a.startedAtMs <= b.startedAtMs })
    }

    @Test
    fun multiSlot_progress_satu_slot_tidak_menimpa_slot_lain() {
        val room = roomId("multi-progress")
        LiveTurnStateHolder.started(room, "acc_dhy", 1)
        LiveTurnStateHolder.started(room, "acc_elio", 2)
        LiveTurnStateHolder.progress(room, "acc_dhy", "Dhy ngetik")
        LiveTurnStateHolder.progress(room, "acc_elio", "Elio ngetik")

        assertEquals("Dhy ngetik", live(room, "acc_dhy")?.text)
        assertEquals("Elio ngetik", live(room, "acc_elio")?.text)
        // Progres lanjutan satu slot tetap tidak menyentuh yang lain.
        LiveTurnStateHolder.progress(room, "acc_dhy", "Dhy ngetik panjang")
        assertEquals("Dhy ngetik panjang", live(room, "acc_dhy")?.text)
        assertEquals("Elio ngetik", live(room, "acc_elio")?.text)
    }

    @Test
    fun multiSlot_finished_satu_slot_slot_lain_tetap_streaming() {
        val room = roomId("multi-finish")
        LiveTurnStateHolder.started(room, "acc_dhy", 1)
        LiveTurnStateHolder.started(room, "acc_elio", 2)
        LiveTurnStateHolder.progress(room, "acc_dhy", "selesai nih")
        LiveTurnStateHolder.progress(room, "acc_elio", "masih ngetik")
        LiveTurnStateHolder.finished(room, "acc_dhy")

        assertEquals(LiveTurnState.FINISHED, live(room, "acc_dhy")?.state)
        assertEquals(LiveTurnState.STREAMING, live(room, "acc_elio")?.state)
        assertEquals("masih ngetik", live(room, "acc_elio")?.text)
    }

    @Test
    fun multiSlot_clear_room_menghapus_semua_slot_room_itu() {
        val room = roomId("multi-clear")
        LiveTurnStateHolder.started(room, "acc_dhy", 1)
        LiveTurnStateHolder.started(room, "acc_elio", 2)
        LiveTurnStateHolder.clear(room)
        assertTrue(LiveTurnStateHolder.liveTurnsFor(room).isEmpty())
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
    fun resolve_catatan_sistem_gagal_anggota_itu_setelah_mulai() {
        val entries = listOf(
            entry("acc_dhy", "Halo tim", 500L),
            entry(RelayRoom.SENDER_ADMIN, "[Sistem] Giliran Dhy gagal: timeout.", 3_000L),
        )
        assertTrue(
            LiveTurnStateHolder.isTurnResolved(turn(), entries, displayName = "Dhy"),
        )
    }

    @Test
    fun resolve_catatan_sistem_izin_ditolak_anggota_itu_setelah_mulai() {
        val entries = listOf(
            entry(
                RelayRoom.SENDER_ADMIN,
                "[Sistem] Dhy meminta izin (buka file) — ditolak otomatis.",
                3_000L,
            ),
        )
        assertTrue(
            LiveTurnStateHolder.isTurnResolved(turn(), entries, displayName = "Dhy"),
        )
    }

    @Test
    fun resolve_catatan_sistem_gagal_anggota_LAIN_tidak_menyembunyikan_kartu_ini() {
        // v1.0.13 (paralel): Elio gagal di tengah Dhy masih streaming
        // — entri sistem Elio TIDAK BOLEH menyembunyikan kartu Dhy.
        val entries = listOf(
            entry(RelayRoom.SENDER_ADMIN, "[Sistem] Giliran Elio gagal: timeout.", 3_000L),
        )
        assertFalse(
            LiveTurnStateHolder.isTurnResolved(turn(), entries, displayName = "Dhy"),
        )
        // Tapi kartu Elio sendiri terselesaikan oleh entri itu.
        val elioTurn = turn().copy(slotId = "acc_elio")
        assertTrue(
            LiveTurnStateHolder.isTurnResolved(elioTurn, entries, displayName = "Elio"),
        )
    }

    @Test
    fun resolve_tanpa_nama_hanya_balasan_sendiri_yang_terhitung() {
        // Tanpa displayName, entri sistem tidak terhitung — hanya
        // balasan anggota itu sendiri yang menyelesaikan gilirannya.
        val entries = listOf(
            entry(RelayRoom.SENDER_ADMIN, "[Sistem] Giliran Dhy gagal: timeout.", 3_000L),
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
