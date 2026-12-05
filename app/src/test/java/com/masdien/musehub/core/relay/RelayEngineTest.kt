package com.masdien.musehub.core.relay

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test R2 — RelayEngine (murni JVM: store memakai File temp,
 * pengirim di-mock, tanpa jaringan / tanpa Context Android).
 */
class RelayEngineTest {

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
        file = File.createTempFile("rooms-relay-test", ".json").apply { delete() }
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

    private fun threeMembers() = listOf(
        RelayRoomManager.MemberInput("acc_dhy", "penulis naskah"),
        RelayRoomManager.MemberInput("acc_elio", "editor"),
        RelayRoomManager.MemberInput("acc_myon", "peneliti"),
    )

    private fun makeRoom(members: List<RelayRoomManager.MemberInput> = threeMembers()): RelayRoom.Room =
        manager.createRoom(
            "Sosmed automation", members, identityConfirmed = true,
            leaderSlotId = "acc_dhy",
        )

    /** Pengirim mock: balasan per slot + prompt yang ditangkap. */
    private class FakeSender(
        private val replies: Map<String, RelayTurnResult> = emptyMap(),
        private val defaultReply: (String) -> RelayTurnResult = {
            RelayTurnResult.Replied("Balasan dari $it")
        },
    ) : RelayMemberSender {
        val calls = mutableListOf<String>()
        val prompts = mutableMapOf<String, String>()
        var stopHook: () -> Unit = {}

        override fun sendTurn(
            slotId: String,
            prompt: String,
            onProgress: ((String) -> Unit)?,
        ): RelayTurnResult {
            calls += slotId
            prompts[slotId] = prompt
            stopHook()
            return replies[slotId] ?: defaultReply(slotId)
        }
    }

    // ------------------------------------------------------------------
    // Susun prompt konteks
    // ------------------------------------------------------------------

    @Test
    fun `prompt giliran membawa brief peran riwayat dan pesan admin`() {
        val room = makeRoom()
        manager.appendMessage(room.id, RelayRoom.SENDER_ADMIN, "Ringkasan minggu lalu sudah oke.")
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(room.id, "Lanjutkan rencana konten minggu ini.", maxTurns = 1)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(1, result.turnsCompleted)
        val prompt = sender.prompts.getValue("acc_dhy")
        assertTrue(prompt.contains("Sosmed automation"))
        assertTrue(prompt.contains("penulis naskah"))
        assertTrue(prompt.contains("Ringkasan minggu lalu sudah oke."))
        assertTrue(prompt.contains("Lanjutkan rencana konten minggu ini."))
        assertTrue(prompt.contains("Pesan Admin (ronde 1)"))
        assertTrue(prompt.contains("Dhy Asli"))
    }

    // ------------------------------------------------------------------
    // Round-robin ke semua anggota
    // ------------------------------------------------------------------

    @Test
    fun `round robin semua anggota urut dan transkrip tercatat`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(room.id, "Mulai diskusi.", maxTurns = 3)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(3, result.turnsCompleted)
        assertEquals(listOf("acc_dhy", "acc_elio", "acc_myon"), sender.calls)
        val after = manager.getRoom(room.id)!!
        assertEquals(RelayRoom.RoundStatus.IDLE, after.roundStatus)
        // brief + pesan admin + 3 balasan.
        assertEquals(5, after.transcript.size)
        assertEquals("acc_dhy", after.transcript[2].sender)
        assertEquals("acc_elio", after.transcript[3].sender)
        assertEquals("acc_myon", after.transcript[4].sender)
        assertEquals(1, after.transcript[2].round)
        assertFalse(engine.isRunning)
    }

    @Test
    fun `maxTurns default 10 membatasi giliran`() {
        val room = makeRoom(
            listOf(
                RelayRoomManager.MemberInput("acc_dhy", "penulis"),
                RelayRoomManager.MemberInput("acc_elio", "editor"),
            ),
        )
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(room.id, "Diskusi panjang.")

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(10, result.turnsCompleted)
        assertEquals(10, sender.calls.size)
        assertEquals(5, sender.calls.count { it == "acc_dhy" })
        assertEquals(5, sender.calls.count { it == "acc_elio" })
    }

    // ------------------------------------------------------------------
    // @mention hanya ke satu anggota
    // ------------------------------------------------------------------

    @Test
    fun `mention nama hanya mengirim ke anggota itu`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(
            room.id, "@Elio Asli tolong lanjutkan idenya.", maxTurns = 2,
        )

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(2, result.turnsCompleted)
        assertEquals(listOf("acc_elio", "acc_elio"), sender.calls)
        val after = manager.getRoom(room.id)!!
        assertTrue(after.transcript.filter { it.round == 1 }.all { it.sender != "acc_dhy" })
    }

    @Test
    fun `mention nama depan dan slotId juga dikenali, tanpa mention broadcast ke semua`() {
        val room = makeRoom()
        val engine = RelayEngine(manager, FakeSender())
        val names = manager.detectedNamesFor(room)

        assertEquals(
            listOf("acc_myon"),
            engine.parseMentionTargets("@Myon cek datanya ya.", room, names)
                .map { it.slotId },
        )
        assertEquals(
            listOf("acc_elio"),
            engine.parseMentionTargets("tolong @acc_elio revisi.", room, names)
                .map { it.slotId },
        )
        assertEquals(
            listOf("acc_dhy", "acc_elio", "acc_myon"),
            engine.parseMentionTargets("Halo semua, mulai ya.", room, names)
                .map { it.slotId },
        )
        // Mention yang tidak cocok dengan siapa pun = broadcast.
        assertEquals(
            listOf("acc_dhy", "acc_elio", "acc_myon"),
            engine.parseMentionTargets("@SiapaIni tolong jawab.", room, names)
                .map { it.slotId },
        )
    }

    @Test
    fun `mention nama ambigu (dua anggota bernama sama) jadi broadcast`() {
        // R1c: nama hanya menarget bila UNIK di room. Dua anggota
        // bernama tampil sama -> mention nama itu ambigu -> broadcast.
        detected["acc_elio"] = "Dhy Asli"
        val room = makeRoom()
        val engine = RelayEngine(manager, FakeSender())
        val names = manager.detectedNamesFor(room)
        assertEquals(
            listOf("acc_dhy", "acc_elio", "acc_myon"),
            engine.parseMentionTargets("@Dhy Asli tolong jawab.", room, names)
                .map { it.slotId },
        )
        // Nama depan yang sama di dua anggota juga ambigu.
        detected["acc_elio"] = "Elio Asli"
        detected["acc_myon"] = "Dhy Pratama"
        val names2 = manager.detectedNamesFor(room)
        assertEquals(
            listOf("acc_dhy", "acc_elio", "acc_myon"),
            engine.parseMentionTargets("@Dhy tolong jawab.", room, names2)
                .map { it.slotId },
        )
        // Tapi nama LENGKAP yang unik tetap menarget satu anggota.
        assertEquals(
            listOf("acc_myon"),
            engine.parseMentionTargets("@Dhy Pratama tolong jawab.", room, names2)
                .map { it.slotId },
        )
        // Dan slotId selalu unik — menarget pemiliknya meski namanya sama.
        assertEquals(
            listOf("acc_elio"),
            engine.parseMentionTargets("@acc_elio tolong jawab.", room, names)
                .map { it.slotId },
        )
    }

    @Test
    fun `mention slotId tetap jalan saat nama belum terdeteksi`() {
        // R1c: anggota "Mendeteksi…" tidak punya kandidat nama, tapi
        // mention @slotId tetap menarget pemiliknya (dulu: anggota
        // tanpa nama terdeteksi terlempar dari filter sepenuhnya).
        detected["acc_myon"] = ""
        val room = makeRoom()
        val engine = RelayEngine(manager, FakeSender())
        val names = manager.detectedNamesFor(room)
        assertEquals("Mendeteksi…", RelayRoom.Display.displayName(names["acc_myon"]))
        assertEquals(
            listOf("acc_myon"),
            engine.parseMentionTargets("tolong @acc_myon revisi.", room, names)
                .map { it.slotId },
        )
        // Mention nama yang belum terdeteksi = tidak cocok -> broadcast.
        assertEquals(
            listOf("acc_dhy", "acc_elio", "acc_myon"),
            engine.parseMentionTargets("@Myon cek datanya ya.", room, names)
                .map { it.slotId },
        )
    }

    // ------------------------------------------------------------------
    // Stop round
    // ------------------------------------------------------------------

    @Test
    fun `stopRound menghentikan giliran berikutnya`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        // Berhenti di tengah giliran pertama: giliran itu selesai
        // dan dicatat, giliran berikutnya tidak jalan.
        var stopped = false
        sender.stopHook = {
            if (!stopped) {
                stopped = true
                assertTrue(engine.stopRound(room.id))
            }
        }

        val result = engine.startRound(room.id, "Mulai.", maxTurns = 10)

        assertEquals(RelayRoundOutcome.STOPPED, result.outcome)
        assertEquals(1, result.turnsCompleted)
        assertEquals(listOf("acc_dhy"), sender.calls)
        assertEquals(RelayRoom.RoundStatus.IDLE, manager.getRoom(room.id)!!.roundStatus)
    }

    @Test
    fun `stopRound room lain tidak menghentikan round berjalan`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        assertFalse(engine.stopRound("room_tidak_ada"))
        val result = engine.startRound(room.id, "Mulai.", maxTurns = 1)
        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
    }

    @Test
    fun `round kedua selagi berjalan ditolak ALREADY_RUNNING`() {
        val room = makeRoom()
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val blockingSender = object : RelayMemberSender {
            override fun sendTurn(
                slotId: String, prompt: String, onProgress: ((String) -> Unit)?,
            ): RelayTurnResult {
                entered.countDown()
                gate.await(5, TimeUnit.SECONDS)
                return RelayTurnResult.Replied("ok")
            }
        }
        val engine = RelayEngine(manager, blockingSender)
        var first: RelayRoundResult? = null
        val t = Thread { first = engine.startRound(room.id, "Mulai.", maxTurns = 1) }
        t.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val second = engine.startRound(room.id, "Kedua.", maxTurns = 1)
        assertEquals(RelayRoundOutcome.ALREADY_RUNNING, second.outcome)
        assertEquals(0, second.turnsCompleted)

        gate.countDown()
        t.join(5_000)
        assertEquals(RelayRoundOutcome.COMPLETED, first!!.outcome)
        assertEquals(1, first!!.turnsCompleted)
    }

    // ------------------------------------------------------------------
    // Kegagalan satu anggota tidak menghentikan round
    // ------------------------------------------------------------------

    @Test
    fun `gagal satu anggota dicatat sistem dan round lanjut`() {
        val room = makeRoom()
        val sender = FakeSender(
            replies = mapOf(
                "acc_elio" to RelayTurnResult.Failed("sesi kedaluwarsa"),
            ),
        )
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(room.id, "Mulai diskusi.", maxTurns = 3)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(3, result.turnsCompleted)
        val after = manager.getRoom(room.id)!!
        val systemEntry = after.transcript.first { it.text.startsWith("[Sistem]") }
        assertTrue(systemEntry.text.contains("Elio Asli"))
        assertTrue(systemEntry.text.contains("sesi kedaluwarsa"))
        assertTrue(after.transcript.any { it.sender == "acc_dhy" && it.text.contains("Balasan") })
        assertTrue(after.transcript.any { it.sender == "acc_myon" && it.text.contains("Balasan") })
    }

    @Test
    fun `approval yang ditolak otomatis dicatat di transkrip`() {
        val room = makeRoom(
            listOf(
                RelayRoomManager.MemberInput("acc_dhy", "penulis"),
                RelayRoomManager.MemberInput("acc_elio", "editor"),
            ),
        )
        val sender = FakeSender(
            replies = mapOf(
                "acc_dhy" to RelayTurnResult.ApprovalDenied(
                    summary = "Jalankan perintah shell",
                    partialText = "Saya perlu izin dulu.",
                ),
            ),
        )
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(room.id, "Mulai.", maxTurns = 2)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val after = manager.getRoom(room.id)!!
        assertTrue(after.transcript.any { it.sender == "acc_dhy" && it.text == "Saya perlu izin dulu." })
        val systemEntry = after.transcript.first { it.text.startsWith("[Sistem]") }
        assertTrue(systemEntry.text.contains("Jalankan perintah shell"))
        assertTrue(systemEntry.text.contains("ditolak otomatis"))
    }

    // ------------------------------------------------------------------
    // Rollover memakai ringkasan
    // ------------------------------------------------------------------

    @Test
    fun `transkrip panjang memakai ringkasan rollover bukan riwayat penuh`() {
        val room = makeRoom()
        // Isi transkrip sampai melewati batas konteks (12.000 karakter).
        // Entri AWAL membawa penanda unik; entri AKHIR tetap ikut.
        repeat(50) { i ->
            val marker = if (i == 0) "PESAN-LAMA-UNIK-123" else "pesan lama $i"
            manager.appendMessage(
                room.id, if (i % 2 == 0) "acc_dhy" else "acc_elio",
                "$marker " + "x".repeat(280),
            )
        }
        val roomLong = manager.getRoom(room.id)!!
        assertTrue(RelayEngine(manager, FakeSender()).needsRollover(roomLong))

        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(room.id, "Lanjut setelah panjang.", maxTurns = 1)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val prompt = sender.prompts.getValue("acc_dhy")
        assertTrue(prompt.contains("Ringkasan room"))
        assertTrue(prompt.contains("lanjutan setelah rollover"))
        assertFalse(prompt.contains("PESAN-LAMA-UNIK-123"))
    }

    @Test
    fun `startRound room tidak ada mengembalikan ROOM_NOT_FOUND`() {
        val engine = RelayEngine(manager, FakeSender())
        val result = engine.startRound("room_tidak_ada", "Halo.", maxTurns = 1)
        assertEquals(RelayRoundOutcome.ROOM_NOT_FOUND, result.outcome)
        assertEquals(0, result.turnsCompleted)
        assertFalse(engine.isRunning)
    }

    @Test
    fun `jumlah giliran dihitung dari nomor ronde terakhir`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val first = engine.startRound(room.id, "Ronde satu.", maxTurns = 1)
        val second = engine.startRound(room.id, "Ronde dua.", maxTurns = 1)
        assertEquals(1, first.roundNumber)
        assertEquals(2, second.roundNumber)
        val prompts = sender.prompts.getValue("acc_dhy")
        assertTrue(prompts.contains("Pesan Admin (ronde 2)"))
    }
}
