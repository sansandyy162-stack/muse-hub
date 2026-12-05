package com.masdien.musehub.core.relay

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Unit test R1 — RoomStore + RelayRoomManager (murni JVM: store
 * memakai File temp, bukan Context Android).
 */
class RoomStoreManagerTest {

    private lateinit var file: File
    private lateinit var store: RoomStore
    private lateinit var manager: RelayRoomManager

    /** Slot yang "login" di test ini. */
    private val loggedIn = setOf("acc_dhy", "acc_elio", "acc_myon")

    /** Nama terdeteksi live per slot (R4b). */
    private val detected = mutableMapOf(
        "acc_dhy" to "Dhy Asli",
        "acc_elio" to "Elio Asli",
        "acc_myon" to "",
    )

    @Before
    fun setUp() {
        file = File.createTempFile("rooms-test", ".json").apply { delete() }
        store = RoomStore(file)
        manager = RelayRoomManager(
            store = store,
            eligibleSlotIds = { loggedIn },
            detectedNameFor = { detected[it] ?: "" },
            isKnownSlot = { it in loggedIn + "acc_04" },
        )
    }

    @After
    fun tearDown() {
        file.delete()
        File(file.parentFile, "${file.name}.tmp").delete()
    }

    private fun twoMembers() = listOf(
        RelayRoomManager.MemberInput("acc_dhy", "penulis naskah"),
        RelayRoomManager.MemberInput("acc_elio", "editor"),
    )

    // ------------------------------------------------------------------
    // Buat room (manager)
    // ------------------------------------------------------------------

    @Test
    fun createRoom_valid_penandaLokalDanBrief() {
        val room = manager.createRoom("Sosmed automation", twoMembers(), true, leaderSlotId = "acc_dhy", now = 1000L)
        assertEquals("Sosmed automation", room.name)
        assertEquals(2, room.members.size)
        assertEquals("local:${room.id}", room.threadFor("acc_dhy"))
        assertEquals("local:${room.id}", room.threadFor("acc_elio"))
        assertTrue(room.allMembersMarked)
        // Pesan pertama = brief admin, berisi nama room + nama live.
        assertEquals(1, room.transcript.size)
        val brief = room.transcript.first()
        assertTrue(brief.isAdmin)
        assertTrue(brief.text.contains("Sosmed automation"))
        assertTrue(brief.text.contains("Dhy Asli"))
        assertTrue(brief.text.contains("Elio Asli"))
    }

    @Test
    fun createRoom_tanpaKonfirmasiIdentitas_ditolak() {
        assertThrows(IllegalStateException::class.java) {
            manager.createRoom("R", twoMembers(), false, leaderSlotId = "acc_dhy")
        }
        assertTrue(store.listRooms().isEmpty())
    }

    @Test
    fun createRoom_namaKosong_ditolak() {
        assertThrows(IllegalArgumentException::class.java) {
            manager.createRoom("   ", twoMembers(), true, leaderSlotId = "acc_dhy")
        }
    }

    @Test
    fun createRoom_leaderKosong_ditolak_tanpaDefault() {
        // R1c: TIDAK ADA leader default — leader kosong/blank ditolak,
        // room tidak tersimpan. (null tidak bisa diuji dari Kotlin:
        // leaderSlotId kini non-null, jadi null = error kompilasi.)
        val error = assertThrows(IllegalArgumentException::class.java) {
            manager.createRoom("R", twoMembers(), true, leaderSlotId = "   ")
        }
        assertTrue(error.message!!.contains("wajib dipilih eksplisit"))
        assertTrue(store.listRooms().isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            manager.createRoom("R", twoMembers(), true, leaderSlotId = "")
        }
        assertTrue(store.listRooms().isEmpty())
    }

    @Test
    fun createRoom_satuAnggota_ditolak() {
        assertThrows(IllegalArgumentException::class.java) {
            manager.createRoom("R", listOf(RelayRoomManager.MemberInput("acc_dhy")), true, leaderSlotId = "acc_dhy")
        }
    }

    @Test
    fun createRoom_anggotaGanda_ditolak() {
        assertThrows(IllegalArgumentException::class.java) {
            manager.createRoom(
                "R",
                listOf(
                    RelayRoomManager.MemberInput("acc_dhy"),
                    RelayRoomManager.MemberInput("acc_dhy"),
                ),
                true,
                leaderSlotId = "acc_dhy",
            )
        }
    }

    @Test
    fun createRoom_slotTidakDikenal_ditolak() {
        assertThrows(IllegalArgumentException::class.java) {
            manager.createRoom(
                "R",
                listOf(
                    RelayRoomManager.MemberInput("acc_dhy"),
                    RelayRoomManager.MemberInput("acc_tidak_ada"),
                ),
                true,
                leaderSlotId = "acc_dhy",
            )
        }
    }

    @Test
    fun createRoom_akunBelumLogin_ditolak() {
        // acc_04 dikenal tapi tidak login.
        assertThrows(IllegalArgumentException::class.java) {
            manager.createRoom(
                "R",
                listOf(
                    RelayRoomManager.MemberInput("acc_dhy"),
                    RelayRoomManager.MemberInput("acc_04"),
                ),
                true,
                leaderSlotId = "acc_dhy",
            )
        }
    }

    @Test
    fun previewMembers_tampilNamaTerdeteksi_danPeringatanBilaKosong() {
        val preview = manager.previewMembers(
            listOf(
                RelayRoomManager.MemberInput("acc_dhy", "penulis"),
                RelayRoomManager.MemberInput("acc_myon", "riset"),
            ),
        )
        assertEquals("Dhy Asli", preview[0].displayName)
        assertNull(preview[0].warning)
        // acc_myon belum terdeteksi -> label + peringatan.
        assertEquals("Mendeteksi…", preview[1].displayName)
        assertNotNull(preview[1].warning)
    }

    // ------------------------------------------------------------------
    // Persist + baca-ulang (store)
    // ------------------------------------------------------------------

    @Test
    fun persist_bacaUlang_sama() {
        val room = manager.createRoom("R Persist", twoMembers(), true, leaderSlotId = "acc_dhy", now = 5000L)
        // Baca ulang lewat instance store baru di file yang sama.
        val rooms = RoomStore(file).listRooms()
        assertEquals(1, rooms.size)
        assertEquals(room, rooms.first())
        assertEquals(room, RoomStore(file).getRoom(room.id))
        assertNull(RoomStore(file).getRoom("room_tidak_ada"))
    }

    @Test
    fun deleteRoom_menghapus() {
        val room = manager.createRoom("R Hapus", twoMembers(), true, leaderSlotId = "acc_dhy")
        assertTrue(manager.deleteRoom(room.id))
        assertTrue(store.listRooms().isEmpty())
        assertFalse(manager.deleteRoom(room.id))
    }

    // ------------------------------------------------------------------
    // Transkrip
    // ------------------------------------------------------------------

    @Test
    fun appendMessage_adminDanAnggota_masukTranskrip() {
        val room = manager.createRoom("R Chat", twoMembers(), true, leaderSlotId = "acc_dhy", now = 1000L)
        val updated = manager.appendMessage(room.id, "acc_dhy", "Draf pertama", round = 1, now = 2000L)
        assertNotNull(updated)
        assertEquals(2, updated!!.transcript.size)
        assertEquals("acc_dhy", updated.transcript.last().sender)
        assertEquals(1, updated.transcript.last().round)
        assertEquals(2000L, updated.updatedAt)
        // Pengirim bukan anggota ditolak; teks kosong ditolak; room tidak ada -> null.
        assertThrows(IllegalArgumentException::class.java) {
            manager.appendMessage(room.id, "acc_myon", "Saya bukan anggota")
        }
        assertThrows(IllegalArgumentException::class.java) {
            manager.appendMessage(room.id, "admin", "   ")
        }
        assertNull(manager.appendMessage("room_tidak_ada", "admin", "halo"))
    }

    // ------------------------------------------------------------------
    // Thread: penanda lokal, URL, dan penjaga node_id (R2)
    // ------------------------------------------------------------------

    @Test
    fun setThread_nodeIdUuidDitelak_urlDiterima() {
        val room = manager.createRoom("R Thread", twoMembers(), true, leaderSlotId = "acc_dhy")
        // UUID telanjang (node_id) = ID pesan, BUKAN identitas thread.
        assertNull(
            store.setThread(room.id, "acc_dhy", "550e8400-e29b-41d4-a716-446655440000"),
        )
        assertEquals("local:${room.id}", store.getRoom(room.id)?.threadFor("acc_dhy"))
        // URL thread WebView diterima (naik tingkat dari penanda lokal).
        val url = "https://muse.ai/chat/abc123"
        val viaManager = manager.setThreadUrl(room.id, "acc_dhy", url)
        assertEquals(url, viaManager?.threadFor("acc_dhy"))
        assertTrue(viaManager?.hasProvenThreadUrl("acc_dhy") == true)
        // URL yang sudah ada tidak boleh diganti nilai lain.
        assertNull(store.setThread(room.id, "acc_dhy", "https://muse.ai/chat/lain"))
        // Bukan anggota ditolak; penanda lokal room lain ditolak.
        assertNull(store.setThread(room.id, "acc_myon", "local:${room.id}"))
        assertNull(store.setThread(room.id, "acc_elio", "local:room_lain"))
        // setThreadUrl menolak bukan-URL (termasuk UUID).
        assertThrows(IllegalArgumentException::class.java) {
            manager.setThreadUrl(room.id, "acc_elio", "550e8400-e29b-41d4-a716-446655440000")
        }
    }

    @Test
    fun markLocal_idempotent() {
        val room = manager.createRoom("R Mark", twoMembers(), true, leaderSlotId = "acc_dhy")
        val again = store.markLocal(room.id, "acc_dhy")
        assertEquals("local:${room.id}", again?.threadFor("acc_dhy"))
        assertNull(store.markLocal(room.id, "acc_myon"))
        assertNull(store.markLocal("room_tidak_ada", "acc_dhy"))
    }

    @Test
    fun setRoundStatus_berubah() {
        val room = manager.createRoom("R Ronde", twoMembers(), true, leaderSlotId = "acc_dhy")
        val running = store.setRoundStatus(room.id, RelayRoom.RoundStatus.RUNNING)
        assertEquals(RelayRoom.RoundStatus.RUNNING, running?.roundStatus)
        assertNull(store.setRoundStatus("room_tidak_ada", RelayRoom.RoundStatus.RUNNING))
    }

    // ------------------------------------------------------------------
    // File rusak tidak crash (store)
    // ------------------------------------------------------------------

    @Test
    fun fileRusak_tidakCrash_daftarKosong() {
        file.writeText("{ ini bukan json ][[[")
        assertTrue(RoomStore(file).listRooms().isEmpty())
        assertNull(RoomStore(file).getRoom("x"))
        // Setelah rusak, tulis baru tetap bisa (store pulih).
        val room = manager.createRoom("R Pulih", twoMembers(), true, leaderSlotId = "acc_dhy")
        assertEquals(1, RoomStore(file).listRooms().size)
        assertEquals(room.id, RoomStore(file).listRooms().first().id)
    }

    @Test
    fun fileCampuran_entriRusakDilewati_yangBaikSelamat() {
        val good = manager.createRoom("R Baik", twoMembers(), true, leaderSlotId = "acc_dhy")
        val raw = file.readText()
        // Sisipkan satu entri rusak di depan array.
        file.writeText("[{\"id\": 123, \"members\": \"bukan-array\"}," + raw.removePrefix("["))
        val rooms = RoomStore(file).listRooms()
        assertEquals(1, rooms.size)
        assertEquals(good.id, rooms.first().id)
    }

    // ------------------------------------------------------------------
    // Brief, ringkasan rollover, konteks prompt (R2)
    // ------------------------------------------------------------------

    @Test
    fun buildRolloverSummary_memuatNamaPeranDanPosisiTerakhir() {
        val room = manager.createRoom("R Ringkas", twoMembers(), true, leaderSlotId = "acc_dhy", now = 1000L)
        manager.appendMessage(room.id, "acc_dhy", "Draf sudah jadi", round = 1, now = 2000L)
        val fresh = manager.getRoom(room.id)!!
        val summary = manager.buildRolloverSummary(fresh, manager.detectedNamesFor(fresh))
        assertTrue(summary.contains("R Ringkas"))
        assertTrue(summary.contains("Dhy Asli"))
        assertTrue(summary.lowercase().contains("lanjutan"))
        assertTrue(summary.contains("Draf sudah jadi"))
    }

    @Test
    fun memberPromptContext_memuatPeranDanRiwayat() {
        val room = manager.createRoom("R Konteks", twoMembers(), true, leaderSlotId = "acc_dhy", now = 1000L)
        manager.appendMessage(room.id, "acc_dhy", "Draf sudah jadi", round = 1, now = 2000L)
        val fresh = manager.getRoom(room.id)!!
        val ctx = manager.memberPromptContext(
            fresh, "acc_elio", manager.detectedNamesFor(fresh),
        )
        assertTrue(ctx.contains("R Konteks"))
        assertTrue(ctx.contains("editor")) // peran akun ini
        assertTrue(ctx.contains("Dhy Asli")) // anggota lain
        assertTrue(ctx.contains("Draf sudah jadi")) // riwayat lokal
        assertThrows(IllegalArgumentException::class.java) {
            manager.memberPromptContext(fresh, "acc_myon", emptyMap())
        }
    }

    @Test
    fun displayNameFor_liveDariDetected() {
        assertEquals("Dhy Asli", manager.displayNameFor("acc_dhy"))
        assertEquals("Mendeteksi…", manager.displayNameFor("acc_myon"))
        detected["acc_myon"] = "Myon Asli"
        assertEquals("Myon Asli", manager.displayNameFor("acc_myon"))
    }
}
