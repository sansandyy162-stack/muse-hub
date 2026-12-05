package com.masdien.musehub.ui.relay

import com.masdien.musehub.core.relay.RelayRoom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test R3 — logika tampilan room (murni JVM).
 */
class RoomDisplayTest {

    private fun room(
        transcript: List<RelayRoom.TranscriptEntry> = emptyList(),
        status: RelayRoom.RoundStatus = RelayRoom.RoundStatus.IDLE,
        members: List<RelayRoom.Member> = listOf(
            RelayRoom.Member("acc_dhy", "penulis naskah"),
            RelayRoom.Member("acc_elio", "editor"),
        ),
    ) = RelayRoom.Room(
        id = "room_1",
        name = "Sosmed automation",
        members = members,
        transcript = transcript,
        createdAt = 1_000L,
        updatedAt = 1_000L,
        roundStatus = status,
    )

    private fun entry(sender: String, text: String, ts: Long = 1_700_000_000_000L, round: Int? = null) =
        RelayRoom.TranscriptEntry(
            id = "msg_$ts-$sender",
            sender = sender,
            text = text,
            timestamp = ts,
            round = round,
        )

    // ------------------------------------------------------------------
    // Header
    // ------------------------------------------------------------------

    @Test
    fun activeLabel_mengikutiJumlahAnggota() {
        assertEquals("2 Akun Aktif", room().activeLabel)
        val three = room(
            members = listOf(
                RelayRoom.Member("acc_dhy"),
                RelayRoom.Member("acc_elio"),
                RelayRoom.Member("acc_myon"),
            ),
        )
        assertEquals("3 Akun Aktif", three.activeLabel)
    }

    @Test
    fun formatClock_duaDigitJamMenit() {
        // Hanya pola yang diuji (zona waktu perangkat bisa berbeda).
        assertTrue(RoomDisplay.formatClock(1_700_000_000_000L).matches(Regex("\\d{2}:\\d{2}")))
        // Dua stempel dalam menit yang sama -> jam yang sama.
        assertEquals(
            RoomDisplay.formatClock(1_700_000_000_000L),
            RoomDisplay.formatClock(1_700_000_000_500L),
        )
    }

    // ------------------------------------------------------------------
    // Daftar room
    // ------------------------------------------------------------------

    @Test
    fun lastMessageSnippet_kosongDanAdmin() {
        assertEquals("Belum ada pesan", RoomDisplay.lastMessageSnippet(room()))
        val withBrief = room(
            transcript = listOf(entry("admin", "Room \"Sosmed automation\" dimulai.")),
        )
        assertTrue(RoomDisplay.lastMessageSnippet(withBrief).startsWith("Admin: "))
        val withSystem = room(
            transcript = listOf(entry("admin", "[Sistem] Giliran Dhy gagal: timeout.")),
        )
        // Awalan [Sistem] dibuang di cuplikan daftar.
        assertFalse(RoomDisplay.lastMessageSnippet(withSystem).contains("[Sistem]"))
        assertTrue(RoomDisplay.lastMessageSnippet(withSystem).contains("Giliran Dhy gagal"))
    }

    // ------------------------------------------------------------------
    // Pemetaan transkrip
    // ------------------------------------------------------------------

    @Test
    fun mapTranscript_kartuAnggotaBubbleAdminDanSistem() {
        val r = room(
            transcript = listOf(
                entry("admin", "Room dimulai.", round = null),
                entry("acc_dhy", "Siap, saya tulis naskahnya.", round = 1),
                entry("admin", "[Sistem] Giliran Elio gagal: timeout. Round lanjut.", round = 1),
                entry("admin", "Lanjutkan rencananya.", round = 2),
            ),
        )
        val names = mapOf("acc_dhy" to "Dhy Asli", "acc_elio" to "Elio")
        val items = RoomDisplay.mapTranscript(r, names)
        assertEquals(4, items.size)

        val brief = items[0] as RoomDisplay.RoomMessageItem.AdminMessage
        assertEquals("Room dimulai.", brief.text)

        val card = items[1] as RoomDisplay.RoomMessageItem.MemberMessage
        assertEquals("acc_dhy", card.slotId)
        assertEquals("Dhy Asli", card.displayName)
        assertEquals("D", card.initial)
        assertEquals("penulis naskah", card.role)
        assertEquals("Siap, saya tulis naskahnya.", card.text)
        assertEquals(1, card.round)

        val system = items[2] as RoomDisplay.RoomMessageItem.SystemMessage
        assertFalse(system.text.contains("[Sistem]"))
        assertTrue(system.text.contains("Giliran Elio gagal"))

        assertTrue(items[3] is RoomDisplay.RoomMessageItem.AdminMessage)
    }

    @Test
    fun mapTranscript_namaBelumTerdeteksi_tampilMendeteksi() {
        val r = room(transcript = listOf(entry("acc_elio", "Halo.", round = 1)))
        val items = RoomDisplay.mapTranscript(r, emptyMap())
        val card = items[0] as RoomDisplay.RoomMessageItem.MemberMessage
        // JANGAN tebak dari slotId — tampilkan "Mendeteksi…" (R4b).
        assertEquals("Mendeteksi…", card.displayName)
        assertEquals("M", card.initial)
    }

    // ------------------------------------------------------------------
    // Status kirim / round basi
    // ------------------------------------------------------------------

    @Test
    fun sendState_prioritasStatusRound() {
        val idle = room()
        assertEquals(
            RoomDisplay.SendState.Ready,
            RoomDisplay.sendState(idle, null, "Lanjut."),
        )
        assertEquals(
            RoomDisplay.SendState.EmptyMessage,
            RoomDisplay.sendState(idle, null, "   "),
        )
        assertEquals(
            RoomDisplay.SendState.OtherRoundRunning("Room Lain"),
            RoomDisplay.sendState(idle, "Room Lain", "Lanjut."),
        )
        // Round sendiri berjalan menang atas round lain / pesan kosong.
        val running = room(status = RelayRoom.RoundStatus.RUNNING)
        assertEquals(
            RoomDisplay.SendState.OwnRoundRunning,
            RoomDisplay.sendState(running, "Room Lain", ""),
        )
        val explanation = RoomDisplay.blockedExplanation(
            RoomDisplay.SendState.OtherRoundRunning("Room Lain"),
        )
        assertTrue(explanation!!.contains("Room Lain"))
        assertTrue(explanation.contains("satu round dalam satu waktu"))
        assertTrue(
            RoomDisplay.blockedExplanation(RoomDisplay.SendState.OwnRoundRunning)!!
                .contains("batas giliran berikutnya"),
        )
        assertEquals(null, RoomDisplay.blockedExplanation(RoomDisplay.SendState.Ready))
    }

    @Test
    fun isStaleRunning_hanyaBilaServiceMati() {
        val running = room(status = RelayRoom.RoundStatus.RUNNING)
        val idle = room()
        assertTrue(RoomDisplay.isStaleRunning(running, serviceRunning = false))
        assertFalse(RoomDisplay.isStaleRunning(running, serviceRunning = true))
        assertFalse(RoomDisplay.isStaleRunning(idle, serviceRunning = false))
    }

    @Test
    fun avatarAccent_deterministikPerSlot() {
        val a = RoomDisplay.avatarAccentArgb("acc_dhy")
        assertEquals(a, RoomDisplay.avatarAccentArgb("acc_dhy"))
        assertTrue(RoomDisplay.AVATAR_ACCENTS.contains(a))
        // Slot berbeda boleh sama warna (hanya 5 warna), tapi fungsi
        // tidak boleh crash untuk slot apa pun.
        RoomDisplay.avatarAccentArgb("acc_myon")
    }

    // ------------------------------------------------------------------
    // Leader room (keputusan user 6 Des 2026, 00:25 WIB + generisitas
    // 6 Des 00:42 WIB — TIDAK ADA leader default / pre-select)
    // ------------------------------------------------------------------

    @Test
    fun leader_hanyaPilihanEksplisitYangValid() {
        val selected = setOf("acc_dhy", "acc_elio")
        // Tidak ada yang terpilih = tidak valid (tombol buat nonaktif).
        assertFalse(RoomDisplay.leaderIsValid(null, selected))
        // Pilihan user yang masih anggota = valid — akun mana saja.
        assertTrue(RoomDisplay.leaderIsValid("acc_elio", selected))
        assertTrue(RoomDisplay.leaderIsValid("acc_dhy", selected))
        // Pilihan yang bukan anggota / tidak dicentang = tidak valid.
        assertFalse(RoomDisplay.leaderIsValid("acc_myon", selected))
        assertFalse(RoomDisplay.leaderIsValid("acc_elio", emptySet()))
    }

    // ------------------------------------------------------------------
    // Label kursi netral (kesimpulan verifikasi R4, 6 Des 00:43 WIB)
    // ------------------------------------------------------------------

    @Test
    fun slotLabel_netralDanStabilUrutanRegistry() {
        val labels = RoomDisplay.slotLabels(
            listOf("acc_dhy", "acc_elio", "acc_myon", "acc_04"),
        )
        assertEquals("Slot 1", labels.getValue("acc_dhy"))
        assertEquals("Slot 2", labels.getValue("acc_elio"))
        assertEquals("Slot 3", labels.getValue("acc_myon"))
        assertEquals("Slot 4", labels.getValue("acc_04"))
        assertEquals("Slot 1", RoomDisplay.slotLabel("acc_dhy", labels))
        assertEquals("Slot ?", RoomDisplay.slotLabel("acc_tidak_ada", labels))
    }

    @Test
    fun neutralizeSlotRefs_suffixMentahDigantiSlotNetral() {
        val labels = RoomDisplay.slotLabels(
            listOf("acc_dhy", "acc_elio", "acc_myon"),
        )
        // Pesan peringatan manager yang menyebut slot mentah.
        assertEquals(
            "Nama akun di Slot 1 belum terdeteksi — pastikan akun yang " +
                "login di Slot 1 benar sebelum lanjut.",
            RoomDisplay.neutralizeSlotRefs(
                "Nama akun di slot acc_dhy belum terdeteksi — pastikan akun " +
                    "yang login di slot acc_dhy benar sebelum lanjut.",
                labels,
            ),
        )
        // Teks tanpa slot mentah tidak berubah.
        assertEquals(
            "Nama room tidak boleh kosong.",
            RoomDisplay.neutralizeSlotRefs("Nama room tidak boleh kosong.", labels),
        )
    }
}
