package com.masdien.musehub.ui.relay

import com.masdien.musehub.core.relay.RelayRoom

/**
 * Status koneksi anggota room (v1.0.16) — logika MURNI JVM, tanpa
 * Compose / Context Android, supaya bisa di-unit-test.
 *
 * Keputusan tampilan (perintah user 6 Des 2026 14:07 WIB):
 * - Round paralel jalan di latar belakang — TIDAK ADA lagi tampilan
 *   status round di UI (bar "Round berjalan", spanduk "X sedang
 *   menulis", chip "Round berjalan" di daftar room, dan suffix
 *   "• Round berjalan" di header semuanya dihapus).
 * - Yang tampil sebagai pengganti: STATUS KONEKSI tiap anggota.
 *   Header chat grup menunjukkan ringkasan online/offline; ketuk
 *   header → dialog daftar anggota dengan statusnya.
 * - Hanya kegagalan KONEKSI yang memunculkan notifikasi mengambang
 *   ("Agen X terputus") — round normal tidak memunculkan apa-apa.
 *
 * Definisi online/offline — dari sinyal yang tersedia (tidak ada
 * sinyal lain yang bisa dibaca dari aplikasi):
 * - ONLINE: anggota sedang streaming (koneksi terbukti hidup), ATAU
 *   hasil giliran terakhirnya berhasil (balasan tercatat), ATAU
 *   belum pernah ada giliran tapi sesi akunnya masih login.
 * - OFFLINE: hasil giliran terakhirnya "Giliran X gagal" (apa pun
 *   alasannya), ATAU sesi akunnya sudah berakhir / tidak login.
 * Alasan offline ditampilkan singkat (lihat [shortReason]).
 *
 * Sumber hasil giliran: transkrip room (entri sistem "[Sistem]
 * Giliran <Nama> gagal: <alasan>. Anggota lain tetap berjalan."
 * ditulis [RelayEngine] tiap giliran gagal; balasan anggota
 * tercatat sebagai entri biasa). Tidak ada state baru di store —
 * status dihitung ulang dari transkrip + kartu live + state sesi
 * tiap refresh polling 2 detik.
 */
object MemberConnection {

    /** Judul layar daftar room — nama baru (v1.0.16). */
    const val ROOMS_TITLE = "Agen Hub"

    enum class Status {
        ONLINE,
        OFFLINE,
    }

    /** Status koneksi satu anggota, siap tampil di dialog status. */
    data class MemberStatus(
        val slotId: String,
        val displayName: String,
        val role: String,
        val status: Status,
        /**
         * Detail singkat: online → "Sedang menjawab" / "Terakhir
         * menjawab HH:mm" / "Siap"; offline → alasan singkat
         * ([shortReason]).
         */
        val detail: String,
    )

    /** Satu kegagalan koneksi yang tercatat di transkrip. */
    data class FailureEvent(
        /** Id entri transkrip (untuk menandai sudah ditutup). */
        val entryId: String,
        val slotId: String,
        val displayName: String,
        val reason: String,
        val timestampMs: Long,
    )

    /**
     * True bila [reason] adalah kegagalan KONEKSI: koneksi WebSocket
     * Noise tidak terbentuk, sesi Muse kedaluwarsa, atau cookie sesi
     * tidak ditemukan. Alasan gagal lain (bukan koneksi) tetap
     * membuat status anggota OFFLINE, tapi TIDAK memunculkan
     * notifikasi mengambang "terputus" (perintah user: notif hanya
     * untuk kegagalan koneksi).
     */
    fun isConnectionFailure(reason: String): Boolean =
        reason.startsWith("Koneksi WebSocket Noise gagal") ||
            reason.contains("Sesi Muse kedaluwarsa") ||
            reason.startsWith("Cookie sesi Muse tidak ditemukan")

    /**
     * Alasan singkat untuk dialog status / banner terputus — tanpa
     * detail teknis panjang (tanpa URL/token; alasan asli memang
     * tidak mengandung secret).
     */
    fun shortReason(reason: String): String = when {
        reason.startsWith("Koneksi WebSocket Noise gagal") ->
            "Koneksi WebSocket gagal"
        reason.contains("Sesi Muse kedaluwarsa") ||
            reason.startsWith("Cookie sesi Muse tidak ditemukan") ->
            "Sesi berakhir — login ulang"
        else -> reason.take(80)
    }

    // ------------------------------------------------------------------
    // Parse entri kegagalan giliran dari transkrip
    // ------------------------------------------------------------------

    private const val FAILURE_PREFIX = "Giliran "
    private const val FAILURE_MIDDLE = " gagal: "
    private const val FAILURE_SUFFIX = ". Anggota lain tetap berjalan."

    /**
     * Parse satu entri transkrip menjadi (slotId, nama tampil,
     * alasan) bila itu entri kegagalan giliran ("[Sistem] Giliran
     * <Nama> gagal: <alasan>. Anggota lain tetap berjalan.");
     * null bila bukan entri kegagalan / namanya tidak bisa dipetakan
     * ke anggota room ([displayNameBySlot]).
     */
    fun parseFailureEntry(
        entry: RelayRoom.TranscriptEntry,
        displayNameBySlot: Map<String, String>,
    ): Triple<String, String, String>? {
        if (!entry.isAdmin) return null
        val text = entry.text.trim().removePrefix(RoomDisplay.SYSTEM_PREFIX).trim()
        if (!text.startsWith(FAILURE_PREFIX)) return null
        val rest = text.removePrefix(FAILURE_PREFIX)
        val middleIdx = rest.indexOf(FAILURE_MIDDLE)
        if (middleIdx < 0) return null
        val name = rest.substring(0, middleIdx).trim()
        if (name.isEmpty()) return null
        val slotId = displayNameBySlot.entries.firstOrNull { it.value == name }?.key
            ?: return null
        var reason = rest.substring(middleIdx + FAILURE_MIDDLE.length).trim()
        reason = reason.removeSuffix(FAILURE_SUFFIX).trim()
        if (reason.isEmpty()) return null
        return Triple(slotId, name, reason)
    }

    /**
     * Semua kegagalan KONEKSI di transkrip [room], urut waktu menaik.
     * Entri gagal yang BUKAN kegagalan koneksi tidak masuk daftar
     * ini (tidak memunculkan notifikasi "terputus").
     */
    fun connectionFailures(
        room: RelayRoom.Room,
        displayNameBySlot: Map<String, String>,
    ): List<FailureEvent> = room.transcript.mapNotNull { entry ->
        val parsed = parseFailureEntry(entry, displayNameBySlot) ?: return@mapNotNull null
        val (slotId, name, reason) = parsed
        if (!isConnectionFailure(reason)) return@mapNotNull null
        FailureEvent(entry.id, slotId, name, reason, entry.timestamp)
    }.sortedBy { it.timestampMs }

    /**
     * Kegagalan koneksi terbaru yang BELUM ditutup user DAN anggotanya
     * belum pulih (belum ada balasan dari anggota itu sesudah
     * kegagalan) — untuk banner mengambang "Agen X terputus".
     * Null bila tidak ada (semua sudah ditutup / sudah pulih / tidak
     * ada kegagalan koneksi).
     */
    fun latestDisconnect(
        room: RelayRoom.Room,
        displayNameBySlot: Map<String, String>,
        dismissedEntryIds: Set<String>,
    ): FailureEvent? {
        val failures = connectionFailures(room, displayNameBySlot)
        for (i in failures.indices.reversed()) {
            val failure = failures[i]
            if (failure.entryId in dismissedEntryIds) continue
            // Pulih: anggota itu sudah menjawab sesudah kegagalan ini.
            val recovered = room.transcript.any { entry ->
                entry.sender == failure.slotId && entry.timestamp > failure.timestampMs
            }
            if (recovered) continue
            return failure
        }
        return null
    }

    // ------------------------------------------------------------------
    // Status tiap anggota
    // ------------------------------------------------------------------

    /**
     * Status koneksi tiap anggota [room], urut anggota.
     *
     * [streamingSlotIds] = slot yang kartu live-nya sedang STREAMING
     * (koneksi terbukti hidup — selalu ONLINE).
     * [loggedInBySlot] = sesi akun masih login per slot; kunci yang
     * belum dimuat dianggap login (default aman: jangan menuduh
     * offline sebelum state sesi benar-benar dibaca).
     */
    fun deriveStatuses(
        room: RelayRoom.Room,
        displayNameBySlot: Map<String, String>,
        streamingSlotIds: Set<String>,
        loggedInBySlot: Map<String, Boolean>,
    ): List<MemberStatus> = room.members.map { member ->
        val displayName = displayNameBySlot[member.slotId]
            ?: RelayRoom.Display.DETECTING_LABEL
        when {
            member.slotId in streamingSlotIds -> MemberStatus(
                slotId = member.slotId,
                displayName = displayName,
                role = member.role,
                status = Status.ONLINE,
                detail = "Sedang menjawab",
            )
            else -> {
                var outcome: MemberStatus? = null
                // Hasil terakhir anggota ini (dari belakang): balasan
                // tercatat → online; entri "Giliran gagal" → offline.
                // Entri lain (pesan admin, "meminta izin", dsb.)
                // dilewati — bukan hasil giliran anggota ini.
                for (entry in room.transcript.asReversed()) {
                    if (entry.sender == member.slotId) {
                        outcome = MemberStatus(
                            slotId = member.slotId,
                            displayName = displayName,
                            role = member.role,
                            status = Status.ONLINE,
                            detail = "Terakhir menjawab " +
                                RoomDisplay.formatClock(entry.timestamp),
                        )
                        break
                    }
                    val parsed = parseFailureEntry(entry, displayNameBySlot)
                    if (parsed != null && parsed.first == member.slotId) {
                        outcome = MemberStatus(
                            slotId = member.slotId,
                            displayName = displayName,
                            role = member.role,
                            status = Status.OFFLINE,
                            detail = shortReason(parsed.third),
                        )
                        break
                    }
                }
                outcome ?: if (loggedInBySlot[member.slotId] != false) {
                    MemberStatus(
                        slotId = member.slotId,
                        displayName = displayName,
                        role = member.role,
                        status = Status.ONLINE,
                        detail = "Siap",
                    )
                } else {
                    MemberStatus(
                        slotId = member.slotId,
                        displayName = displayName,
                        role = member.role,
                        status = Status.OFFLINE,
                        detail = "Sesi berakhir — login ulang",
                    )
                }
            }
        }
    }

    /**
     * Subjudul header chat grup: label akun aktif + ringkasan
     * online/offline, mis. "3 Akun Aktif • Semua online" atau
     * "3 Akun Aktif • 2 online, 1 offline". TIDAK PERNAH menyebut
     * round — status round tidak lagi dirender di mana pun.
     */
    fun headerSubtitle(activeLabel: String, statuses: List<MemberStatus>): String {
        if (statuses.isEmpty()) return activeLabel
        val online = statuses.count { it.status == Status.ONLINE }
        val offline = statuses.size - online
        return when {
            offline == 0 -> "$activeLabel • Semua online"
            online == 0 -> "$activeLabel • Semua offline"
            else -> "$activeLabel • $online online, $offline offline"
        }
    }

    /**
     * Panduan koneksi ulang + cara pakai grup chat (bahasa Indonesia,
     * singkat) — dibuka dari tombol 'i' di baris anggota yang
     * offline di dialog status.
     */
    fun reconnectGuide(status: MemberStatus): String {
        val firstName = status.displayName.substringBefore(" ").trim()
            .ifBlank { status.displayName }
        return buildString {
            append("Kenapa terputus?\n")
            append("${status.detail}.\n\n")
            append("Cara koneksi ulang:\n")
            append("1. Buka tab akun $firstName dari Dashboard dan ")
            append("pastikan akun masih login. Bila muncul halaman ")
            append("login atau peringatan sesi berakhir, login ulang.\n")
            append("2. Kembali ke room ini lalu kirim pesan baru — ")
            append("atau sebut agen itu langsung, mis. ")
            append("\"@$firstName lanjutkan tugasmu\".\n")
            append("3. Bila tetap gagal, periksa koneksi internet ")
            append("lalu coba lagi beberapa saat — kegagalan koneksi ")
            append("sesaat biasanya pulih sendiri.\n\n")
            append("Cara pakai grup chat:\n")
            append("• Kirim pesan ke semua agen sekaligus — tiap agen ")
            append("menjawab sesuai perannya (atau dari konteks room bila tanpa peran), barengan.\n")
            append("• @all — semua agen menjawab.\n")
            append("• @$firstName — hanya agen itu yang menjawab.\n")
            append("• Agen yang sedang offline tidak menjawab sampai ")
            append("koneksinya pulih; pesannya tetap tercatat di room.")
        }
    }
}
