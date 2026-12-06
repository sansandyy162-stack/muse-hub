package com.masdien.musehub.core.relay

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test hapus room (v1.0.14 — murni JVM: store memakai File temp,
 * pengirim di-mock, tanpa jaringan / tanpa Context Android).
 *
 * Mengunci tiga perilaku:
 * (a) hapus room menghilangkan room + state memorinya;
 * (b) hapus room yang round-nya sedang berjalan menghentikan round
 *     dulu (stop diminta SEBELUM room hilang dari store);
 * (c) hapus satu room tidak mengganggu room lain (room + memorinya
 *     tetap utuh).
 */
class RoomDeletionTest {

    private lateinit var roomsFile: File
    private lateinit var memoriesFile: File
    private lateinit var store: RoomStore
    private lateinit var memoryStore: RoomMemoryStore
    private lateinit var manager: RelayRoomManager

    /** Slot yang "login" di test ini. */
    private val loggedIn = setOf("acc_dhy", "acc_elio", "acc_myon")

    /** Nama terdeteksi live per slot (R4b). */
    private val detected = mutableMapOf(
        "acc_dhy" to "Dhy Asli",
        "acc_elio" to "Elio Asli",
        "acc_myon" to "Myon Asli",
    )

    @Before
    fun setUp() {
        roomsFile = File.createTempFile("rooms-delete-test", ".json").apply { delete() }
        memoriesFile = File.createTempFile("memories-delete-test", ".json").apply { delete() }
        store = RoomStore(roomsFile)
        memoryStore = RoomMemoryStore(memoriesFile)
        manager = RelayRoomManager(
            store = store,
            eligibleSlotIds = { loggedIn },
            detectedNameFor = { detected[it] ?: "" },
            isKnownSlot = { it in loggedIn + "acc_04" },
        )
    }

    @After
    fun tearDown() {
        roomsFile.delete()
        File(roomsFile.parentFile, "${roomsFile.name}.tmp").delete()
        memoriesFile.delete()
        File(memoriesFile.parentFile, "${memoriesFile.name}.tmp").delete()
    }

    private fun fact(text: String) = RoomMemory.Fact(
        id = RoomMemory.newFactId(),
        text = text,
        category = RoomMemory.MemoryCategory.FACT,
        createdAt = 1000L,
        reviewDate = RoomMemory.defaultReviewDate(1000L),
    )

    private fun audit(roomId: String, memoryId: String?) = RoomMemory.AuditEntry(
        id = RoomMemory.newAuditId(),
        roomId = roomId,
        memoryId = memoryId,
        action = RoomMemory.AuditAction.CREATED,
        actor = "test",
        timestamp = 1000L,
        detail = "test",
    )

    private fun deletion(stopRound: (String) -> Boolean = { false }) =
        RelayRoomDeletion(store, memoryStore, stopRound)

    // ------------------------------------------------------------------
    // (a) Hapus room menghilangkan room + memorinya
    // ------------------------------------------------------------------

    @Test
    fun `deleteRoom_menghapusRoomDanMemorinya`() {
        val room = manager.createRoom("Room Hapus", identityConfirmed = true)
        val f = fact("Keputusan: pakai hook ini.")
        assertTrue(memoryStore.saveMemory(room.id, f, audit(room.id, f.id)))
        assertEquals(1, memoryStore.listMemories(room.id).size)

        assertTrue(deletion().deleteRoom(room.id))

        assertNull(store.getRoom(room.id))
        assertTrue(store.listRooms().isEmpty())
        assertTrue(memoryStore.listMemories(room.id).isEmpty())
        assertTrue(memoryStore.listAudit(room.id).isEmpty())
        // File rooms.json tidak lagi memuat nama room yang dihapus.
        assertFalse(roomsFile.readText().contains("Room Hapus"))
        // Hapus kedua kali = false (room sudah tidak ada).
        assertFalse(deletion().deleteRoom(room.id))
    }

    // ------------------------------------------------------------------
    // (c) Hapus satu room tidak mengganggu room lain
    // ------------------------------------------------------------------

    @Test
    fun `deleteRoom_roomLainTetapUtuh`() {
        val keep = manager.createRoom("Room Tetap", identityConfirmed = true)
        val drop = manager.createRoom("Room Buang", identityConfirmed = true)
        manager.appendMessage(keep.id, RelayRoom.SENDER_ADMIN, "Pesan penting room tetap.")
        val keepFact = fact("Fakta room tetap.")
        val dropFact = fact("Fakta room buang.")
        assertTrue(memoryStore.saveMemory(keep.id, keepFact, audit(keep.id, keepFact.id)))
        assertTrue(memoryStore.saveMemory(drop.id, dropFact, audit(drop.id, dropFact.id)))

        assertTrue(deletion().deleteRoom(drop.id))

        // Room lain: room + transkrip + memori + audit tetap utuh.
        val kept = store.getRoom(keep.id)
        assertEquals(keep.id, kept?.id)
        assertEquals("Room Tetap", kept?.name)
        assertTrue(kept?.transcript?.any { it.text == "Pesan penting room tetap." } == true)
        assertEquals(listOf(keepFact), memoryStore.listMemories(keep.id))
        assertEquals(1, memoryStore.listAudit(keep.id).size)
        // File bersama memories.json masih memuat room yang dipertahankan.
        assertTrue(memoriesFile.readText().contains(keep.id))
        assertFalse(memoriesFile.readText().contains(drop.id))
        assertEquals(listOf(keep.id), store.listRooms().map { it.id })
    }

    // ------------------------------------------------------------------
    // (b) Hapus room yang round-nya berjalan: stop dulu, baru hapus
    // ------------------------------------------------------------------

    @Test
    fun `deleteRoom_roundBerjalan_stopDuluBaruHapus`() {
        val room = manager.createRoom("Room Round", identityConfirmed = true)
        val keep = manager.createRoom("Room Lain", identityConfirmed = true)

        // Pengirim yang nge-blok di giliran pertama sampai dilepas —
        // round benar-benar sedang berjalan saat delete dipanggil.
        val turnStarted = CountDownLatch(1)
        val releaseTurn = CountDownLatch(1)
        val sender = object : RelayMemberSender {
            override fun sendTurn(
                slotId: String,
                prompt: String,
                onProgress: ((String) -> Unit)?,
            ): RelayTurnResult {
                turnStarted.countDown()
                releaseTurn.await(30, TimeUnit.SECONDS)
                return RelayTurnResult.Replied("Balasan dari $slotId")
            }
        }
        val engine = RelayEngine(manager, sender)

        var roundResult: RelayRoundResult? = null
        val roundThread = Thread {
            roundResult = engine.startRound(room.id, "Mulai.", maxTurns = 1)
        }.apply { name = "test-round-thread" }
        roundThread.start()
        assertTrue(turnStarted.await(10, TimeUnit.SECONDS))
        assertTrue(engine.isRunning)

        // Stop HARUS diminta selagi room masih ada di store (urutan:
        // stop dulu, baru hapus) — dicatat lewat hook stopRound.
        val stopSawRoomInStore = AtomicBoolean(false)
        val stopCalled = AtomicBoolean(false)
        val result = deletion(stopRound = { roomId ->
            stopCalled.set(true)
            stopSawRoomInStore.set(store.getRoom(roomId) != null)
            engine.stopRound(roomId)
        }).deleteRoom(room.id)

        assertTrue(result)
        assertTrue(stopCalled.get())
        assertTrue(stopSawRoomInStore.get())
        assertNull(store.getRoom(room.id))
        // Room lain tidak tersentuh.
        assertEquals(keep.id, store.getRoom(keep.id)?.id)

        // Lepas giliran yang nge-blok; round harus selesai tanpa crash
        // dan tanpa menghidupkan lagi room yang sudah dihapus.
        releaseTurn.countDown()
        roundThread.join(15_000)
        assertFalse(roundThread.isAlive)
        assertEquals(RelayRoundOutcome.ROOM_NOT_FOUND, roundResult?.outcome)
        assertNull(store.getRoom(room.id))
        assertFalse(engine.isRunning)
    }

    // ------------------------------------------------------------------
    // Tanpa memori store: hapus tetap jalan (store saja)
    // ------------------------------------------------------------------

    @Test
    fun `deleteRoom_tanpaMemoryStore_tetapMenghapusRoom`() {
        val room = manager.createRoom("Room Saja", identityConfirmed = true)
        val d = RelayRoomDeletion(store, memoryStore = null)
        assertTrue(d.deleteRoom(room.id))
        assertNull(store.getRoom(room.id))
    }
}
