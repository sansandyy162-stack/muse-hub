package com.masdien.musehub.core.relay

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test R1b/R2b — store memori room (murni JVM: store memakai
 * File temp, bukan Context Android).
 *
 * v1.0.13: memori room TIDAK LAGI dibaca/ditulis oleh
 * [RelayRoomManager] maupun [RelayEngine] (tanpa leader, tanpa
 * recall, tanpa penanda "KEPUTUSAN:"). Kelas [RoomMemory] /
 * [RoomMemoryStore] sendiri DIBIARKAN apa adanya di repo — file
 * `relay/memories.json` yang sudah ada di disk tidak dihapus dan
 * tidak dibaca — dan test ini mengunci perilaku store-nya secara
 * langsung (bukan lewat manager), supaya store yang menganggur ini
 * tetap terbukti benar bila suatu saat dipakai lagi.
 */
class RoomMemoryTest {

    private lateinit var memoriesFile: File
    private lateinit var memoryStore: RoomMemoryStore

    @Before
    fun setUp() {
        memoriesFile = File.createTempFile("memories-test", ".json").apply { delete() }
        memoryStore = RoomMemoryStore(memoriesFile)
    }

    @After
    fun tearDown() {
        memoriesFile.delete()
        File(memoriesFile.parentFile, "${memoriesFile.name}.tmp").delete()
    }

    private fun fact(
        id: String = RoomMemory.newFactId(),
        text: String,
        createdAt: Long = 1000L,
        category: RoomMemory.MemoryCategory = RoomMemory.MemoryCategory.FACT,
    ) = RoomMemory.Fact(
        id = id,
        text = text,
        category = category,
        createdAt = createdAt,
        reviewDate = RoomMemory.defaultReviewDate(createdAt),
    )

    private fun audit(
        roomId: String,
        memoryId: String?,
        timestamp: Long = 1000L,
        action: RoomMemory.AuditAction = RoomMemory.AuditAction.CREATED,
    ) = RoomMemory.AuditEntry(
        id = RoomMemory.newAuditId(),
        roomId = roomId,
        memoryId = memoryId,
        timestamp = timestamp,
        action = action,
        actor = "admin",
        detail = "test",
    )

    // ------------------------------------------------------------------
    // Simpan / baca fakta + audit
    // ------------------------------------------------------------------

    @Test
    fun saveMemory_tersimpan_danTerbacaUlang_denganAudit() {
        val f = fact(text = "Template caption memakai Montserrat Bold")
        assertTrue(memoryStore.saveMemory("room_1", f, audit("room_1", f.id)))
        assertEquals(1, memoryStore.listMemories("room_1").size)
        assertEquals(f, memoryStore.getMemory("room_1", f.id))
        // Baca ulang lewat store baru di file yang sama.
        assertEquals(1, RoomMemoryStore(memoriesFile).listMemories("room_1").size)
        assertEquals(f, RoomMemoryStore(memoriesFile).getMemory("room_1", f.id))
        // Audit tercatat urut.
        val auditLog = memoryStore.listAudit("room_1")
        assertEquals(1, auditLog.size)
        assertEquals(RoomMemory.AuditAction.CREATED, auditLog.first().action)
    }

    @Test
    fun listMemories_hanyaAktif_kecualiMintaRetracted() {
        val a = fact(text = "Fakta A", createdAt = 1000L)
        val b = fact(text = "Fakta B", createdAt = 2000L)
        memoryStore.saveMemory("room_1", a, audit("room_1", a.id, timestamp = 1000L))
        memoryStore.saveMemory("room_1", b, audit("room_1", b.id, timestamp = 2000L))
        // Retract A: simpan ulang sebagai tombstone.
        val retracted = a.copy(retractedAt = 3000L, retractReason = "Ternyata salah")
        memoryStore.saveMemory(
            "room_1", retracted,
            audit("room_1", a.id, timestamp = 3000L, action = RoomMemory.AuditAction.RETRACTED),
        )
        assertEquals(1, memoryStore.listMemories("room_1").size)
        assertEquals("Fakta B", memoryStore.listMemories("room_1").first().text)
        val all = memoryStore.listMemories("room_1", includeRetracted = true)
        assertEquals(2, all.size)
        val tombstone = all.first { it.id == a.id }
        assertTrue(tombstone.isRetracted)
        assertEquals(3000L, tombstone.retractedAt)
        assertEquals("Ternyata salah", tombstone.retractReason)
    }

    @Test
    fun findRetracted_mencocokkanTeksDanKategoriYangSamaPersis() {
        val f = fact(text = "Harga kopi Rp 15.000", createdAt = 1000L)
        memoryStore.saveMemory("room_1", f, audit("room_1", f.id))
        val retracted = f.copy(retractedAt = 2000L, retractReason = "Harga lama, sudah naik")
        memoryStore.saveMemory("room_1", retracted, audit("room_1", f.id, timestamp = 2000L))
        // Teks sama persis (setelah normalisasi) + kategori sama -> ketemu.
        val found = memoryStore.findRetracted(
            "room_1",
            RoomMemory.normalizeText("harga kopi rp 15.000."),
            RoomMemory.MemoryCategory.FACT,
        )
        assertNotNull(found)
        assertEquals("Harga lama, sudah naik", found?.retractReason)
        // Kategori beda -> tidak ketemu (tombstone per kategori).
        assertNull(
            memoryStore.findRetracted(
                "room_1",
                RoomMemory.normalizeText("harga kopi rp 15.000."),
                RoomMemory.MemoryCategory.RULE,
            ),
        )
        // Room lain -> tidak ketemu.
        assertNull(
            memoryStore.findRetracted(
                "room_lain",
                RoomMemory.normalizeText("harga kopi rp 15.000."),
                RoomMemory.MemoryCategory.FACT,
            ),
        )
    }

    @Test
    fun deleteRoomState_menghapusMemoriDanAuditRoomItuSaja() {
        val a = fact(text = "Fakta A")
        val b = fact(text = "Fakta B")
        memoryStore.saveMemory("room_1", a, audit("room_1", a.id))
        memoryStore.saveMemory("room_2", b, audit("room_2", b.id))
        assertTrue(memoryStore.deleteRoomState("room_1"))
        assertTrue(memoryStore.listMemories("room_1").isEmpty())
        assertTrue(memoryStore.listAudit("room_1").isEmpty())
        assertEquals(1, memoryStore.listMemories("room_2").size)
        assertFalse(memoryStore.deleteRoomState("room_1"))
    }

    @Test
    fun fileRusak_tidakCrash_stateKosong() {
        memoriesFile.writeText("{ ini bukan json ][[[")
        assertTrue(RoomMemoryStore(memoriesFile).listMemories("room_1").isEmpty())
        assertNull(RoomMemoryStore(memoriesFile).getMemory("room_1", "mem_x"))
        // Setelah rusak, tulis baru tetap bisa (store pulih).
        val f = fact(text = "Pulih")
        assertTrue(memoryStore.saveMemory("room_1", f, audit("room_1", f.id)))
        assertEquals(1, RoomMemoryStore(memoriesFile).listMemories("room_1").size)
    }
}
