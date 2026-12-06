package com.masdien.musehub.core.relay

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test v1.0.19 — antrean pesan (hapus pembatasan kirim).
 * Murni JVM: store memakai File temp, pengirim di-mock, tanpa
 * jaringan / tanpa Context Android.
 *
 * Yang diuji (sesuai tugas):
 * (a) kirim saat round berjalan diterima + langsung tampil di transkrip;
 * (b) pesan antrean memicu round baru setelah round berjalan selesai;
 * (c) beberapa pesan antrean dijawab berurutan (FIFO);
 * (d) antrean bertahan melewati restart (persistensi);
 * (e) tombol kirim tidak pernah nonaktif karena status round
 *     (di RoomDisplayTest — sendState hanya soal isi pesan).
 */
class MessageQueueTest {

    private lateinit var file: File
    private lateinit var store: RoomStore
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
        file = File.createTempFile("rooms-queue-test", ".json").apply { delete() }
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

    /** Room auto-anggota (v1.0.13): ketiga akun login jadi anggota. */
    private fun makeRoom(name: String = "Sosmed automation"): RelayRoom.Room =
        manager.createRoom(name, identityConfirmed = true)

    /** Pengirim mock: balasan per slot + urutan pesan admin yang dijawab. */
    private class FakeSender : RelayMemberSender {
        /** (slotId, penanda pesan admin) per panggilan, urut waktu. */
        val calls = mutableListOf<Pair<String, String>>()
        var stopHook: () -> Unit = {}

        override fun sendTurn(
            slotId: String,
            prompt: String,
            onProgress: ((String) -> Unit)?,
        ): RelayTurnResult {
            // Pesan admin selalu ada verbatim di prompt setelah
            // "Pesan Admin (ronde N):" — pakai itu sebagai penanda
            // urutan round (bukan isi balasan).
            val marker = prompt
                .substringAfter("Pesan Admin (ronde ")
                .substringAfter("):\n", "")
                .substringBefore("\n\nBalas sebagai")
                .trim()
            synchronized(calls) { calls += slotId to marker }
            stopHook()
            return RelayTurnResult.Replied("Balasan dari $slotId untuk [$marker]")
        }
    }

    // ------------------------------------------------------------------
    // (a) kirim langsung tampil + masuk antrean
    // ------------------------------------------------------------------

    @Test
    fun `sendAdminMessage_masukTranskripDanAntrean_sekaligus`() {
        val room = makeRoom()
        val before = manager.getRoom(room.id)!!.transcript.size

        val after = manager.sendAdminMessage(room.id, "Halo semua, lanjut ya.")
        assertNotNull(after)
        // Langsung tampil di transkrip sebagai bubble admin.
        assertEquals(before + 1, after!!.transcript.size)
        val entry = after.transcript.last()
        assertTrue(entry.isAdmin)
        assertEquals("Halo semua, lanjut ya.", entry.text)
        // Dan langsung masuk antrean.
        assertEquals(1, after.pendingMessages.size)
        assertEquals("Halo semua, lanjut ya.", after.pendingMessages[0].text)
        assertTrue(manager.hasPending(room.id))
        assertTrue(manager.hasAnyPending())
    }

    @Test
    fun `sendAdminMessage_pesanKosongDitolak_roomTidakAdaNull`() {
        val room = makeRoom()
        try {
            manager.sendAdminMessage(room.id, "   ")
            error("seharusnya ditolak")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("kosong"))
        }
        assertNull(manager.sendAdminMessage("room_tidak_ada", "Halo."))
        assertFalse(manager.hasPending(room.id))
        assertFalse(manager.hasAnyPending())
    }

    // ------------------------------------------------------------------
    // (d) persistensi antrean
    // ------------------------------------------------------------------

    @Test
    fun `antrean_persisten_lewatBacaUlangStore_danJsonRoundTrip`() {
        val room = makeRoom()
        manager.sendAdminMessage(room.id, "Pesan satu.", now = 1000L)
        manager.sendAdminMessage(room.id, "Pesan dua.", now = 2000L)

        // Baca ulang dari instance store BARU di file yang sama
        // (simulasi restart aplikasi): antrean tetap ada, urut.
        val freshStore = RoomStore(file)
        val fresh = freshStore.getRoom(room.id)!!
        assertEquals(
            listOf("Pesan satu.", "Pesan dua."),
            fresh.pendingMessages.map { it.text },
        )
        assertEquals(1000L, fresh.pendingMessages[0].queuedAt)
        assertEquals(2000L, fresh.pendingMessages[1].queuedAt)

        // JSON round-trip murni juga menjaga antrean.
        val roundTripped = RelayRoom.Room.fromJson(fresh.toJson())!!
        assertEquals(
            listOf("Pesan satu.", "Pesan dua."),
            roundTripped.pendingMessages.map { it.text },
        )

        // Room lama tanpa kunci pendingMessages dibaca antrean kosong.
        val legacy = org.json.JSONObject(
            """{"id":"room_lama","name":"Lama","members":[{"slotId":"acc_dhy"},{"slotId":"acc_elio"}],"createdAt":1,"updatedAt":1}""",
        )
        assertEquals(emptyList<RelayRoom.PendingMessage>(), RelayRoom.Room.fromJson(legacy)!!.pendingMessages)
    }

    // ------------------------------------------------------------------
    // (b)+(c) drain FIFO — berurutan, lintas room, tanpa duplikat
    // ------------------------------------------------------------------

    @Test
    fun `drain_fifo_berurutan_lintasRoom_tanpaDuplikatPesanAdmin`() {
        val roomA = makeRoom("Room A")
        val roomB = makeRoom("Room B")
        // Antre 3 pesan: A-1 (t=1000), B-1 (t=2000), A-2 (t=3000).
        manager.sendAdminMessage(roomA.id, "PESAN-SATU", now = 1000L)
        manager.sendAdminMessage(roomB.id, "PESAN-DUA", now = 2000L)
        manager.sendAdminMessage(roomA.id, "PESAN-TIGA", now = 3000L)

        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val drainer = MessageQueueDrainer(manager, engine)

        val rounds = drainer.drain()
        assertEquals(3, rounds)

        // Urutan round = urutan antrean (tertua dulu, lintas room).
        val markers = sender.calls.map { it.second }.distinct()
        assertEquals(
            listOf("PESAN-SATU", "PESAN-DUA", "PESAN-TIGA"),
            markers,
        )
        // Antrean habis di semua room.
        assertFalse(manager.hasAnyPending())
        assertEquals(emptyList<RelayRoom.PendingMessage>(), manager.getRoom(roomA.id)!!.pendingMessages)
        assertEquals(emptyList<RelayRoom.PendingMessage>(), manager.getRoom(roomB.id)!!.pendingMessages)
        // Tiap pesan admin tampil TEPAT SATU KALI di transkrip
        // (dicatat saat kirim, TIDAK dicatat lagi saat round jalan).
        val transcriptA = manager.getRoom(roomA.id)!!.transcript
        assertEquals(1, transcriptA.count { it.isAdmin && it.text == "PESAN-SATU" })
        assertEquals(1, transcriptA.count { it.isAdmin && it.text == "PESAN-TIGA" })
        val transcriptB = manager.getRoom(roomB.id)!!.transcript
        assertEquals(1, transcriptB.count { it.isAdmin && it.text == "PESAN-DUA" })
        // Dan tiap round benar-benar dijawab (3 balasan per round).
        assertEquals(3, transcriptA.count { !it.isAdmin && it.text.contains("PESAN-SATU") })
        assertEquals(3, transcriptA.count { !it.isAdmin && it.text.contains("PESAN-TIGA") })
        assertEquals(3, transcriptB.count { !it.isAdmin && it.text.contains("PESAN-DUA") })
    }

    @Test
    fun `drain_antreanKosong_tidakMenjalankanRound`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val drainer = MessageQueueDrainer(manager, engine)

        assertEquals(0, drainer.drain())
        assertTrue(sender.calls.isEmpty())
        assertEquals(RelayRoom.RoundStatus.IDLE, manager.getRoom(room.id)!!.roundStatus)
    }

    @Test
    fun `drain_roomDihapus_lanjutKeAntreanRoomLain`() {
        val roomA = makeRoom("Room A")
        val roomB = makeRoom("Room B")
        manager.sendAdminMessage(roomA.id, "PESAN-A", now = 1000L)
        manager.sendAdminMessage(roomB.id, "PESAN-B", now = 2000L)
        // Room A dihapus sebelum antreannya diproses.
        assertTrue(manager.deleteRoom(roomA.id))

        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val drainer = MessageQueueDrainer(manager, engine)

        val rounds = drainer.drain()
        assertEquals(1, rounds)
        // Hanya pesan room B yang dijawab; tidak crash.
        assertEquals(listOf("PESAN-B"), sender.calls.map { it.second }.distinct())
        assertFalse(manager.hasAnyPending())
    }

    @Test
    fun `drain_roundSedangBerjalan_pesanDikembalikanKeDepanAntrean`() {
        val room = makeRoom()
        manager.sendAdminMessage(room.id, "PESAN-ANTRE", now = 1000L)

        // Round pertama jalan di thread lain dan menahan gilirannya
        // (sender memblokir sampai latch dilepas).
        val gate = CountDownLatch(1)
        val blockingSender = object : RelayMemberSender {
            override fun sendTurn(
                slotId: String,
                prompt: String,
                onProgress: ((String) -> Unit)?,
            ): RelayTurnResult {
                assertTrue(gate.await(10, TimeUnit.SECONDS))
                return RelayTurnResult.Replied("Balasan dari $slotId")
            }
        }
        val engine = RelayEngine(manager, blockingSender)
        val roundThread = Thread {
            engine.startRound(room.id, "PESAN-JALAN")
        }.apply { start() }
        // Tunggu sampai round benar-benar berjalan.
        var waited = 0
        while (!engine.isRunning && waited < 100) {
            Thread.sleep(50)
            waited++
        }
        assertTrue(engine.isRunning)

        // Penguras yang datang belakangan mendapati round berjalan:
        // pesan TIDAK hilang — dikembalikan ke depan antrean.
        val drainer = MessageQueueDrainer(manager, engine)
        assertEquals(0, drainer.drain())
        val queued = manager.getRoom(room.id)!!.pendingMessages
        assertEquals(listOf("PESAN-ANTRE"), queued.map { it.text })

        gate.countDown()
        roundThread.join(10_000)
        assertFalse(roundThread.isAlive)
        // Begitu round selesai, antrean bisa dikuras normal.
        assertEquals(1, drainer.drain())
        assertFalse(manager.hasAnyPending())
    }

    @Test
    fun `drain_roundDihentikan_sisakanAntrean_berikutnya`() {
        val room = makeRoom()
        manager.sendAdminMessage(room.id, "PESAN-BERHENTI", now = 1000L)
        manager.sendAdminMessage(room.id, "PESAN-SISA", now = 2000L)

        // Jebakan deterministik untuk STOPPED: detectedNameFor
        // diblokir saat startRound menghitung sasaran (sebelum
        // pemeriksaan stopRequested) — lalu stopRound dipanggil dari
        // thread utama, baru latch dilepas. Round berhenti dengan
        // 0 giliran (STOPPED), bukan COMPLETED.
        val blockGate = CountDownLatch(1)
        val blocking = AtomicBoolean(false)
        val detectedBlocking = mutableMapOf<String, String>().apply { putAll(detected) }
        val managerBlocking = RelayRoomManager(
            store = store,
            eligibleSlotIds = { loggedIn },
            detectedNameFor = { slotId ->
                if (blocking.get()) {
                    assertTrue(blockGate.await(10, TimeUnit.SECONDS))
                }
                detectedBlocking[slotId] ?: ""
            },
            isKnownSlot = { it in loggedIn + "acc_04" },
        )
        val sender = FakeSender()
        val engine = RelayEngine(managerBlocking, sender)
        val drainer = MessageQueueDrainer(managerBlocking, engine)

        blocking.set(true)
        val drainThread = Thread { drainer.drain() }.apply { start() }
        // Tunggu sampai round masuk jendela blokir.
        var waited = 0
        while (!engine.isRunning && waited < 100) {
            Thread.sleep(50)
            waited++
        }
        assertTrue(engine.isRunning)
        assertTrue(engine.stopRound(room.id))
        blockGate.countDown()
        drainThread.join(10_000)
        assertFalse(drainThread.isAlive)
        blocking.set(false)

        // Pesan pertama sudah terambil dari antrean dan round-nya
        // dihentikan user: pesan itu TIDAK dikembalikan (user yang
        // menekan Berhenti — jangan langsung dijawab lagi), tapi
        // antrean BERIKUTNYA tetap utuh dan TIDAK ikut terbuang.
        val remaining = manager.getRoom(room.id)!!.pendingMessages
        assertEquals(listOf("PESAN-SISA"), remaining.map { it.text })
        // Pesan pertama tetap ada di transkrip (tercatat saat kirim),
        // hanya saja tanpa balasan — tidak hilang.
        val transcript = manager.getRoom(room.id)!!.transcript
        assertTrue(transcript.any { it.isAdmin && it.text == "PESAN-BERHENTI" })
        assertFalse(sender.calls.any { it.second == "PESAN-BERHENTI" })
        assertFalse(sender.calls.any { it.second == "PESAN-SISA" })
    }

    // ------------------------------------------------------------------
    // v1.0.20 — balasan lewat antrean (drainer meneruskan sasaran)
    // ------------------------------------------------------------------

    @Test
    fun `drainer_balasanHanyaDijawabAgenYangDibalas`() {
        val room = makeRoom()
        // Dhy (acc_dhy) menjawab dulu (round langsung).
        val firstEngine = RelayEngine(manager, FakeSender())
        firstEngine.startRound(room.id, "Halo semua.", maxTurns = 3)
        val dhyEntry = manager.getRoom(room.id)!!.transcript
            .first { it.sender == "acc_dhy" }
        // Admin membalas jawaban Dhy — masuk antrean, lalu dikuras.
        manager.sendAdminMessage(
            room.id, "Jelaskan lagi.",
            replyToId = dhyEntry.id,
            replyToSlotId = "acc_dhy",
            replyToText = dhyEntry.text.take(200),
        )
        val drainerSender = FakeSender()
        val drainer = MessageQueueDrainer(
            manager, RelayEngine(manager, drainerSender),
        )
        assertEquals(1, drainer.drain())
        // Hanya Dhy yang dipanggil untuk balasan itu.
        assertEquals(listOf("acc_dhy" to "Jelaskan lagi."), drainerSender.calls)
    }

    @Test
    fun `drainer_balasanKePesanAdmin_broadcastSepertiBiasa`() {
        val room = makeRoom()
        // Balasan ke pesan admin (replyToSlotId null) = broadcast.
        manager.sendAdminMessage(
            room.id, "Lanjutkan.",
            replyToId = "msg_admin_lama",
            replyToSlotId = null,
            replyToText = "Halo semua.",
        )
        val drainerSender = FakeSender()
        val drainer = MessageQueueDrainer(
            manager, RelayEngine(manager, drainerSender),
        )
        assertEquals(1, drainer.drain())
        assertEquals(
            setOf("acc_dhy", "acc_elio", "acc_myon"),
            drainerSender.calls.map { it.first }.toSet(),
        )
    }
}
