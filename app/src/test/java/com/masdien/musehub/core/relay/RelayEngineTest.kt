package com.masdien.musehub.core.relay

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test R2 — RelayEngine (murni JVM: store memakai File temp,
 * pengirim di-mock, tanpa jaringan / tanpa Context Android).
 *
 * v1.0.13: satu round = SATU SIARAN PARALEL — semua anggota sasaran
 * dihubungi sekaligus (satu thread per anggota), satu balasan per
 * anggota per round. Tidak ada lagi round-robin berurutan.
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

    /** Room auto-anggota (v1.0.13): ketiga akun login jadi anggota. */
    private fun makeRoom(): RelayRoom.Room =
        manager.createRoom("Sosmed automation", identityConfirmed = true)

    /** Pengirim mock: balasan per slot + prompt yang ditangkap. */
    private class FakeSender(
        private val replies: Map<String, RelayTurnResult> = emptyMap(),
        private val defaultReply: (String) -> RelayTurnResult = {
            RelayTurnResult.Replied("Balasan dari $it")
        },
        /** Slot yang sendTurn-nya MELEMPAR (simulasi crash di pengirim). */
        private val throwing: Set<String> = emptySet(),
    ) : RelayMemberSender {
        val calls = mutableListOf<String>()
        val prompts = mutableMapOf<String, String>()
        var stopHook: () -> Unit = {}

        override fun sendTurn(
            slotId: String,
            prompt: String,
            onProgress: ((String) -> Unit)?,
        ): RelayTurnResult {
            synchronized(calls) { calls += slotId }
            synchronized(prompts) { prompts[slotId] = prompt }
            stopHook()
            if (slotId in throwing) throw RuntimeException("boom-$slotId")
            return replies[slotId] ?: defaultReply(slotId)
        }
    }

    // ------------------------------------------------------------------
    // Susun prompt konteks (peran admin + topik, v1.0.18)
    // ------------------------------------------------------------------

    @Test
    fun `prompt giliran membawa peran admin topik riwayat dan pesan admin`() {
        val room = manager.createRoom(
            "Sosmed automation", identityConfirmed = true,
            roles = mapOf("acc_dhy" to "penulis naskah"),
            topic = "Rencana konten minggu ini",
        )
        manager.appendMessage(room.id, RelayRoom.SENDER_ADMIN, "Ringkasan minggu lalu sudah oke.")
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(room.id, "Lanjutkan rencana konten minggu ini.", maxTurns = 1)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(1, result.turnsCompleted)
        val prompt = sender.prompts.getValue("acc_dhy")
        assertTrue(prompt.contains("Sosmed automation"))
        // Peran acc_dhy = peran yang ditentukan admin.
        assertTrue(prompt.contains("Peranmu: penulis naskah"))
        assertTrue(prompt.contains("Rencana konten minggu ini"))
        assertTrue(prompt.contains("Ringkasan minggu lalu sudah oke."))
        assertTrue(prompt.contains("Lanjutkan rencana konten minggu ini."))
        assertTrue(prompt.contains("Pesan Admin (ronde 1)"))
        assertTrue(prompt.contains("Dhy Asli"))
        // v1.0.18: tidak ada lagi "Domainmu:" / tebakan dari nama.
        assertFalse(prompt.contains("Domainmu:"))
        // v1.0.13: tidak ada lagi recall memori / instruksi KEPUTUSAN:.
        assertFalse(prompt.contains("Memori room"))
        assertFalse(prompt.contains("KEPUTUSAN:"))
    }

    @Test
    fun `prompt giliran tanpa peran jadi generik tanpa tebakan nama`() {
        // Room tanpa peran + tanpa topik: prompt generik — nama
        // "Dhy Asli" TIDAK berubah jadi peran apa pun.
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(room.id, "Halo semua.", maxTurns = 1)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val prompt = sender.prompts.getValue("acc_dhy")
        assertTrue(prompt.contains("belum punya peran tetap"))
        assertFalse(prompt.contains("Domainmu:"))
        assertFalse(prompt.contains("Peranmu:"))
    }

    // ------------------------------------------------------------------
    // v1.0.19 — pesan admin yang sudah dicatat (jalan antrean)
    // ------------------------------------------------------------------

    @Test
    fun `startRound_recordAdminMessageFalse_tidakMencatatPesanDuaKali`() {
        val room = makeRoom()
        // Jalan antrean: pesan dicatat saat dikirim (sendAdminMessage),
        // round-nya jalan belakangan dengan recordAdminMessage=false.
        manager.sendAdminMessage(room.id, "Lanjut diskusi.")
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(
            room.id, "Lanjut diskusi.", maxTurns = 3, recordAdminMessage = false,
        )

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val after = manager.getRoom(room.id)!!
        // Pesan admin tepat SATU kali (bukan dua): dicatat saat kirim,
        // tidak dicatat lagi saat round jalan.
        assertEquals(1, after.transcript.count { it.isAdmin && it.text == "Lanjut diskusi." })
        assertEquals(3, result.turnsCompleted)
    }

    @Test
    fun `startRound_recordAdminMessageDefault_mencatatPesanSekali`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(room.id, "Mulai diskusi.", maxTurns = 1)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val after = manager.getRoom(room.id)!!
        // Jalan lama (default true): engine yang mencatat pesan admin.
        assertEquals(1, after.transcript.count { it.isAdmin && it.text == "Mulai diskusi." })
    }

    // ------------------------------------------------------------------
    // v1.0.19 — file hasil giliran (tautan di balasan + snapshot folder)
    // ------------------------------------------------------------------

    @Test
    fun `balasanDenganTautanFile_kartuTerlampirDiEntriGiliran`() {
        val room = makeRoom()
        val sender = FakeSender(
            replies = mapOf(
                "acc_dhy" to RelayTurnResult.Replied(
                    "Selesai. File-nya: [Laporan.pdf](https://files.contoh.id/laporan.pdf)",
                ),
            ),
        )
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(room.id, "Buatkan laporan.", maxTurns = 1)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val after = manager.getRoom(room.id)!!
        val entry = after.transcript.first { it.sender == "acc_dhy" }
        assertEquals(1, entry.files.size)
        assertEquals("Laporan.pdf", entry.files[0].name)
        assertEquals("https://files.contoh.id/laporan.pdf", entry.files[0].downloadUrl)
        assertTrue(entry.files[0].isRemote)
    }

    @Test
    fun `balasanTanpaFile_tidakAdaKartu_tidakAdaPerubahan`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(room.id, "Halo semua.", maxTurns = 3)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val after = manager.getRoom(room.id)!!
        assertTrue(after.transcript.filter { !it.isAdmin }.all { it.files.isEmpty() })
    }

    @Test
    fun `giliranGagal_tidakAdaKartuFile`() {
        val room = makeRoom()
        val sender = FakeSender(
            replies = mapOf(
                "acc_dhy" to RelayTurnResult.Failed("Koneksi WebSocket Noise gagal"),
            ),
        )
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(room.id, "Buatkan laporan.", maxTurns = 1)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val after = manager.getRoom(room.id)!!
        // Entri sistem kegagalan tidak membawa kartu file.
        assertTrue(after.transcript.all { it.files.isEmpty() })
    }

    @Test
    fun `fileBaruDiFolderUnduhanSelamaGiliran_terlampirSebagaiLokal`() {
        val room = makeRoom()
        val downloadsDir = File.createTempFile("muse-hub-downloads", "").apply {
            delete()
            mkdirs()
        }
        try {
            val sender = FakeSender(
                replies = mapOf(
                    "acc_dhy" to RelayTurnResult.Replied("Selesai, file sudah jadi."),
                ),
            ).also { fake ->
                // Simulasi file yang "muncul" di folder unduhan selama
                // giliran berjalan (di tengah sendTurn).
                val originalHook = fake.stopHook
                fake.stopHook = {
                    originalHook()
                    File(downloadsDir, "hasil-agen.pdf").writeBytes(ByteArray(99) { 3 })
                }
            }
            val engine = RelayEngine(manager, sender, downloadsDir = downloadsDir)
            val result = engine.startRound(room.id, "Buatkan laporan.", maxTurns = 1)

            assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
            val after = manager.getRoom(room.id)!!
            val entry = after.transcript.first { it.sender == "acc_dhy" }
            assertEquals(1, entry.files.size)
            assertEquals("hasil-agen.pdf", entry.files[0].name)
            assertEquals(99L, entry.files[0].sizeBytes)
            assertTrue(entry.files[0].isLocal)
        } finally {
            downloadsDir.listFiles()?.forEach { it.delete() }
            downloadsDir.delete()
        }
    }

    // ------------------------------------------------------------------
    // Round paralel ke semua anggota
    // ------------------------------------------------------------------

    @Test
    fun `round paralel semua anggota dan transkrip tercatat`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(room.id, "Mulai diskusi.", maxTurns = 3)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(3, result.turnsCompleted)
        // Semua anggota dihubungi — urutan kedatangan tidak dijamin
        // (paralel), jadi bandingkan sebagai himpunan.
        assertEquals(setOf("acc_dhy", "acc_elio", "acc_myon"), sender.calls.toSet())
        val after = manager.getRoom(room.id)!!
        assertEquals(RelayRoom.RoundStatus.IDLE, after.roundStatus)
        // brief + pesan admin + 3 balasan.
        assertEquals(5, after.transcript.size)
        assertEquals(setOf("acc_dhy", "acc_elio", "acc_myon"), after.transcript.takeLast(3).map { it.sender }.toSet())
        assertTrue(after.transcript.takeLast(3).all { it.round == 1 })
        assertFalse(engine.isRunning)
    }

    @Test
    fun `semua anggota benar-benar jalan bersamaan bukan berurutan`() {
        // Bukti paralel level unit: pengirim mencatat konkurensi
        // maksimum di dalam sendTurn. Sekuensial -> maks 1; paralel
        // (v1.0.13) -> 3, karena ketiga thread tidur 200 ms bersamaan.
        val room = makeRoom()
        val concurrent = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val sender = object : RelayMemberSender {
            override fun sendTurn(
                slotId: String, prompt: String, onProgress: ((String) -> Unit)?,
            ): RelayTurnResult {
                val now = concurrent.incrementAndGet()
                maxConcurrent.updateAndGet { max -> maxOf(max, now) }
                try {
                    Thread.sleep(200)
                } finally {
                    concurrent.decrementAndGet()
                }
                return RelayTurnResult.Replied("Balasan dari $slotId")
            }
        }
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(room.id, "Mulai bareng.", maxTurns = 3)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(3, result.turnsCompleted)
        assertEquals(
            "ketiga anggota harus berada di dalam sendTurn pada saat yang sama",
            3, maxConcurrent.get(),
        )
    }

    @Test
    fun `satu anggota satu balasan per round dan maxTurns membatasi anggota`() {
        // Default maxTurns 10 dengan 2 anggota -> 2 giliran (bukan 10:
        // tidak ada lagi putaran round-robin yang mengulang anggota).
        val twoLogin = RelayRoomManager(
            store = store,
            eligibleSlotIds = { setOf("acc_dhy", "acc_elio") },
            detectedNameFor = { detected[it] ?: "" },
            isKnownSlot = { it in loggedIn + "acc_04" },
        )
        val room = twoLogin.createRoom("R Dua", identityConfirmed = true)
        val sender = FakeSender()
        val engine = RelayEngine(twoLogin, sender)

        val result = engine.startRound(room.id, "Diskusi panjang.")

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(2, result.turnsCompleted)
        assertEquals(2, sender.calls.size)
        assertEquals(1, sender.calls.count { it == "acc_dhy" })
        assertEquals(1, sender.calls.count { it == "acc_elio" })

        // maxTurns = 2 dengan 3 anggota -> hanya 2 anggota pertama
        // yang dihubungi.
        val room3 = makeRoom()
        val sender3 = FakeSender()
        val engine3 = RelayEngine(manager, sender3)
        val capped = engine3.startRound(room3.id, "Diskusi.", maxTurns = 2)
        assertEquals(RelayRoundOutcome.COMPLETED, capped.outcome)
        assertEquals(2, capped.turnsCompleted)
        assertEquals(setOf("acc_dhy", "acc_elio"), sender3.calls.toSet())
    }

    // ------------------------------------------------------------------
    // @mention hanya ke anggota itu (satu balasan per round)
    // ------------------------------------------------------------------

    @Test
    fun `mention nama hanya mengirim ke anggota itu sekali`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(
            room.id, "@Elio Asli tolong lanjutkan idenya.", maxTurns = 2,
        )

        // v1.0.13: satu anggota = satu balasan per round, meski
        // maxTurns lebih besar — tidak ada pengulangan round-robin.
        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(1, result.turnsCompleted)
        assertEquals(listOf("acc_elio"), sender.calls)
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
    fun `stopRound di tengah siaran paralel tidak membatalkan giliran yang sudah jalan`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        // Semua giliran dimulai bersamaan; stop yang diminta di tengah
        // giliran pertama tidak bisa membatalkan giliran yang sudah
        // streaming (klien native tidak menyediakan pembatalan) —
        // ketiganya selesai dan dicatat.
        var stopped = false
        sender.stopHook = {
            if (!stopped) {
                stopped = true
                assertTrue(engine.stopRound(room.id))
            }
        }

        val result = engine.startRound(room.id, "Mulai.", maxTurns = 10)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(3, result.turnsCompleted)
        assertEquals(3, sender.calls.size)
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
        val twoLogin = RelayRoomManager(
            store = store,
            eligibleSlotIds = { setOf("acc_dhy", "acc_elio") },
            detectedNameFor = { detected[it] ?: "" },
            isKnownSlot = { it in loggedIn + "acc_04" },
        )
        val room = twoLogin.createRoom("R Setuju", identityConfirmed = true)
        val sender = FakeSender(
            replies = mapOf(
                "acc_dhy" to RelayTurnResult.ApprovalDenied(
                    summary = "Jalankan perintah shell",
                    partialText = "Saya perlu izin dulu.",
                ),
            ),
        )
        val engine = RelayEngine(twoLogin, sender)

        val result = engine.startRound(room.id, "Mulai.", maxTurns = 2)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val after = twoLogin.getRoom(room.id)!!
        assertTrue(after.transcript.any { it.sender == "acc_dhy" && it.text == "Saya perlu izin dulu." })
        val systemEntry = after.transcript.first { it.text.startsWith("[Sistem]") }
        assertTrue(systemEntry.text.contains("Jalankan perintah shell"))
        assertTrue(systemEntry.text.contains("ditolak otomatis"))
    }

    @Test
    fun `balasan berisi KEPUTUSAN tidak lagi dicatat ke mana pun`() {
        // v1.0.13: penanda "KEPUTUSAN:" di balasan TIDAK LAGI dipindai
        // — balasan masuk transkrip apa adanya, tanpa efek samping.
        val room = makeRoom()
        val sender = FakeSender(
            replies = mapOf(
                "acc_dhy" to RelayTurnResult.Replied(
                    "Setuju. KEPUTUSAN: posting jam 10 pagi.",
                ),
            ),
        )
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(room.id, "Mulai.", maxTurns = 1)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val after = manager.getRoom(room.id)!!
        assertTrue(
            after.transcript.any {
                it.sender == "acc_dhy" &&
                    it.text.contains("KEPUTUSAN: posting jam 10 pagi.")
            },
        )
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

    // ------------------------------------------------------------------
    // @mention v1.0.15: @all, beberapa mention, label "Ditujukan ke"
    // ------------------------------------------------------------------

    @Test
    fun `mention all eksplisit ke semua anggota tanpa memperhatikan huruf`() {
        val room = makeRoom()
        val engine = RelayEngine(manager, FakeSender())
        val names = manager.detectedNamesFor(room)
        val all = listOf("acc_dhy", "acc_elio", "acc_myon")
        assertEquals(
            all,
            engine.parseMentionTargets("@all progres hari ini gimana?", room, names)
                .map { it.slotId },
        )
        assertEquals(
            all,
            engine.parseMentionTargets("@ALL tolong jawab semua.", room, names)
                .map { it.slotId },
        )
        assertEquals(
            all,
            engine.parseMentionTargets("@All + @Dhy jawab ya.", room, names)
                .map { it.slotId },
        )
        // "@allow" bukan "@all" (batas kata) — tetap broadcast karena
        // tidak ada mention yang cocok, tapi BUKAN lewat jalur @all.
        assertEquals(
            all,
            engine.parseMentionTargets("@allow tolong jawab.", room, names)
                .map { it.slotId },
        )
    }

    @Test
    fun `beberapa mention hanya mengirim ke anggota yang disebut`() {
        val room = makeRoom()
        val engine = RelayEngine(manager, FakeSender())
        val names = manager.detectedNamesFor(room)
        assertEquals(
            listOf("acc_dhy", "acc_elio"),
            engine.parseMentionTargets("@Dhy @Elio kerjakan ini.", room, names)
                .map { it.slotId },
        )
        // Case-insensitive: "@dhy" kecil tetap menarget Dhy.
        assertEquals(
            listOf("acc_dhy"),
            engine.parseMentionTargets("@dhy tolong jawab.", room, names)
                .map { it.slotId },
        )
    }

    @Test
    fun `dispatch tertarget hanya memanggil anggota yang di-mention`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(room.id, "@Elio progres hari ini gimana?", maxTurns = 3)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(1, result.turnsCompleted)
        assertEquals(listOf("acc_elio"), sender.calls)
        val after = manager.getRoom(room.id)!!
        assertTrue(after.transcript.any { it.sender == "acc_elio" })
        assertTrue(after.transcript.none { it.sender == "acc_dhy" })
        assertTrue(after.transcript.none { it.sender == "acc_myon" })
    }

    @Test
    fun `label Ditujukan ke hanya muncul untuk mention eksplisit`() {
        val room = makeRoom()
        val names = manager.detectedNamesFor(room)
        val members = room.members
        assertEquals(
            "Elio Asli",
            RelayEngine.targetDescription("@Elio progres hari ini?", members, names, names),
        )
        assertEquals(
            "Semua anggota",
            RelayEngine.targetDescription("@all progres?", members, names, names),
        )
        assertEquals(
            "Dhy Asli, Elio Asli",
            RelayEngine.targetDescription("@Dhy @Elio kerjakan.", members, names, names),
        )
        // Tanpa mention / mention tak dikenal = broadcast default, tanpa label.
        assertNull(RelayEngine.targetDescription("Halo semua.", members, names, names))
        assertNull(RelayEngine.targetDescription("@SiapaIni jawab.", members, names, names))
    }

    // ------------------------------------------------------------------
    // v1.0.20 — balasan (reply) + lampiran
    // ------------------------------------------------------------------

    @Test
    fun `balasanKeJawabanAgen_hanyaAgenItuYangMenjawab_tanpaMention`() {
        val room = makeRoom()
        // Dhy (acc_dhy) sudah menjawab di round sebelumnya.
        val firstEngine = RelayEngine(manager, FakeSender())
        firstEngine.startRound(room.id, "Halo semua.", maxTurns = 3)
        val dhyEntry = manager.getRoom(room.id)!!.transcript
            .first { it.sender == "acc_dhy" }
        // Admin membalas jawaban Dhy — tanpa @mention apa pun.
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(
            room.id, "Jelaskan lebih lanjut.",
            maxTurns = 3,
            replyToSlotId = "acc_dhy",
            replyToText = dhyEntry.text.take(200),
        )
        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(1, result.turnsCompleted)
        assertEquals(listOf("acc_dhy"), sender.calls)
        // Prompt membawa kutipan + penegasan satu-satunya yang dituju.
        val prompt = sender.prompts.getValue("acc_dhy")
        assertTrue(prompt.contains("Konteks balasan"))
        assertTrue(prompt.contains("Dhy Asli"))
        assertTrue(prompt.contains(dhyEntry.text.take(200)))
        assertTrue(prompt.contains("satu-satunya anggota yang dituju"))
    }

    @Test
    fun `balasanKePesanAdmin_broadcastSepertiPesanBiasa`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        // replyToSlotId null (balasan ke pesan admin) + tanpa mention
        // → broadcast ke semua anggota.
        val result = engine.startRound(
            room.id, "Lanjutkan.",
            maxTurns = 3,
            replyToSlotId = null,
            replyToText = "Halo semua.",
        )
        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(3, result.turnsCompleted)
        assertEquals(
            setOf("acc_dhy", "acc_elio", "acc_myon"),
            sender.calls.toSet(),
        )
    }

    @Test
    fun `balasanKeSlotBukanAnggota_jatuhKeAturanMention`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(
            room.id, "@Elio tolong cek.",
            maxTurns = 3,
            replyToSlotId = "acc_99",
            replyToText = "kutipan",
        )
        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(listOf("acc_elio"), sender.calls)
    }

    @Test
    fun `lampiranMasukKonteksPrompt_denganBatasJujur`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        val result = engine.startRound(
            room.id, "Lihat file ini.",
            maxTurns = 1,
            attachmentNote = "Lampiran: foto.jpg (gambar, 1,2 MB)",
        )
        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val prompt = sender.prompts.getValue("acc_dhy")
        assertTrue(prompt.contains("Lampiran: foto.jpg (gambar, 1,2 MB)"))
        // Batas jujur: jalur native tidak punya input gambar/file.
        assertTrue(prompt.contains("TIDAK menerima isi file/gambarnya langsung"))
    }

    @Test
    fun `lampiranTanpaCaption_catatanTidakDiduplikasiDiPrompt`() {
        val room = makeRoom()
        val sender = FakeSender()
        val engine = RelayEngine(manager, sender)
        // Caption kosong → teks antrean = catatan lampiran; blok
        // lampiran dilewati supaya info tidak muncul sebagai blok
        // "Lampiran admin:" terpisah dari pesan admin itu sendiri.
        // (Catatan BOLEH muncul 2x secara sah: di "Pesan Admin" dan di
        // ringkasan rollover percakapan terakhir — itu bukan duplikasi
        // blok lampiran.)
        val note = "Lampiran: doc.pdf (file, 300 KB)"
        val result = engine.startRound(
            room.id, note,
            maxTurns = 1,
            attachmentNote = note,
        )
        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        val prompt = sender.prompts.getValue("acc_dhy")
        assertFalse(prompt.contains("Lampiran admin:"))
        assertFalse(prompt.contains("TIDAK menerima isi file"))
    }

    // ------------------------------------------------------------------
    // Isolasi kegagalan paralel v1.0.15 (kasus live Elio, 6 Des 13:41)
    // ------------------------------------------------------------------

    @Test
    fun `pengirim yang melempar tidak membunuh round atau anggota lain`() {
        val room = makeRoom()
        // acc_myon (Elio) sendTurn-nya MELEMPAR seperti crash di
        // pengirim; dua anggota lain harus tetap menjawab.
        val sender = FakeSender(throwing = setOf("acc_myon"))
        val engine = RelayEngine(manager, sender)

        val result = engine.startRound(room.id, "halo tim. progres hari ini gimana", maxTurns = 3)

        assertEquals(RelayRoundOutcome.COMPLETED, result.outcome)
        assertEquals(3, result.turnsCompleted)
        assertEquals(3, sender.calls.size)
        val after = manager.getRoom(room.id)!!
        assertTrue(after.transcript.any { it.sender == "acc_dhy" && it.text.contains("Balasan") })
        assertTrue(after.transcript.any { it.sender == "acc_elio" && it.text.contains("Balasan") })
        val systemEntry = after.transcript.first { it.text.startsWith("[Sistem]") }
        assertTrue(systemEntry.text.contains("Myon Asli"))
        assertTrue(systemEntry.text.contains("boom-acc_myon"))
        // Bahasa paralel (v1.0.15), bukan bahasa berurutan.
        assertTrue(systemEntry.text.contains("Anggota lain tetap berjalan."))
        assertFalse(systemEntry.text.contains("anggota berikutnya"))
    }
}
