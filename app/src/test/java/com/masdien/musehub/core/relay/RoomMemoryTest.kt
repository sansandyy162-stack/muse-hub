package com.masdien.musehub.core.relay

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test R1b/R2b — memori room + leader (murni JVM: store memakai
 * File temp, bukan Context Android).
 */
class RoomMemoryTest {

    private lateinit var roomsFile: File
    private lateinit var memoriesFile: File
    private lateinit var store: RoomStore
    private lateinit var memoryStore: RoomMemoryStore
    private lateinit var manager: RelayRoomManager

    /** Slot yang "login" di test ini. */
    private val loggedIn = setOf("acc_dhy", "acc_elio", "acc_myon")

    /** Nama terdeteksi live per slot (R4b). */
    private val detected = mapOf(
        "acc_dhy" to "Dhy Asli",
        "acc_elio" to "Elio Asli",
        "acc_myon" to "Myon Asli",
    )

    @Before
    fun setUp() {
        roomsFile = File.createTempFile("rooms-mem-test", ".json").apply { delete() }
        memoriesFile = File.createTempFile("memories-test", ".json").apply { delete() }
        store = RoomStore(roomsFile)
        memoryStore = RoomMemoryStore(memoriesFile)
        manager = RelayRoomManager(
            store = store,
            eligibleSlotIds = { loggedIn },
            detectedNameFor = { detected[it] ?: "" },
            isKnownSlot = { it in loggedIn },
            memoryStore = memoryStore,
        )
    }

    @After
    fun tearDown() {
        roomsFile.delete()
        memoriesFile.delete()
        File(roomsFile.parentFile, "${roomsFile.name}.tmp").delete()
        File(memoriesFile.parentFile, "${memoriesFile.name}.tmp").delete()
    }

    private fun twoMembers() = listOf(
        RelayRoomManager.MemberInput("acc_dhy", "penulis naskah"),
        RelayRoomManager.MemberInput("acc_elio", "editor"),
    )

    /** Buat room dengan leader EKSPLISIT (R1c: tanpa leader ditolak). */
    private fun makeRoom(leader: String = "acc_dhy"): RelayRoom.Room =
        manager.createRoom(
            "Sosmed automation", twoMembers(), identityConfirmed = true,
            leaderSlotId = leader, now = 1000L,
        )

    // ------------------------------------------------------------------
    // Leader saat buat room
    // ------------------------------------------------------------------

    @Test
    fun createRoom_leaderDipilih_disimpan() {
        val room = makeRoom(leader = "acc_elio")
        assertEquals("acc_elio", room.leaderId)
        assertEquals("acc_elio", manager.leaderSlotId(room))
        assertTrue(manager.isLeader(room, "acc_elio"))
        assertFalse(manager.isLeader(room, "acc_dhy"))
        // Baca ulang dari store: leader ikut tersimpan.
        assertEquals("acc_elio", store.getRoom(room.id)?.leaderId)
    }

    @Test
    fun createRoom_tanpaLeader_ditolak_tidakAdaDefault() {
        // R1c: default diam-diam ke anggota pertama DIHAPUS — leader
        // kosong ditolak dengan pesan jelas, room tidak tersimpan.
        // (null tidak bisa diuji dari Kotlin: leaderSlotId kini
        // non-null, jadi null = error kompilasi.)
        val error = assertThrows(IllegalArgumentException::class.java) {
            manager.createRoom(
                "R", twoMembers(), identityConfirmed = true,
                leaderSlotId = "", now = 1000L,
            )
        }
        assertTrue(error.message!!.contains("wajib dipilih eksplisit"))
        assertTrue(store.listRooms().isEmpty())
    }

    @Test
    fun createRoom_leaderDiLuarAnggota_ditolak() {
        assertThrows(IllegalArgumentException::class.java) {
            manager.createRoom(
                "R", twoMembers(), identityConfirmed = true,
                leaderSlotId = "acc_myon", now = 1000L,
            )
        }
        assertTrue(store.listRooms().isEmpty())
    }

    // ------------------------------------------------------------------
    // Ganti leader mempertahankan memori
    // ------------------------------------------------------------------

    @Test
    fun setLeader_gantiLeader_memoriDipertahankan() {
        val room = makeRoom()
        val fact = manager.recordMemory(
            room.id, "Jadwal posting jam 10 pagi",
            source = "usulan leader", createdBy = "acc_dhy", now = 2000L,
        )
        assertNotNull(fact)
        val updated = manager.setLeader(room.id, "acc_elio", now = 3000L)
        assertEquals("acc_elio", updated?.leaderId)
        // Memori tetap ada, keyed by roomId — bukan leader.
        val memories = manager.listMemories(room.id)
        assertEquals(1, memories.size)
        assertEquals(fact!!.id, memories.first().id)
        assertEquals("Jadwal posting jam 10 pagi", memories.first().text)
        // Audit mencatat pergantian leader.
        val audit = manager.listMemoryAudit(room.id)
        assertTrue(audit.any { it.action == RoomMemory.AuditAction.LEADER_CHANGED })
        assertTrue(audit.last().detail.contains("acc_dhy"))
        assertTrue(audit.last().detail.contains("acc_elio"))
    }

    @Test
    fun setLeader_nonAnggota_ditolak_roomTidakAda_null() {
        val room = makeRoom()
        assertThrows(IllegalArgumentException::class.java) {
            manager.setLeader(room.id, "acc_myon")
        }
        assertEquals("acc_dhy", store.getRoom(room.id)?.leaderId)
        assertNull(manager.setLeader("room_tidak_ada", "acc_elio"))
    }

    // ------------------------------------------------------------------
    // Record / retract / pin / audit + tombstone
    // ------------------------------------------------------------------

    @Test
    fun recordMemory_tersimpan_denganKategoriTanggalTinjauDanSumber() {
        val room = makeRoom()
        val fact = manager.recordMemory(
            room.id, "Template caption memakai Montserrat Bold",
            category = RoomMemory.MemoryCategory.RULE,
            source = "usulan leader", createdBy = "acc_dhy",
            tags = listOf(RoomMemory.topicTag("caption")),
            now = 1000L,
        )!!
        assertEquals(RoomMemory.MemoryCategory.RULE, fact.category)
        assertEquals(1000L + 30L * RoomMemory.DAY_MS, fact.reviewDate)
        assertEquals("usulan leader", fact.source)
        assertEquals("acc_dhy", fact.createdBy)
        assertFalse(fact.pinned)
        assertTrue(fact.isActive)
        // Baca ulang lewat store baru di file yang sama.
        assertEquals(1, RoomMemoryStore(memoriesFile).listMemories(room.id).size)
        assertEquals(fact, RoomMemoryStore(memoriesFile).getMemory(room.id, fact.id))
    }

    @Test
    fun recordMemory_teksKosong_ditolak_roomTidakAda_null() {
        val room = makeRoom()
        assertThrows(IllegalArgumentException::class.java) {
            manager.recordMemory(room.id, "   ")
        }
        assertNull(manager.recordMemory("room_tidak_ada", "halo"))
    }

    @Test
    fun listMemories_hanyaAktif_kecualiMintaRetract() {
        val room = makeRoom()
        val a = manager.recordMemory(room.id, "Fakta A", now = 1000L)!!
        manager.recordMemory(room.id, "Fakta B", now = 2000L)
        manager.retractMemory(room.id, a.id, "Ternyata salah", now = 3000L)
        assertEquals(1, manager.listMemories(room.id).size)
        assertEquals("Fakta B", manager.listMemories(room.id).first().text)
        val all = manager.listMemories(room.id, includeRetracted = true)
        assertEquals(2, all.size)
        val retracted = all.first { it.id == a.id }
        assertTrue(retracted.isRetracted)
        assertEquals(3000L, retracted.retractedAt)
        assertEquals("Ternyata salah", retracted.retractReason)
    }

    @Test
    fun retractMemory_alasanWajib_danTidakBisaDuaKali() {
        val room = makeRoom()
        val fact = manager.recordMemory(room.id, "Fakta X", now = 1000L)!!
        assertThrows(IllegalArgumentException::class.java) {
            manager.retractMemory(room.id, fact.id, "   ")
        }
        assertNotNull(manager.retractMemory(room.id, fact.id, "Salah", now = 2000L))
        assertThrows(IllegalArgumentException::class.java) {
            manager.retractMemory(room.id, fact.id, "Salah lagi")
        }
        assertNull(manager.retractMemory(room.id, "mem_tidak_ada", "Salah"))
        assertNull(manager.retractMemory("room_tidak_ada", fact.id, "Salah"))
    }

    @Test
    fun recordMemory_teksYangDiRetract_ditolak_tombstone() {
        val room = makeRoom()
        val fact = manager.recordMemory(
            room.id, "Harga kopi Rp 15.000", now = 1000L,
        )!!
        manager.retractMemory(room.id, fact.id, "Harga lama, sudah naik", now = 2000L)
        // Teks sama persis (beda huruf besar / tanda baca akhir) ditolak.
        val error = assertThrows(IllegalArgumentException::class.java) {
            manager.recordMemory(room.id, "harga kopi rp 15.000.", now = 3000L)
        }
        assertTrue(error.message!!.contains("Harga lama, sudah naik"))
        // Koreksi nilai (teks beda) BOLEH dicatat — tombstone itu eksak.
        assertNotNull(
            manager.recordMemory(room.id, "Harga kopi Rp 18.000", now = 3000L),
        )
        // Teks sama tapi kategori beda BOLEH (tombstone per kategori).
        assertNotNull(
            manager.recordMemory(
                room.id, "Harga kopi Rp 15.000",
                category = RoomMemory.MemoryCategory.RULE, now = 4000L,
            ),
        )
    }

    @Test
    fun pinUnpin_danAudit_tercatatUrut() {
        val room = makeRoom()
        val fact = manager.recordMemory(room.id, "Fakta pin", now = 1000L)!!
        val pinned = manager.setMemoryPinned(room.id, fact.id, true, now = 2000L)
        assertEquals(true, pinned?.pinned)
        // Nilai sama = no-op, tanpa audit baru.
        val auditBefore = manager.listMemoryAudit(room.id).size
        manager.setMemoryPinned(room.id, fact.id, true, now = 2500L)
        assertEquals(auditBefore, manager.listMemoryAudit(room.id).size)
        manager.setMemoryPinned(room.id, fact.id, false, now = 3000L)
        assertEquals(false, manager.getMemory(room.id, fact.id)?.pinned)
        assertNull(manager.setMemoryPinned(room.id, "mem_tidak_ada", true))
        // Urutan audit: LEADER_CHANGED (buat room), CREATED, PINNED, UNPINNED.
        val actions = manager.listMemoryAudit(room.id).map { it.action }
        assertEquals(
            listOf(
                RoomMemory.AuditAction.LEADER_CHANGED,
                RoomMemory.AuditAction.CREATED,
                RoomMemory.AuditAction.PINNED,
                RoomMemory.AuditAction.UNPINNED,
            ),
            actions,
        )
    }

    @Test
    fun recordDecision_tersimpanSebagaiFaktaKeputusan() {
        val room = makeRoom()
        val decision = manager.recordDecision(
            room.id, "Pakai judul 'Pulang Kampung' untuk V41",
            createdBy = "acc_dhy", now = 1000L,
        )!!
        assertTrue(decision.isDecision)
        assertEquals(listOf(RoomMemory.DECISION_TAG), decision.tags)
        assertEquals("pesan ditandai keputusan", decision.source)
        assertEquals(1, manager.listMemories(room.id).size)
    }

    // ------------------------------------------------------------------
    // Recall: leader lengkap vs anggota terbatas
    // ------------------------------------------------------------------

    @Test
    fun recall_leaderLengkap_anggotaTerbatasPeran() {
        val room = makeRoom() // leader = acc_dhy (penulis naskah)
        manager.recordMemory(room.id, "Jadwal posting jam 10 pagi", now = 1000L)
        manager.recordDecision(room.id, "Pakai judul 'Pulang Kampung'", now = 2000L)
        manager.recordMemory(
            room.id, "Editor memakai template caption Y",
            tags = listOf(RoomMemory.roleTag("editor")), now = 3000L,
        )
        manager.recordMemory(
            room.id, "Penulis kirim draf jam 9 pagi",
            tags = listOf(RoomMemory.roleTag("penulis naskah")), now = 4000L,
        )
        val fresh = manager.getRoom(room.id)!!

        // Leader: semua fakta.
        val leaderRecall = manager.buildLeaderRecall(fresh, now = 5000L)
        assertTrue(leaderRecall.contains("Jadwal posting jam 10 pagi"))
        assertTrue(leaderRecall.contains("Pakai judul 'Pulang Kampung'"))
        assertTrue(leaderRecall.contains("Editor memakai template caption Y"))
        assertTrue(leaderRecall.contains("Penulis kirim draf jam 9 pagi"))

        // Anggota editor: umum + keputusan + peran editor; BUKAN peran penulis.
        val editorRecall = manager.buildMemberRecall(fresh, "acc_elio", now = 5000L)
        assertTrue(editorRecall.contains("Jadwal posting jam 10 pagi"))
        assertTrue(editorRecall.contains("Pakai judul 'Pulang Kampung'"))
        assertTrue(editorRecall.contains("Editor memakai template caption Y"))
        assertFalse(editorRecall.contains("Penulis kirim draf jam 9 pagi"))

        // Anggota penulis (bukan leader di room ini? acc_dhy ADALAH leader
        // — pakai room kedua dengan leader elio untuk cek anggota dhy).
        val room2 = manager.createRoom(
            "Room 2", twoMembers(), identityConfirmed = true,
            leaderSlotId = "acc_elio", now = 1000L,
        )
        manager.recordMemory(
            room2.id, "Editor memakai template caption Y",
            tags = listOf(RoomMemory.roleTag("editor")), now = 3000L,
        )
        manager.recordMemory(
            room2.id, "Penulis kirim draf jam 9 pagi",
            tags = listOf(RoomMemory.roleTag("penulis naskah")), now = 4000L,
        )
        val fresh2 = manager.getRoom(room2.id)!!
        val dhyRecall = manager.buildMemberRecall(fresh2, "acc_dhy", now = 5000L)
        assertTrue(dhyRecall.contains("Penulis kirim draf jam 9 pagi"))
        assertFalse(dhyRecall.contains("Editor memakai template caption Y"))
        assertThrows(IllegalArgumentException::class.java) {
            manager.buildMemberRecall(fresh2, "acc_myon", now = 5000L)
        }
    }

    @Test
    fun recall_pinDulu_danFaktaLewatTinjau_ditandai() {
        val room = makeRoom()
        manager.recordMemory(room.id, "Fakta biasa terbaru", now = 3000L)
        val pinned = manager.recordMemory(room.id, "Fakta penting lama", now = 1000L)!!
        manager.setMemoryPinned(room.id, pinned.id, true, now = 2000L)
        // Fakta kedaluwarsa tinjau (review 1 hari ke belakang).
        manager.recordMemory(
            room.id, "Fakta usang", reviewAfterDays = -1, now = 1000L,
        )
        val recall = manager.buildLeaderRecall(
            manager.getRoom(room.id)!!, now = 5000L,
        )
        // Pin tampil sebelum fakta biasa meski lebih tua.
        assertTrue(recall.indexOf("Fakta penting lama") < recall.indexOf("Fakta biasa terbaru"))
        assertTrue(recall.contains("[PIN] Fakta penting lama"))
        assertTrue(recall.contains("Fakta usang"))
        assertTrue(recall.contains("PERLU DITINJAU"))
    }

    @Test
    fun memberPromptContext_leaderDapatRecallLengkap_anggotaTerbatas() {
        val room = makeRoom(leader = "acc_elio")
        manager.recordMemory(
            room.id, "Rahasia dapur penulis",
            tags = listOf(RoomMemory.roleTag("penulis naskah")), now = 2000L,
        )
        val fresh = manager.getRoom(room.id)!!
        val names = manager.detectedNamesFor(fresh)
        val leaderCtx = manager.memberPromptContext(fresh, "acc_elio", names)
        assertTrue(leaderCtx.contains("LEADER"))
        assertTrue(leaderCtx.contains("Memori room (brief lengkap"))
        assertTrue(leaderCtx.contains("Rahasia dapur penulis"))
        val memberCtx = manager.memberPromptContext(fresh, "acc_dhy", names)
        assertFalse(memberCtx.contains("LEADER"))
        assertTrue(memberCtx.contains("Memori room (brief sesuai peranmu"))
        // Fakta peran penulis terlihat penulis sendiri.
        assertTrue(memberCtx.contains("Rahasia dapur penulis"))
    }

    // ------------------------------------------------------------------
    // Rollover memuat memori
    // ------------------------------------------------------------------

    @Test
    fun buildRolloverSummary_memuatFaktaAktif_tidakMemuatYangDiRetract() {
        val room = makeRoom()
        manager.recordMemory(room.id, "Keputusan: judul V41 'Pulang Kampung'", now = 2000L)
        val gone = manager.recordMemory(room.id, "Fakta salah", now = 3000L)!!
        manager.retractMemory(room.id, gone.id, "Salah", now = 4000L)
        manager.appendMessage(room.id, "acc_dhy", "Draf sudah jadi", round = 1, now = 5000L)
        val fresh = manager.getRoom(room.id)!!
        val summary = manager.buildRolloverSummary(fresh, manager.detectedNamesFor(fresh))
        assertTrue(summary.contains("Keputusan: judul V41 'Pulang Kampung'"))
        assertTrue(summary.contains("Memori room"))
        assertFalse(summary.contains("Fakta salah"))
        assertTrue(summary.contains("Draf sudah jadi"))
    }

    // ------------------------------------------------------------------
    // File rusak + migrasi room lama
    // ------------------------------------------------------------------

    @Test
    fun fileMemoriRusak_tidakCrash_daftarKosong_danPulih() {
        memoriesFile.writeText("{ ini bukan json ][[[")
        val storeBaru = RoomMemoryStore(memoriesFile)
        assertTrue(storeBaru.listMemories("room_x").isEmpty())
        assertTrue(storeBaru.listAudit("room_x").isEmpty())
        assertNull(storeBaru.findRetracted("room_x", "x", RoomMemory.MemoryCategory.FACT))
        // Setelah rusak, tulis baru tetap bisa (store pulih).
        val room = makeRoom()
        assertNotNull(manager.recordMemory(room.id, "Fakta pulih", now = 1000L))
        assertEquals(1, RoomMemoryStore(memoriesFile).listMemories(room.id).size)
    }

    @Test
    fun migrasi_roomLamaTanpaLeader_defaultAnggotaPertama_tanpaMemori_kosong() {
        // Tulis rooms.json manual ala R1 (tanpa leaderId).
        roomsFile.writeText(
            "[{\"id\":\"room_lama\",\"name\":\"Room Lama\"," +
                "\"members\":[{\"slotId\":\"acc_dhy\",\"role\":\"penulis\"}," +
                "{\"slotId\":\"acc_elio\",\"role\":\"editor\"}]," +
                "\"threadsBySlot\":{\"acc_dhy\":\"local:room_lama\"," +
                "\"acc_elio\":\"local:room_lama\"}," +
                "\"transcript\":[],\"createdAt\":1000,\"updatedAt\":1000," +
                "\"roundStatus\":\"IDLE\"}]",
        )
        val lama = RoomStore(roomsFile).getRoom("room_lama")
        assertNotNull(lama)
        assertNull(lama!!.leaderId)
        assertEquals("acc_dhy", lama.effectiveLeaderId())
        assertEquals("acc_dhy", manager.leaderSlotId(lama))
        assertTrue(manager.listMemories("room_lama").isEmpty())
        assertTrue(manager.listMemoryAudit("room_lama").isEmpty())
        // Ganti leader di room lama tetap jalan + memori tetap kosong.
        assertEquals("acc_elio", manager.setLeader("room_lama", "acc_elio")?.leaderId)
    }

    @Test
    fun deleteRoom_menghapusStateMemori() {
        val room = makeRoom()
        manager.recordMemory(room.id, "Fakta A", now = 1000L)
        assertTrue(manager.deleteRoom(room.id))
        assertTrue(manager.listMemories(room.id).isEmpty())
        assertTrue(manager.listMemoryAudit(room.id).isEmpty())
    }

    // ------------------------------------------------------------------
    // Hook engine: "KEPUTUSAN: ..." hanya dari leader
    // ------------------------------------------------------------------

    /** Pengirim mock (pola RelayEngineTest). */
    private class FakeSender(
        private val replies: Map<String, RelayTurnResult>,
    ) : RelayMemberSender {
        override fun sendTurn(
            slotId: String,
            prompt: String,
            onProgress: ((String) -> Unit)?,
        ): RelayTurnResult = replies[slotId]
            ?: RelayTurnResult.Replied("Balasan dari $slotId")
    }

    @Test
    fun extractDecisionLines_hanyaBarisBerpenanda() {
        val engine = RelayEngine(manager, FakeSender(emptyMap()))
        val lines = engine.extractDecisionLines(
            "Kita lanjut besok.\nKEPUTUSAN: Judul V41 adalah 'Pulang Kampung'.\n" +
                "keputusan: ini huruf kecil tetap kehitung\n" +
                "Bukan keputusan: ini bukan penanda.",
        )
        assertEquals(
            listOf(
                "Judul V41 adalah 'Pulang Kampung'.",
                "ini huruf kecil tetap kehitung",
            ),
            lines,
        )
        assertTrue(engine.extractDecisionLines("Tidak ada penanda.").isEmpty())
    }

    @Test
    fun engine_balasanLeaderDenganPenanda_dicatat_anggotaTidak() {
        val room = makeRoom() // leader = acc_dhy
        val sender = FakeSender(
            mapOf(
                "acc_dhy" to RelayTurnResult.Replied(
                    "Setuju.\nKEPUTUSAN: Judul V41 adalah 'Pulang Kampung'.",
                ),
                "acc_elio" to RelayTurnResult.Replied(
                    "Siap.\nKEPUTUSAN: Editor ganti template.",
                ),
            ),
        )
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(room.id, "Lanjutkan.", maxTurns = 2)
        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        // Hanya keputusan leader yang dicatat; penanda anggota diabaikan.
        val memories = manager.listMemories(room.id)
        assertEquals(1, memories.size)
        assertEquals("Judul V41 adalah 'Pulang Kampung'.", memories.first().text)
        assertTrue(memories.first().isDecision)
        assertEquals("KEPUTUSAN: dari balasan leader", memories.first().source)
    }

    @Test
    fun engine_keputusanTombstone_tidakMembunuhRound() {
        val room = makeRoom()
        val fact = manager.recordMemory(room.id, "Judul V41 adalah 'X'.", now = 1000L)!!
        manager.retractMemory(room.id, fact.id, "Judul diganti", now = 2000L)
        val sender = FakeSender(
            mapOf(
                "acc_dhy" to RelayTurnResult.Replied(
                    "KEPUTUSAN: Judul V41 adalah 'X'.",
                ),
            ),
        )
        val engine = RelayEngine(manager, sender)
        // Round tetap COMPLETED meski pencatatan keputusan ditolak tombstone.
        val result = engine.startRound(room.id, "Lanjutkan.", maxTurns = 1)
        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(1, result.turnsCompleted)
        assertTrue(manager.listMemories(room.id).isEmpty())
    }
}
