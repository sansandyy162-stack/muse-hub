package com.masdien.musehub.ui.relay

import com.masdien.musehub.core.relay.RelayRoom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logika tampilan room relay (R3 — v1.0.9). MURNI JVM, tanpa
 * Compose / Context Android, supaya bisa di-unit-test.
 *
 * Aturan tampil yang dikunci di sini (bukan di composable):
 * - Entri transkrip dipetakan ke tiga jenis tampilan: kartu anggota
 *   (satu giliran relay), bubble admin (pesan user, rata kanan),
 *   dan catatan sistem (entri "[Sistem]", teks kecil di tengah).
 *   Nama kartu SELALU dari [displayNameBySlot] yang di-resolve live
 *   oleh pemanggil (`RelayRoomManager.displayNameFor`) — JANGAN
 *   pernah menebak nama dari slotId (temuan R4b).
 * - Satu round dalam satu waktu (global, R2): bila ada round lain
 *   yang berjalan, tombol kirim diblokir dengan penjelasan.
 * - Status RUNNING yang basi: room RUNNING tapi service relay tidak
 *   berjalan (sistem membunuh service di tengah round — tidak ada
 *   pemulihan otomatis, R2). UI harus menampilkan keadaan itu
 *   dengan jujur + menawarkan reset status ke IDLE.
 */
object RoomDisplay {

    /** Awalan entri sistem di transkrip (ditulis R2 / service). */
    const val SYSTEM_PREFIX = "[Sistem]"

    /** Palet aksen avatar per slot — sama seperti kartu dashboard. */
    val AVATAR_ACCENTS = longArrayOf(
        0xFF22C55E, // hijau
        0xFF3B82F6, // biru
        0xFFA855F7, // ungu
        0xFF06B6D4, // cyan
        0xFFF59E0B, // amber
    )

    /** Warna aksen avatar yang deterministik untuk satu slotId. */
    fun avatarAccentArgb(slotId: String): Long {
        val idx = (slotId.hashCode() and Int.MAX_VALUE) % AVATAR_ACCENTS.size
        return AVATAR_ACCENTS[idx]
    }

    /** Jam "HH:mm" (zona waktu perangkat), mis. "10:15". */
    fun formatClock(timestampMs: Long): String =
        SimpleDateFormat("HH:mm", Locale("in", "ID")).format(Date(timestampMs))

    /** Entri transkrip terakhir, atau null bila room belum punya pesan. */
    fun lastMessage(room: RelayRoom.Room): RelayRoom.TranscriptEntry? =
        room.transcript.lastOrNull()

    /**
     * Cuplikan pesan terakhir untuk daftar room (satu baris, maks
     * [maxLength] karakter). Entri sistem ditampilkan apa adanya
     * (tanpa awalan "[Sistem]") supaya ringkas.
     */
    fun lastMessageSnippet(room: RelayRoom.Room, maxLength: Int = 140): String {
        val last = lastMessage(room) ?: return "Belum ada pesan"
        val text = last.text.trim().removePrefix(SYSTEM_PREFIX).trim()
        val who = if (last.isAdmin) "Admin" else null
        val body = text.take(maxLength)
        return if (who != null) "$who: $body" else body
    }

    // ------------------------------------------------------------------
    // Pemetaan transkrip -> tampilan
    // ------------------------------------------------------------------

    /** Satu baris tampilan di layar chat room. */
    sealed class RoomMessageItem {
        /** Kartu satu giliran relay (kiri, border gradien). */
        data class MemberMessage(
            val slotId: String,
            val displayName: String,
            val initial: String,
            val role: String,
            val text: String,
            val clock: String,
            val round: Int?,
        ) : RoomMessageItem()

        /** Bubble admin/user (rata kanan, gradien ungu-biru). */
        data class AdminMessage(
            val text: String,
            val clock: String,
            val round: Int?,
        ) : RoomMessageItem()

        /** Catatan sistem (tengah, teks kecil abu-abu). */
        data class SystemMessage(
            val text: String,
            val clock: String,
            val round: Int?,
        ) : RoomMessageItem()
    }

    /**
     * Petakan seluruh transkrip room ke baris tampilan.
     * [displayNameBySlot] = nama tampil LIVE per slotId anggota
     * (dari `RelayRoomManager.displayNameFor`); slot yang tidak ada
     * di peta tampil sebagai [RelayRoom.Display.DETECTING_LABEL].
     */
    fun mapTranscript(
        room: RelayRoom.Room,
        displayNameBySlot: Map<String, String>,
    ): List<RoomMessageItem> {
        val roles = room.members.associate { it.slotId to it.role }
        return room.transcript.map { entry ->
            val clock = formatClock(entry.timestamp)
            when {
                entry.isAdmin && entry.text.trimStart().startsWith(SYSTEM_PREFIX) ->
                    RoomMessageItem.SystemMessage(
                        text = entry.text.trim().removePrefix(SYSTEM_PREFIX).trim(),
                        clock = clock,
                        round = entry.round,
                    )
                entry.isAdmin ->
                    RoomMessageItem.AdminMessage(
                        text = entry.text,
                        clock = clock,
                        round = entry.round,
                    )
                else -> {
                    val displayName = displayNameBySlot[entry.sender]
                        ?: RelayRoom.Display.DETECTING_LABEL
                    RoomMessageItem.MemberMessage(
                        slotId = entry.sender,
                        displayName = displayName,
                        initial = RelayRoom.Display.avatarInitial(displayName),
                        role = roles[entry.sender].orEmpty(),
                        text = entry.text,
                        clock = clock,
                        round = entry.round,
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Status kirim / round
    // ------------------------------------------------------------------

    /** Keputusan tombol kirim di layar room. */
    sealed class SendState {
        /** Boleh kirim. */
        object Ready : SendState()

        /** Pesan kosong. */
        object EmptyMessage : SendState()

        /** Round sedang berjalan DI room ini — kirim diganti tombol Berhenti. */
        object OwnRoundRunning : SendState()

        /** Round sedang berjalan di room LAIN — satu round dalam satu waktu (R2). */
        data class OtherRoundRunning(val roomName: String) : SendState()
    }

    /**
     * Status tombol kirim untuk [room] saat ini.
     * [otherRunningRoomName] = nama room lain yang statusnya RUNNING,
     * atau null bila tidak ada round lain yang berjalan.
     */
    fun sendState(
        room: RelayRoom.Room,
        otherRunningRoomName: String?,
        message: String,
    ): SendState = when {
        room.roundStatus == RelayRoom.RoundStatus.RUNNING -> SendState.OwnRoundRunning
        otherRunningRoomName != null -> SendState.OtherRoundRunning(otherRunningRoomName)
        message.isBlank() -> SendState.EmptyMessage
        else -> SendState.Ready
    }

    /**
     * True bila status room RUNNING tapi service relay TIDAK berjalan
     * — round terpotong karena sistem membunuh service (R2: tidak ada
     * pemulihan otomatis). UI menampilkan keadaan ini + menawarkan
     * reset status ke IDLE; JANGAN biarkan UI macet di RUNNING.
     */
    fun isStaleRunning(room: RelayRoom.Room, serviceRunning: Boolean): Boolean =
        room.roundStatus == RelayRoom.RoundStatus.RUNNING && !serviceRunning

    /** Penjelasan singkat untuk [SendState] yang memblokir kirim. */
    fun blockedExplanation(state: SendState): String? = when (state) {
        is SendState.OtherRoundRunning ->
            "Round sedang berjalan di room \"${state.roomName}\" — " +
                "satu round dalam satu waktu. Tunggu selesai atau hentikan dulu."
        SendState.OwnRoundRunning ->
            "Round sedang berjalan — giliran yang sedang streaming " +
                "diselesaikan dulu, lalu round berhenti di batas giliran berikutnya."
        SendState.EmptyMessage -> null
        SendState.Ready -> null
    }

    // ------------------------------------------------------------------
    // Leader room (keputusan user 6 Des 2026, 00:25 WIB + generisitas
    // 6 Des 00:42 WIB)
    // ------------------------------------------------------------------

    /**
     * Leader = peran per-room yang memegang memori room; bisa akun
     * mana saja dan bisa diganti kapan saja tanpa kehilangan memori
     * (memori = store aplikasi, bukan chat akun).
     *
     * GENERIK (6 Des 00:42 WIB): TIDAK ADA leader default dan TIDAK
     * ADA akun default — nama akun di setup user ini bukan patokan,
     * pengguna lain punya akun lain. Pemilihan leader HARUS eksplisit
     * (user mengetuk satu anggota); tidak ada pre-select anggota
     * pertama. [leaderIsValid] adalah satu-satunya aturan leader di
     * lapisan tampilan: pilihan valid = slotId yang dipilih user DAN
     * masih anggota yang dicentang. Resolusi leader room yang sudah
     * jadi ada di model ([RelayRoom.Room.effectiveLeaderId] —
     * migrasi room lama tanpa leaderId, wilayah core/relay).
     */
    fun leaderIsValid(
        leaderSlotId: String?,
        selectedSlotIds: Set<String>,
    ): Boolean = leaderSlotId != null && leaderSlotId in selectedSlotIds

    // ------------------------------------------------------------------
    // Label kursi netral (kesimpulan verifikasi R4, 6 Des 00:43 WIB)
    // ------------------------------------------------------------------

    /**
     * Label kursi netral per slotId — "Slot N" (1-based, urut
     * registry slot tetap).
     *
     * JANGAN PERNAH menampilkan suffix slot mentah (acc_dhy /
     * acc_elio / acc_myon) sebagai identitas anggota: itu label lama
     * yang menyesatkan — kursi tetap, penghuninya yang bergeser
     * (Myong↔acc_dhy, Dhy↔acc_elio, Elio↔acc_myon adalah DESAIN,
     * bukan bug). Anggota ditampilkan dengan nama tampil live
     * (detectedName) + avatar saja; bila info kursi perlu
     * ditunjukkan, pakai label netral ini. Identitas anggota
     * dipegang slotId DI BALIK LAYAR; nama hanya label.
     */
    fun slotLabels(orderedSlotIds: List<String>): Map<String, String> =
        orderedSlotIds.mapIndexed { index, slotId ->
            slotId to "Slot ${index + 1}"
        }.toMap()

    /** Label kursi netral satu slot ("Slot ?" bila slot tak dikenal). */
    fun slotLabel(slotId: String, labels: Map<String, String>): String =
        labels[slotId] ?: "Slot ?"

    /**
     * Ganti semua kemunculan slotId mentah dalam [text] (mis. pesan
     * peringatan/validasi dari manager yang menyebut "slot acc_dhy")
     * dengan label kursi netralnya, supaya tidak ada suffix mentah
     * yang lolos ke layar.
     */
    fun neutralizeSlotRefs(text: String, labels: Map<String, String>): String {
        var out = text
        for ((slotId, label) in labels) {
            // "slot acc_dhy" -> "Slot 1" (bukan "slot Slot 1").
            out = out.replace("slot $slotId", label)
            out = out.replace(slotId, label)
        }
        return out
    }
}
