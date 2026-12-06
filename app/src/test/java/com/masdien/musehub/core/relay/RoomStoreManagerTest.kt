package com.masdien.musehub.core.relay

import org.json.JSONArray
import org.json.JSONObject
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
 *
 * v1.0.13: buat room AUTO-ANGGOTA (semua akun login jadi anggota,
 * tanpa leader, tanpa memori room). Semua createRoom di sini memakai
 * API baru `createRoom(nama, identityConfirmed, now)` — anggota
 * diambil dari `eligibleSlotIds` test (3 akun login).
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

    // ------------------------------------------------------------------
    // Buat room auto-anggota (v1.0.13)
    // ------------------------------------------------------------------

    @Test
    fun createRoom_valid_semuaAkunLoginJadiAnggota_penandaLokalDanBrief() {
        val room = manager.createRoom("Sosmed automation", true, now = 1000L)
        assertEquals("Sosmed automation", room.name)
        // Auto-anggota: ketiga akun login jadi anggota.
        assertEquals(3, room.members.size)
        assertEquals(
            listOf("acc_dhy", "acc_elio", "acc_myon"),
            room.members.map { it.slotId },
        )
        assertEquals("local:${room.id}", room.threadFor("acc_dhy"))
        assertEquals("local:${room.id}", room.threadFor("acc_elio"))
        assertEquals("local:${room.id}", room.threadFor("acc_myon"))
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
    fun autoMembers_peranKosong_tanpaTebakanNama() {
        // v1.0.18: peran TIDAK ditebak dari nama terdeteksi — semua
        // peran kosong di sini; admin yang mengisinya (createRoom
        // menerima peta peran, atau updateMemberRole belakangan).
        val members = manager.autoMembers()
        assertEquals(3, members.size)
        assertTrue(members.all { it.role.isEmpty() })
    }

    @Test
    fun createRoom_denganPeranDanTopik_tersimpanDanTerbaca() {
        val roles = mapOf(
            "acc_dhy" to "penulis naskah",
            "acc_elio" to "editor video",
        )
        val room = manager.createRoom(
            "R Peran", true,
            roles = roles, topic = "Rencana konten minggu ini",
            now = 1000L,
        )
        assertEquals("Rencana konten minggu ini", room.topic)
        assertTrue(room.rolesAdminSet)
        assertEquals(
            "penulis naskah",
            room.members.first { it.slotId == "acc_dhy" }.role,
        )
        assertEquals(
            "editor video",
            room.members.first { it.slotId == "acc_elio" }.role,
        )
        // acc_myon tidak diberi peran -> kosong (generik).
        assertEquals("", room.members.first { it.slotId == "acc_myon" }.role)
        // Baca ulang dari file: peran + topik bertahan.
        val fresh = manager.getRoom(room.id)!!
        assertEquals("Rencana konten minggu ini", fresh.topic)
        assertTrue(fresh.rolesAdminSet)
        assertEquals(
            "penulis naskah",
            fresh.members.first { it.slotId == "acc_dhy" }.role,
        )
        // Brief pertama memuat topik + peran admin.
        val brief = fresh.transcript.first()
        assertTrue(brief.text.contains("Rencana konten minggu ini"))
        assertTrue(brief.text.contains("penulis naskah"))
        assertTrue(brief.text.contains("tanpa peran tetap"))
    }

    @Test
    fun updateMemberRole_dan_updateTopic_roundTrip() {
        val room = manager.createRoom("R Edit", true, now = 1000L)
        assertEquals("", room.members.first { it.slotId == "acc_dhy" }.role)
        assertEquals("", room.topic)

        val afterRole = manager.updateMemberRole(room.id, "acc_dhy", "  penulis naskah  ", now = 2000L)
        assertNotNull(afterRole)
        assertEquals("penulis naskah", afterRole!!.members.first { it.slotId == "acc_dhy" }.role)
        assertTrue(afterRole.rolesAdminSet)

        // Kosongkan peran lagi = kembali generik.
        val cleared = manager.updateMemberRole(room.id, "acc_dhy", "   ", now = 3000L)
        assertEquals("", cleared!!.members.first { it.slotId == "acc_dhy" }.role)

        val afterTopic = manager.updateTopic(room.id, "Topik baru", now = 4000L)
        assertEquals("Topik baru", afterTopic!!.topic)

        // Bukan anggota / room tidak ada -> null.
        assertNull(manager.updateMemberRole(room.id, "acc_04", "x"))
        assertNull(manager.updateMemberRole("room_tidak_ada", "acc_dhy", "x"))
        assertNull(manager.updateTopic("room_tidak_ada", "x"))

        // Baca ulang dari file: perubahan bertahan.
        val fresh = manager.getRoom(room.id)!!
        assertEquals("Topik baru", fresh.topic)
        assertEquals("", fresh.members.first { it.slotId == "acc_dhy" }.role)
    }

    @Test
    fun createRoom_tanpaKonfirmasiIdentitas_ditolak() {
        assertThrows(IllegalStateException::class.java) {
            manager.createRoom("R", false)
        }
        assertTrue(store.listRooms().isEmpty())
    }

    @Test
    fun createRoom_namaKosong_ditolak() {
        assertThrows(IllegalArgumentException::class.java) {
            manager.createRoom("   ", true)
        }
    }

    @Test
    fun createRoom_akunLoginKurangDariMinimal_ditolak() {
        // Hanya 1 akun login -> di bawah MIN_MEMBERS (2).
        val oneLogin = RelayRoomManager(
            store = store,
            eligibleSlotIds = { setOf("acc_dhy") },
            detectedNameFor = { detected[it] ?: "" },
            isKnownSlot = { it in loggedIn + "acc_04" },
        )
        assertThrows(IllegalArgumentException::class.java) {
            oneLogin.createRoom("R", true)
        }
        assertTrue(store.listRooms().isEmpty())
    }

    @Test
    fun previewMembers_anggotaGanda_slotTidakDikenal_belumLogin_ditolak() {
        // Validasi daftar eksplisit masih hidup di previewMembers
        // (dipakai langkah verifikasi identitas) — createRoom sendiri
        // kini hanya memakai autoMembers yang sudah pasti valid.
        assertThrows(IllegalArgumentException::class.java) {
            manager.previewMembers(
                listOf(
                    RelayRoomManager.MemberInput("acc_dhy"),
                    RelayRoomManager.MemberInput("acc_dhy"),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            manager.previewMembers(
                listOf(
                    RelayRoomManager.MemberInput("acc_dhy"),
                    RelayRoomManager.MemberInput("acc_tidak_ada"),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            manager.previewMembers(
                listOf(
                    RelayRoomManager.MemberInput("acc_dhy"),
                    RelayRoomManager.MemberInput("acc_04"),
                ),
            )
        }
    }

    @Test
    fun previewAutoMembers_tampilNamaTerdeteksi_danPeringatanBilaKosong() {
        val preview = manager.previewAutoMembers()
        assertEquals(3, preview.size)
        assertEquals("Dhy Asli", preview[0].displayName)
        assertNull(preview[0].warning)
        // acc_myon belum terdeteksi -> label + peringatan.
        assertEquals("Mendeteksi…", preview[2].displayName)
        assertNotNull(preview[2].warning)
    }

    // ------------------------------------------------------------------
    // Tambah anggota setelah room dibuat (v1.0.13)
    // ------------------------------------------------------------------

    @Test
    fun addMember_akunLoginBaru_masukRoom_danDicatatSistem() {
        // Room dibuat saat hanya 2 akun login; akun ketiga login
        // belakangan lalu ditambahkan.
        val twoLogin = RelayRoomManager(
            store = store,
            eligibleSlotIds = { setOf("acc_dhy", "acc_elio") },
            detectedNameFor = { detected[it] ?: "" },
            isKnownSlot = { it in loggedIn + "acc_04" },
        )
        val room = twoLogin.createRoom("R Tambah", true, now = 1000L)
        assertEquals(2, room.members.size)
        // acc_myon baru login (detected namanya diisi dulu).
        detected["acc_myon"] = "Myon Asli"
        val updated = manager.addMember(room.id, "acc_myon", role = "riset produk", now = 2000L)
        assertNotNull(updated)
        assertEquals(3, updated!!.members.size)
        assertEquals("acc_myon", updated.members.last().slotId)
        // Peran dari admin (bukan ditebak dari nama).
        assertEquals("riset produk", updated.members.last().role)
        assertEquals("local:${room.id}", updated.threadFor("acc_myon"))
        assertTrue(updated.allMembersMarked)
        // Bergabungnya tercatat sebagai entri sistem di transkrip.
        val last = updated.transcript.last()
        assertTrue(last.isAdmin)
        assertTrue(last.text.startsWith("[Sistem]"))
        assertTrue(last.text.contains("Myon Asli"))
        assertTrue(last.text.contains("bergabung ke room"))
    }

    @Test
    fun addMember_sudahAnggota_belumLogin_roomTidakAda_ditolak() {
        val room = manager.createRoom("R Tambah 2", true, now = 1000L)
        assertThrows(IllegalArgumentException::class.java) {
            manager.addMember(room.id, "acc_dhy")
        }
        // acc_04 dikenal tapi tidak login.
        assertThrows(IllegalArgumentException::class.java) {
            manager.addMember(room.id, "acc_04")
        }
        assertThrows(IllegalArgumentException::class.java) {
            manager.addMember(room.id, "acc_tidak_ada")
        }
        assertNull(manager.addMember("room_tidak_ada", "acc_dhy"))
        assertEquals(3, manager.getRoom(room.id)!!.members.size)
    }

    @Test
    fun addablePreviews_hanyaAkunLoginYangBelumAnggota() {
        val twoLogin = RelayRoomManager(
            store = store,
            eligibleSlotIds = { setOf("acc_dhy", "acc_elio") },
            detectedNameFor = { detected[it] ?: "" },
            isKnownSlot = { it in loggedIn + "acc_04" },
        )
        val room = twoLogin.createRoom("R Addable", true, now = 1000L)
        // acc_myon belum login saat room dibuat -> tidak addable
        // (dicek lewat manager yang sama: hanya 2 akun login);
        // setelah login (manager 3 akun) -> addable; setelah
        // ditambah -> tidak lagi.
        assertTrue(twoLogin.addablePreviews(room).isEmpty())
        detected["acc_myon"] = "Myon Asli"
        val addable = manager.addablePreviews(room)
        assertEquals(listOf("acc_myon"), addable.map { it.slotId })
        assertEquals("Myon Asli", addable.first().displayName)
        manager.addMember(room.id, "acc_myon", now = 2000L)
        val fresh = manager.getRoom(room.id)!!
        assertTrue(manager.addablePreviews(fresh).isEmpty())
    }

    // ------------------------------------------------------------------
    // Room lama (v1.0.9–v1.0.12) tetap bisa dibuka
    // ------------------------------------------------------------------

    @Test
    fun roomLama_denganLeaderId_diFile_tetapTerbaca_anggotanyaTetap() {
        // Tulis mentah JSON room lama (punya leaderId + 3 anggota
        // seperti room "sosmed") langsung ke file store.
        val legacy = JSONObject().apply {
            put("id", "room_sosmed")
            put("name", "sosmed")
            put("members", JSONArray().apply {
                put(JSONObject().apply { put("slotId", "acc_dhy") })
                put(JSONObject().apply { put("slotId", "acc_elio") })
                put(JSONObject().apply { put("slotId", "acc_myon") })
            })
            put("leaderId", "acc_dhy")
            put("createdAt", 1L)
            put("updatedAt", 2L)
        }
        file.writeText(JSONArray().apply { put(legacy) }.toString())
        val rooms = RoomStore(file).listRooms()
        assertEquals(1, rooms.size)
        assertEquals("sosmed", rooms.first().name)
        assertEquals(3, rooms.first().members.size)
        // Room lama tetap bisa dipakai round: tambah pesan jalan.
        assertNotNull(
            manager.appendMessage("room_sosmed", "admin", "halo", round = 1),
        )
    }

    // ------------------------------------------------------------------
    // Persist + baca-ulang (store)
    // ------------------------------------------------------------------

    @Test
    fun persist_bacaUlang_sama() {
        val room = manager.createRoom("R Persist", true, now = 5000L)
        // Baca ulang lewat instance store baru di file yang sama.
        val rooms = RoomStore(file).listRooms()
        assertEquals(1, rooms.size)
        assertEquals(room, rooms.first())
        assertEquals(room, RoomStore(file).getRoom(room.id))
        assertNull(RoomStore(file).getRoom("room_tidak_ada"))
    }

    @Test
    fun deleteRoom_menghapus() {
        val room = manager.createRoom("R Hapus", true)
        assertTrue(manager.deleteRoom(room.id))
        assertTrue(store.listRooms().isEmpty())
        assertFalse(manager.deleteRoom(room.id))
    }

    // ------------------------------------------------------------------
    // Transkrip
    // ------------------------------------------------------------------

    @Test
    fun appendMessage_adminDanAnggota_masukTranskrip() {
        val room = manager.createRoom("R Chat", true, now = 1000L)
        val updated = manager.appendMessage(room.id, "acc_dhy", "Draf pertama", round = 1, now = 2000L)
        assertNotNull(updated)
        assertEquals(2, updated!!.transcript.size)
        assertEquals("acc_dhy", updated.transcript.last().sender)
        assertEquals(1, updated.transcript.last().round)
        assertEquals(2000L, updated.updatedAt)
        // Pengirim bukan anggota ditolak; teks kosong ditolak; room tidak ada -> null.
        assertThrows(IllegalArgumentException::class.java) {
            manager.appendMessage(room.id, "acc_04", "Saya bukan anggota")
        }
        assertThrows(IllegalArgumentException::class.java) {
            manager.appendMessage(room.id, "admin", "   ")
        }
        assertNull(manager.appendMessage("room_tidak_ada", "admin", "halo"))
    }

    @Test
    fun appendMessage_denganKartuFile_tersimpanDanTerbacaKembali() {
        val room = manager.createRoom("R File", true, now = 1000L)
        val files = listOf(
            RelayRoom.AttachedFile(
                name = "Laporan.pdf",
                downloadUrl = "https://files.contoh.id/laporan.pdf",
            ),
            RelayRoom.AttachedFile(
                name = "hasil-agen.pdf",
                sizeBytes = 1234L,
                localPath = "/storage/emulated/0/Download/Muse Hub/hasil-agen.pdf",
            ),
        )
        val updated = manager.appendMessage(
            room.id, "acc_dhy", "Selesai.", round = 1, files = files, now = 2000L,
        )
        assertNotNull(updated)
        val entry = updated!!.transcript.last()
        assertEquals(files, entry.files)

        // Baca ulang dari store baru di file yang sama: kartu file
        // bertahan (persistensi JSON), dan entri lama tanpa kunci
        // "files" tetap terbaca sebagai tanpa kartu.
        val fresh = RoomStore(file).getRoom(room.id)!!
        assertEquals(files, fresh.transcript.last().files)
        assertEquals(emptyList<RelayRoom.AttachedFile>(), fresh.transcript.first().files)
    }

    // ------------------------------------------------------------------
    // Thread: penanda lokal, URL, dan penjaga node_id (R2)
    // ------------------------------------------------------------------

    @Test
    fun setThread_nodeIdUuidDitelak_urlDiterima() {
        val room = manager.createRoom("R Thread", true)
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
        assertNull(store.setThread(room.id, "acc_04", "local:${room.id}"))
        assertNull(store.setThread(room.id, "acc_elio", "local:room_lain"))
        // setThreadUrl menolak bukan-URL (termasuk UUID).
        assertThrows(IllegalArgumentException::class.java) {
            manager.setThreadUrl(room.id, "acc_elio", "550e8400-e29b-41d4-a716-446655440000")
        }
    }

    @Test
    fun markLocal_idempotent() {
        val room = manager.createRoom("R Mark", true)
        val again = store.markLocal(room.id, "acc_dhy")
        assertEquals("local:${room.id}", again?.threadFor("acc_dhy"))
        assertNull(store.markLocal(room.id, "acc_04"))
        assertNull(store.markLocal("room_tidak_ada", "acc_dhy"))
    }

    @Test
    fun setRoundStatus_berubah() {
        val room = manager.createRoom("R Ronde", true)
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
        val room = manager.createRoom("R Pulih", true)
        assertEquals(1, RoomStore(file).listRooms().size)
        assertEquals(room.id, RoomStore(file).listRooms().first().id)
    }

    @Test
    fun fileCampuran_entriRusakDilewati_yangBaikSelamat() {
        val good = manager.createRoom("R Baik", true)
        val raw = file.readText()
        // Sisipkan satu entri rusak di depan array.
        file.writeText("[{\"id\": 123, \"members\": \"bukan-array\"}," + raw.removePrefix("["))
        val rooms = RoomStore(file).listRooms()
        assertEquals(1, rooms.size)
        assertEquals(good.id, rooms.first().id)
    }

    // ------------------------------------------------------------------
    // Brief, ringkasan rollover, konteks prompt (R2 + v1.0.13 paralel)
    // ------------------------------------------------------------------

    @Test
    fun buildRolloverSummary_memuatNamaPeranDanPosisiTerakhir() {
        val room = manager.createRoom("R Ringkas", true, now = 1000L)
        manager.appendMessage(room.id, "acc_dhy", "Draf sudah jadi", round = 1, now = 2000L)
        val fresh = manager.getRoom(room.id)!!
        val summary = manager.buildRolloverSummary(fresh, manager.detectedNamesFor(fresh))
        assertTrue(summary.contains("R Ringkas"))
        assertTrue(summary.contains("Dhy Asli"))
        assertTrue(summary.lowercase().contains("lanjutan"))
        assertTrue(summary.contains("Draf sudah jadi"))
        // v1.0.13: tidak ada lagi baris leader / memori di ringkasan.
        assertFalse(summary.contains("Leader:"))
        assertFalse(summary.contains("Memori room"))
    }

    @Test
    fun memberPromptContext_memuatPeranAdminDanTopik_tanpaPeranJadiGenerik() {
        // Dengan peran + topik: prompt memuat keduanya, tanpa tebakan nama.
        val room = manager.createRoom(
            "R Konteks", true,
            roles = mapOf("acc_elio" to "editor video"),
            topic = "Rencana konten minggu ini",
            now = 1000L,
        )
        manager.appendMessage(room.id, "acc_dhy", "Draf sudah jadi", round = 1, now = 2000L)
        val fresh = manager.getRoom(room.id)!!
        val ctx = manager.memberPromptContext(
            fresh, "acc_elio", manager.detectedNamesFor(fresh),
        )
        assertTrue(ctx.contains("R Konteks"))
        assertTrue(ctx.contains("Rencana konten minggu ini"))
        assertTrue(ctx.contains("Peranmu: editor video"))
        assertTrue(ctx.contains("Dhy Asli")) // anggota lain
        assertTrue(ctx.contains("Draf sudah jadi")) // riwayat lokal
        assertFalse(ctx.contains("Domainmu:"))
        // v1.0.13: tidak ada lagi instruksi leader / KEPUTUSAN: / memori.
        assertFalse(ctx.contains("LEADER"))
        assertFalse(ctx.contains("KEPUTUSAN:"))
        assertFalse(ctx.contains("Memori room"))
        assertThrows(IllegalArgumentException::class.java) {
            manager.memberPromptContext(fresh, "acc_04", emptyMap())
        }

        // Tanpa peran + tanpa topik: prompt GENERIK — tanpa peran yang
        // dipaksakan, tanpa kata "Domainmu", tanpa tebakan dari nama.
        val plainRoom = manager.createRoom("R Polos", true, now = 5000L)
        val plainCtx = manager.memberPromptContext(
            plainRoom, "acc_dhy", manager.detectedNamesFor(plainRoom),
        )
        assertTrue(plainCtx.contains("belum punya peran tetap"))
        assertFalse(plainCtx.contains("Domainmu:"))
        assertFalse(plainCtx.contains("Peranmu:"))
    }

    @Test
    fun displayNameFor_liveDariDetected() {
        assertEquals("Dhy Asli", manager.displayNameFor("acc_dhy"))
        assertEquals("Mendeteksi…", manager.displayNameFor("acc_myon"))
        detected["acc_myon"] = "Myon Asli"
        assertEquals("Myon Asli", manager.displayNameFor("acc_myon"))
    }

    // ------------------------------------------------------------------
    // v1.0.20 — balasan + lampiran (sendAdminMessage)
    // ------------------------------------------------------------------

    @Test
    fun sendAdminMessage_balasanDanLampiran_tersimpanLengkapDanPersisten() {
        val room = manager.createRoom("Sosmed automation", true)
        val attachment = RelayRoom.AttachedFile(
            name = "foto.jpg", sizeBytes = 12345L, localPath = "/tmp/foto.jpg",
        )
        val sent = manager.sendAdminMessage(
            room.id, "Lihat ini.",
            replyToId = "msg_asal",
            replyToSlotId = "acc_dhy",
            replyToText = "Jawaban Dhy yang panjang.",
            attachments = listOf(attachment),
            attachmentNote = "Lampiran: foto.jpg (gambar, 12 KB)",
        )
        assertNotNull(sent)
        val entry = sent!!.transcript.last()
        assertEquals("Lihat ini.", entry.text)
        assertEquals(listOf(attachment), entry.files)
        assertEquals("msg_asal", entry.replyToId)
        assertEquals("acc_dhy", entry.replyToSlotId)
        assertEquals("Jawaban Dhy yang panjang.", entry.replyToText)
        val pending = sent.pendingMessages.last()
        assertEquals("Lihat ini.", pending.text)
        assertEquals("acc_dhy", pending.replyToSlotId)
        assertEquals("Lampiran: foto.jpg (gambar, 12 KB)", pending.attachmentNote)
        // Persisten: baca ulang dari disk (store baru di file yang sama).
        val reread = RoomStore(file).getRoom(room.id)!!
        val rereadEntry = reread.transcript.last()
        assertEquals(listOf(attachment), rereadEntry.files)
        assertEquals("acc_dhy", rereadEntry.replyToSlotId)
        assertEquals("Jawaban Dhy yang panjang.", rereadEntry.replyToText)
        assertEquals(
            "Lampiran: foto.jpg (gambar, 12 KB)",
            reread.pendingMessages.last().attachmentNote,
        )
    }

    @Test
    fun sendAdminMessage_teksKosongDenganLampiran_diterima() {
        val room = manager.createRoom("Sosmed automation", true)
        val attachment = RelayRoom.AttachedFile(
            name = "doc.pdf", sizeBytes = 100L, localPath = "/tmp/doc.pdf",
        )
        val sent = manager.sendAdminMessage(
            room.id, "   ",
            attachments = listOf(attachment),
            attachmentNote = "Lampiran: doc.pdf (file, 100 B)",
        )
        assertNotNull(sent)
        val entry = sent!!.transcript.last()
        assertEquals("", entry.text)
        assertEquals(listOf(attachment), entry.files)
        // Teks antrean memakai catatan lampiran (tidak boleh kosong).
        assertEquals(
            "Lampiran: doc.pdf (file, 100 B)",
            sent.pendingMessages.last().text,
        )
        // Entri teks-kosong-dengan-lampiran tetap bisa dibaca ulang
        // dari disk (bukan dibuang saat parse).
        val reread = RoomStore(file).getRoom(room.id)!!
        assertEquals(listOf(attachment), reread.transcript.last().files)
    }

    @Test
    fun sendAdminMessage_balasanKeSlotAsing_jadiBroadcast() {
        val room = manager.createRoom("Sosmed automation", true)
        val sent = manager.sendAdminMessage(
            room.id, "Halo.",
            replyToId = "msg_x",
            replyToSlotId = "acc_99",
            replyToText = "kutipan",
        )
        assertNotNull(sent)
        assertNull(sent!!.pendingMessages.last().replyToSlotId)
        assertNull(sent.transcript.last().replyToSlotId)
    }

    @Test
    fun sendAdminMessage_teksKosongTanpaLampiran_tetapDitolak() {
        val room = manager.createRoom("Sosmed automation", true)
        assertThrows(IllegalArgumentException::class.java) {
            manager.sendAdminMessage(room.id, "   ")
        }
    }
}
