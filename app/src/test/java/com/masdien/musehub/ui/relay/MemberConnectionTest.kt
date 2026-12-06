package com.masdien.musehub.ui.relay

import com.masdien.musehub.core.relay.RelayRoom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.0.16 — status koneksi anggota room (murni JVM):
 * round tidak lagi dirender, banner "terputus" hanya untuk
 * kegagalan koneksi, daftar online/offline dari hasil giliran +
 * sesi, dan rename "Agen Hub".
 */
class MemberConnectionTest {

    private val t0 = 1_700_000_000_000L

    private val members = listOf(
        RelayRoom.Member("acc_dhy", "YouTube + FP PodClips"),
        RelayRoom.Member("acc_elio", "AI UGC + Shutterstock"),
        RelayRoom.Member("acc_myon", "Shopee affiliate + Neo Fix"),
    )

    private val names = mapOf(
        "acc_dhy" to "Dhy",
        "acc_elio" to "Elio",
        "acc_myon" to "Myong",
    )

    private fun room(
        transcript: List<RelayRoom.TranscriptEntry> = emptyList(),
    ) = RelayRoom.Room(
        id = "room_1",
        name = "Muse Hub",
        members = members,
        transcript = transcript,
        createdAt = t0,
        updatedAt = t0,
        roundStatus = RelayRoom.RoundStatus.IDLE,
    )

    private fun entry(sender: String, text: String, ts: Long, round: Int? = null) =
        RelayRoom.TranscriptEntry(
            id = "msg_$ts-$sender",
            sender = sender,
            text = text,
            timestamp = ts,
            round = round,
        )

    private fun wsFailure(name: String, ts: Long) = entry(
        "admin",
        "[Sistem] Giliran $name gagal: Koneksi WebSocket Noise gagal " +
            "(2 percobaan: SocketTimeoutException). Anggota lain tetap berjalan.",
        ts,
    )

    private fun sessionFailure(name: String, ts: Long) = entry(
        "admin",
        "[Sistem] Giliran $name gagal: Sesi Muse kedaluwarsa — login ulang " +
            "di WebView. Anggota lain tetap berjalan.",
        ts,
    )

    private fun reply(slotId: String, ts: Long) = entry(
        slotId,
        "Progres hari ini: semua tugas domain selesai.",
        ts,
    )

    // ------------------------------------------------------------------
    // Rename "Agen Hub"
    // ------------------------------------------------------------------

    @Test
    fun roomsTitle_isAgenHub() {
        assertEquals("Agen Hub", MemberConnection.ROOMS_TITLE)
        assertFalse(MemberConnection.ROOMS_TITLE.contains("Ruang Relay"))
        assertFalse(MemberConnection.ROOMS_TITLE.contains("Relay"))
    }

    // ------------------------------------------------------------------
    // Subjudul header: hitungan online/offline, TIDAK PERNAH "Round"
    // ------------------------------------------------------------------

    private fun status(
        slotId: String,
        status: MemberConnection.Status,
    ) = MemberConnection.MemberStatus(
        slotId = slotId,
        displayName = names[slotId] ?: slotId,
        role = "",
        status = status,
        detail = "",
    )

    @Test
    fun headerSubtitle_countsAndNeverMentionsRound() {
        val allOnline = listOf(
            status("acc_dhy", MemberConnection.Status.ONLINE),
            status("acc_elio", MemberConnection.Status.ONLINE),
            status("acc_myon", MemberConnection.Status.ONLINE),
        )
        assertEquals(
            "3 Akun Aktif • Semua online",
            MemberConnection.headerSubtitle("3 Akun Aktif", allOnline),
        )
        val mixed = listOf(
            status("acc_dhy", MemberConnection.Status.ONLINE),
            status("acc_elio", MemberConnection.Status.ONLINE),
            status("acc_myon", MemberConnection.Status.OFFLINE),
        )
        assertEquals(
            "3 Akun Aktif • 2 online, 1 offline",
            MemberConnection.headerSubtitle("3 Akun Aktif", mixed),
        )
        val allOffline = listOf(
            status("acc_dhy", MemberConnection.Status.OFFLINE),
            status("acc_elio", MemberConnection.Status.OFFLINE),
        )
        assertEquals(
            "2 Akun Aktif • Semua offline",
            MemberConnection.headerSubtitle("2 Akun Aktif", allOffline),
        )
        assertEquals(
            "3 Akun Aktif",
            MemberConnection.headerSubtitle("3 Akun Aktif", emptyList()),
        )
        for (subtitle in listOf(
            MemberConnection.headerSubtitle("3 Akun Aktif", allOnline),
            MemberConnection.headerSubtitle("3 Akun Aktif", mixed),
            MemberConnection.headerSubtitle("2 Akun Aktif", allOffline),
        )) {
            assertFalse(subtitle.contains("Round"))
            assertFalse(subtitle.contains("berjalan"))
        }
    }

    // ------------------------------------------------------------------
    // Status tiap anggota
    // ------------------------------------------------------------------

    @Test
    fun deriveStatuses_streamingIsOnline() {
        val statuses = MemberConnection.deriveStatuses(
            room(), names, setOf("acc_elio"), emptyMap(),
        )
        val elio = statuses.first { it.slotId == "acc_elio" }
        assertEquals(MemberConnection.Status.ONLINE, elio.status)
        assertEquals("Sedang menjawab", elio.detail)
        // Anggota lain tanpa hasil + sesi belum dibaca → dianggap login.
        assertEquals(
            MemberConnection.Status.ONLINE,
            statuses.first { it.slotId == "acc_dhy" }.status,
        )
    }

    @Test
    fun deriveStatuses_replyIsOnline() {
        val statuses = MemberConnection.deriveStatuses(
            room(transcript = listOf(reply("acc_dhy", t0 + 1_000))),
            names, emptySet(), emptyMap(),
        )
        val dhy = statuses.first { it.slotId == "acc_dhy" }
        assertEquals(MemberConnection.Status.ONLINE, dhy.status)
        assertTrue(dhy.detail.startsWith("Terakhir menjawab "))
    }

    @Test
    fun deriveStatuses_wsFailureIsOffline() {
        val statuses = MemberConnection.deriveStatuses(
            room(transcript = listOf(wsFailure("Elio", t0 + 1_000))),
            names, emptySet(), emptyMap(),
        )
        val elio = statuses.first { it.slotId == "acc_elio" }
        assertEquals(MemberConnection.Status.OFFLINE, elio.status)
        assertEquals("Koneksi WebSocket gagal", elio.detail)
    }

    @Test
    fun deriveStatuses_sessionFailureIsOffline() {
        val statuses = MemberConnection.deriveStatuses(
            room(transcript = listOf(sessionFailure("Myong", t0 + 1_000))),
            names, emptySet(), emptyMap(),
        )
        val myong = statuses.first { it.slotId == "acc_myon" }
        assertEquals(MemberConnection.Status.OFFLINE, myong.status)
        assertEquals("Sesi berakhir — login ulang", myong.detail)
    }

    @Test
    fun deriveStatuses_noOutcome_dependsOnSession() {
        val loggedIn = mapOf(
            "acc_dhy" to true,
            "acc_elio" to false,
            "acc_myon" to true,
        )
        val statuses = MemberConnection.deriveStatuses(
            room(), names, emptySet(), loggedIn,
        )
        assertEquals(
            MemberConnection.Status.ONLINE,
            statuses.first { it.slotId == "acc_dhy" }.status,
        )
        val elio = statuses.first { it.slotId == "acc_elio" }
        assertEquals(MemberConnection.Status.OFFLINE, elio.status)
        assertEquals("Sesi berakhir — login ulang", elio.detail)
    }

    @Test
    fun deriveStatuses_failureThenReplyIsOnlineAgain() {
        val statuses = MemberConnection.deriveStatuses(
            room(
                transcript = listOf(
                    wsFailure("Elio", t0 + 1_000),
                    reply("acc_elio", t0 + 60_000),
                ),
            ),
            names, emptySet(), emptyMap(),
        )
        assertEquals(
            MemberConnection.Status.ONLINE,
            statuses.first { it.slotId == "acc_elio" }.status,
        )
    }

    // ------------------------------------------------------------------
    // Kegagalan koneksi: hanya WS / sesi yang memunculkan banner
    // ------------------------------------------------------------------

    @Test
    fun isConnectionFailure_onlyWsAndSession() {
        assertTrue(
            MemberConnection.isConnectionFailure(
                "Koneksi WebSocket Noise gagal (2 percobaan: SocketTimeoutException)",
            ),
        )
        assertTrue(
            MemberConnection.isConnectionFailure(
                "Sesi Muse kedaluwarsa — login ulang di WebView. ",
            ),
        )
        assertTrue(
            MemberConnection.isConnectionFailure(
                "Cookie sesi Muse tidak ditemukan — buka akun di WebView dan login dulu",
            ),
        )
        assertFalse(MemberConnection.isConnectionFailure("timeout."))
        assertFalse(MemberConnection.isConnectionFailure("Lease gagal."))
        assertFalse(MemberConnection.isConnectionFailure(""))
    }

    @Test
    fun connectionFailures_onlyConnectionFailuresListed() {
        val r = room(
            transcript = listOf(
                entry("admin", "Room \"Muse Hub\" dimulai.", t0),
                wsFailure("Elio", t0 + 1_000),
                // Gagal BUKAN koneksi — offline di daftar status, tapi
                // TIDAK memunculkan banner "terputus".
                entry(
                    "admin",
                    "[Sistem] Giliran Dhy gagal: timeout. " +
                        "Anggota lain tetap berjalan.",
                    t0 + 2_000,
                ),
                // "Meminta izin" bukan kegagalan giliran.
                entry(
                    "admin",
                    "[Sistem] Myong meminta izin (buka file) — ditolak otomatis.",
                    t0 + 3_000,
                ),
                sessionFailure("Myong", t0 + 4_000),
            ),
        )
        val failures = MemberConnection.connectionFailures(r, names)
        assertEquals(2, failures.size)
        assertEquals("acc_elio", failures[0].slotId)
        assertEquals("acc_myon", failures[1].slotId)
    }

    @Test
    fun latestDisconnect_newestUnrecoveredUnclosed() {
        val r = room(
            transcript = listOf(
                wsFailure("Elio", t0 + 1_000),
                sessionFailure("Myong", t0 + 2_000),
            ),
        )
        // Terbaru yang belum ditutup: Myong.
        val latest = MemberConnection.latestDisconnect(r, names, emptySet())
        assertNotNull(latest)
        assertEquals("acc_myon", latest!!.slotId)
        // Setelah ditutup, yang tampil Elio.
        val afterDismiss = MemberConnection.latestDisconnect(
            r, names, setOf(latest.entryId),
        )
        assertNotNull(afterDismiss)
        assertEquals("acc_elio", afterDismiss!!.slotId)
        // Semua ditutup → tidak ada banner.
        assertNull(
            MemberConnection.latestDisconnect(
                r, names, setOf(latest.entryId, afterDismiss.entryId),
            ),
        )
    }

    @Test
    fun latestDisconnect_recoveredMemberShowsNothing() {
        val r = room(
            transcript = listOf(
                wsFailure("Elio", t0 + 1_000),
                reply("acc_elio", t0 + 60_000),
            ),
        )
        assertNull(MemberConnection.latestDisconnect(r, names, emptySet()))
    }

    // ------------------------------------------------------------------
    // Panduan koneksi ulang
    // ------------------------------------------------------------------

    @Test
    fun reconnectGuide_containsStepsAndUsage() {
        val guide = MemberConnection.reconnectGuide(
            MemberConnection.MemberStatus(
                slotId = "acc_elio",
                displayName = "Elio",
                role = "AI UGC + Shutterstock",
                status = MemberConnection.Status.OFFLINE,
                detail = "Koneksi WebSocket gagal",
            ),
        )
        assertTrue(guide.contains("login ulang"))
        assertTrue(guide.contains("@all"))
        assertTrue(guide.contains("@Elio"))
        assertTrue(guide.contains("Cara pakai grup chat"))
        assertTrue(guide.contains("Koneksi WebSocket gagal"))
    }
}
