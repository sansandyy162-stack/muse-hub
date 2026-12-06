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

    @Test
    fun mapTranscript_kartuFileGiliran_dibawaKeMemberMessage() {
        val files = listOf(
            RelayRoom.AttachedFile(
                name = "Laporan.pdf",
                downloadUrl = "https://files.contoh.id/laporan.pdf",
            ),
        )
        val r = room(
            transcript = listOf(
                entry("acc_dhy", "Selesai.", round = 1).copy(files = files),
                entry("acc_elio", "Halo.", round = 1),
            ),
        )
        val items = RoomDisplay.mapTranscript(
            r,
            mapOf("acc_dhy" to "Dhy Asli", "acc_elio" to "Elio Asli"),
        )
        val withFile = items[0] as RoomDisplay.RoomMessageItem.MemberMessage
        assertEquals(files, withFile.files)
        // Giliran tanpa file = kartu kosong (bukan null).
        val withoutFile = items[1] as RoomDisplay.RoomMessageItem.MemberMessage
        assertEquals(emptyList<RelayRoom.AttachedFile>(), withoutFile.files)
    }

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
    fun sendState_hanyaSoalIsiPesan_statusRoundTidakPernahMemblokir() {
        // v1.0.19: TIDAK ADA LAGI pembatasan kirim — status round
        // (room ini RUNNING, room lain RUNNING, service mati) tidak
        // pernah mengubah keputusan kirim. Hanya pesan kosong yang
        // tidak bisa dikirim.
        assertEquals(
            RoomDisplay.SendState.Ready,
            RoomDisplay.sendState("Lanjut."),
        )
        assertEquals(
            RoomDisplay.SendState.EmptyMessage,
            RoomDisplay.sendState("   "),
        )
        // Status room tidak lagi jadi argumen sendState sama sekali —
        // keputusan hanya dari teks (bukti API: sendState hanya
        // menerima message).
        assertEquals(
            RoomDisplay.SendState.Ready,
            RoomDisplay.sendState("Pesan kedua saat round berjalan."),
        )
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
    // v1.0.13 — TANPA LEADER: tidak ada lagi pilihan/validasi leader
    // di lapisan tampilan (aturan leaderIsValid dihapus bersama
    // peran leader). Tidak ada pengganti: buat room auto-anggota.
    // ------------------------------------------------------------------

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

    // ------------------------------------------------------------------
    // v1.0.20 — balasan + lampiran di pemetaan transkrip
    // ------------------------------------------------------------------

    @Test
    fun mapTranscript_balasanAdmin_membawaKutipanNamaDanLampiran() {
        val files = listOf(
            RelayRoom.AttachedFile(
                name = "foto.jpg", sizeBytes = 12345L, localPath = "/tmp/foto.jpg",
            ),
        )
        val r = room(
            transcript = listOf(
                entry("acc_dhy", "Laporan selesai.", round = 1),
                entry("admin", "Bagus, lanjutkan.", round = 2).copy(
                    files = files,
                    replyToId = "msg_1700000000000-acc_dhy",
                    replyToSlotId = "acc_dhy",
                    replyToText = "Laporan selesai.",
                ),
                entry("admin", "Halo semua.", round = 2),
            ),
        )
        val items = RoomDisplay.mapTranscript(
            r,
            mapOf("acc_dhy" to "Dhy Asli", "acc_elio" to "Elio Asli"),
        )
        // Entri pertama: kartu anggota, entryId ikut terbawa (sasaran
        // [Salin]/[Balas]).
        val member = items[0] as RoomDisplay.RoomMessageItem.MemberMessage
        assertEquals("msg_1700000000000-acc_dhy", member.entryId)
        // Entri kedua: bubble admin yang membalas Dhy — kutipan +
        // nama yang dibalas (live) + lampiran terbawa.
        val reply = items[1] as RoomDisplay.RoomMessageItem.AdminMessage
        assertEquals("acc_dhy", reply.replyToSlotId)
        assertEquals("Laporan selesai.", reply.replyToText)
        assertEquals("Dhy Asli", reply.replyToName)
        assertEquals(files, reply.files)
        assertEquals("msg_1700000000000-admin", reply.entryId)
        // Entri ketiga: pesan biasa — bukan balasan (tanpa kutipan/nama).
        val plain = items[2] as RoomDisplay.RoomMessageItem.AdminMessage
        assertEquals(null, plain.replyToSlotId)
        assertEquals(null, plain.replyToText)
        assertEquals(null, plain.replyToName)
        assertEquals(emptyList<RelayRoom.AttachedFile>(), plain.files)
    }

    @Test
    fun mapTranscript_balasanKePesanAdmin_namaYangDibalasAdmin() {
        val r = room(
            transcript = listOf(
                entry("admin", "Kerjakan ini.").copy(
                    replyToId = "msg_lama",
                    replyToSlotId = null,
                    replyToText = "Halo semua.",
                ),
            ),
        )
        val items = RoomDisplay.mapTranscript(
            r,
            mapOf("acc_dhy" to "Dhy Asli", "acc_elio" to "Elio Asli"),
        )
        val reply = items[0] as RoomDisplay.RoomMessageItem.AdminMessage
        assertEquals(null, reply.replyToSlotId)
        assertEquals("Halo semua.", reply.replyToText)
        assertEquals("Admin", reply.replyToName)
    }
}
