package com.masdien.musehub.core.relay

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test R1 — model room + resolusi nama live + penanda thread
 * (murni JVM, tanpa Context Android).
 */
class RelayRoomTest {

    @Test
    fun member_jsonRoundTrip_hanyaSlotDanRole() {
        val m = RelayRoom.Member("acc_dhy", "penulis naskah")
        val back = RelayRoom.Member.fromJson(m.toJson())
        assertEquals("acc_dhy", back?.slotId)
        assertEquals("penulis naskah", back?.role)
        // Kunci snapshot lama (displayName/avatarInitial) diabaikan —
        // nama tampil selalu di-resolve live (R4b).
        val legacy = JSONObject().apply {
            put("slotId", "acc_elio")
            put("role", "editor")
            put("displayName", "Nama Lama")
            put("avatarInitial", "N")
        }
        val fromLegacy = RelayRoom.Member.fromJson(legacy)
        assertEquals("acc_elio", fromLegacy?.slotId)
        assertEquals("editor", fromLegacy?.role)
        assertFalse(fromLegacy?.toJson()?.has("displayName") ?: false)
    }

    @Test
    fun display_detectedNameSelaluMenang() {
        assertEquals("Dhy Asli", RelayRoom.Display.displayName("Dhy Asli"))
        assertEquals("Dhy Asli", RelayRoom.Display.displayName("  Dhy Asli  "))
    }

    @Test
    fun display_namaBelumTerdeteksi_tampilMendeteksi() {
        assertEquals("Mendeteksi…", RelayRoom.Display.displayName(null))
        assertEquals("Mendeteksi…", RelayRoom.Display.displayName(""))
        assertEquals("Mendeteksi…", RelayRoom.Display.displayName("   "))
        assertEquals("?", RelayRoom.Display.avatarInitial(""))
        assertEquals("D", RelayRoom.Display.avatarInitial("Dhy Asli"))
    }

    @Test
    fun localMarker_danThreadUrl() {
        assertEquals("local:room_123", RelayRoom.localMarker("room_123"))
        assertTrue(RelayRoom.isLocalMarker("local:room_123"))
        assertFalse(RelayRoom.isLocalMarker("https://example.com/x"))
        assertFalse(RelayRoom.isLocalMarker("550e8400-e29b-41d4-a716-446655440000"))
        assertTrue(RelayRoom.isThreadUrl("https://muse.ai/chat/abc"))
        assertTrue(RelayRoom.isThreadUrl("http://localhost/x"))
        assertFalse(RelayRoom.isThreadUrl("local:room_123"))
    }

    @Test
    fun room_jsonRoundTrip() {
        val room = RelayRoom.Room(
            id = "room_1",
            name = "Sosmed automation",
            members = listOf(
                RelayRoom.Member("acc_dhy", "penulis"),
                RelayRoom.Member("acc_elio", "editor"),
            ),
            threadsBySlot = mapOf(
                "acc_dhy" to "local:room_1",
                "acc_elio" to "local:room_1",
            ),
            transcript = listOf(
                RelayRoom.TranscriptEntry("msg_1", "admin", "Brief", 1000L),
                RelayRoom.TranscriptEntry("msg_2", "acc_dhy", "Halo", 2000L, round = 1),
            ),
            createdAt = 1000L,
            updatedAt = 2000L,
            roundStatus = RelayRoom.RoundStatus.RUNNING,
        )
        val back = RelayRoom.Room.fromJson(room.toJson())
        assertEquals(room, back)
        assertEquals("2 Akun Aktif", back?.activeLabel)
        assertTrue(back?.allMembersMarked == true)
        assertEquals("local:room_1", back?.threadFor("acc_dhy"))
        assertNull(back?.threadFor("acc_myon"))
    }

    @Test
    fun room_fromJson_rusak_returnNull() {
        assertNull(RelayRoom.Room.fromJson(JSONObject().apply { put("id", "x") }))
        assertNull(RelayRoom.Room.fromJson(JSONObject().apply {
            put("id", "x")
            put("name", "R")
            put("members", org.json.JSONArray())
        }))
        // roundStatus tidak dikenal -> IDLE, bukan crash.
        val room = RelayRoom.Room.fromJson(JSONObject().apply {
            put("id", "r1")
            put("name", "R")
            put("members", org.json.JSONArray().apply {
                put(JSONObject().apply { put("slotId", "acc_dhy") })
            })
            put("roundStatus", "BOGUS")
            put("createdAt", 1L)
            put("updatedAt", 1L)
        })
        assertEquals(RelayRoom.RoundStatus.IDLE, room?.roundStatus)
    }

    // ------------------------------------------------------------------
    // v1.0.13 — domain per-nama + room lama ber-leaderId tetap dibuka
    // ------------------------------------------------------------------

    @Test
    fun domain_dariNamaTerdeteksi_bukanSlotId() {
        // Slot adalah kursi tetap (R4b) — domain ikut NAMA orangnya.
        // Myong duduk di acc_dhy, Dhy di acc_elio, Elio di acc_myon.
        assertEquals("YouTube + FP PodClips", RelayRoom.Domain.domainFor("Dhy Asli"))
        assertEquals("YouTube + FP PodClips", RelayRoom.Domain.domainFor("dhy"))
        assertEquals("Shopee affiliate + Neo Fix", RelayRoom.Domain.domainFor("Myong Asli"))
        // Ejaan yang dipakai user + nama tampil ("Myon Asli", slot
        // acc_myon) — regresi CI v1.0.13: dulu hanya "myong" yang
        // cocok, "myon" jatuh ke "" dan peran anggota jadi kosong.
        assertEquals("Shopee affiliate + Neo Fix", RelayRoom.Domain.domainFor("Myon Asli"))
        assertEquals("Shopee affiliate + Neo Fix", RelayRoom.Domain.domainFor("myon"))
        assertEquals("AI UGC + Shutterstock", RelayRoom.Domain.domainFor("Elio Asli"))
        assertEquals("AI UGC + Shutterstock", RelayRoom.Domain.domainFor("ELIO"))
        // Nama tak dikenal / belum terdeteksi -> tanpa domain.
        assertEquals("", RelayRoom.Domain.domainFor("Budi"))
        assertEquals("", RelayRoom.Domain.domainFor(""))
        assertEquals("", RelayRoom.Domain.domainFor(null))
    }

    @Test
    fun domain_effectiveRole_peranTersimpanMenang_laluDomain_laluAnggota() {
        assertEquals(
            "penulis naskah",
            RelayRoom.Domain.effectiveRole("penulis naskah", "Dhy Asli"),
        )
        assertEquals(
            "YouTube + FP PodClips",
            RelayRoom.Domain.effectiveRole("", "Dhy Asli"),
        )
        assertEquals("anggota", RelayRoom.Domain.effectiveRole("", "Budi"))
        assertEquals("anggota", RelayRoom.Domain.effectiveRole("   ", null))
    }

    @Test
    fun room_jsonLama_denganLeaderId_tetapDibuka_danLeaderDiabaikan() {
        // Room "sosmed" v1.0.9–v1.0.12 menyimpan leaderId — file lama
        // harus tetap bisa dibuka tanpa crash; field leader diabaikan.
        val legacy = JSONObject().apply {
            put("id", "room_sosmed")
            put("name", "sosmed")
            put("members", org.json.JSONArray().apply {
                put(JSONObject().apply { put("slotId", "acc_dhy") })
                put(JSONObject().apply { put("slotId", "acc_elio") })
                put(JSONObject().apply { put("slotId", "acc_myon") })
            })
            put("leaderId", "acc_dhy")
            put("createdAt", 1L)
            put("updatedAt", 2L)
        }
        val room = RelayRoom.Room.fromJson(legacy)
        assertEquals("room_sosmed", room?.id)
        assertEquals(3, room?.members?.size)
        assertEquals("3 Akun Aktif", room?.activeLabel)
        // Tulis ulang: kunci leaderId TIDAK ikut tersimpan lagi.
        assertFalse(room?.toJson()?.has("leaderId") ?: true)
    }

    @Test
    fun room_allMembersMarked_hanyaBilaSemuaPunyaPenanda() {
        val room = RelayRoom.Room(
            id = "room_9",
            name = "R",
            members = listOf(
                RelayRoom.Member("acc_dhy"),
                RelayRoom.Member("acc_elio"),
            ),
            threadsBySlot = mapOf("acc_dhy" to "local:room_9"),
            createdAt = 1L,
            updatedAt = 1L,
        )
        assertFalse(room.allMembersMarked)
        assertTrue(room.hasLocalMarker("acc_dhy"))
        assertFalse(room.hasLocalMarker("acc_elio"))
        assertFalse(room.hasProvenThreadUrl("acc_dhy"))
    }
}
