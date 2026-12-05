package com.masdien.musehub.core.relay

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mesin relay (R2 — v1.0.9). Logika round MURNI (tanpa jaringan,
 * tanpa Context Android di jalur utama) supaya bisa di-unit-test di
 * JVM: pengiriman per anggota disuntik lewat [RelayMemberSender].
 *
 * Desain yang sudah diputuskan (jangan diubah):
 * - TIDAK ADA chatId native. Relay bersifat STATELESS (pola ldjx7):
 *   tiap giliran = koneksi Noise baru → subscribe → kirim prompt
 *   (brief + ringkasan + transkrip terakhir + pesan baru) → terima
 *   balasan via streamer → tutup koneksi. "Chat room" hanya ada
 *   sebagai entitas lokal (transkrip di [RoomStore]); konteks
 *   menumpuk lewat prompt, bukan thread server-side.
 * - 1 room = 1 chat per akun secara logis: tiap anggota menerima
 *   prompt yang sama strukturnya ([buildTurnPrompt]).
 * - Round BERJALAN DI BACKGROUND: [startRound] bersifat blocking
 *   dan WAJIB dipanggil di luar main thread — produksi memanggilnya
 *   dari [RelayService] (foreground service, proses utama), bukan
 *   dari Activity. Status round tersimpan di Room
 *   ([RelayRoom.RoundStatus]) sehingga survive rotasi / pindah layar.
 * - SATU round dalam satu waktu (global): round kedua yang dimulai
 *   selagi ada round berjalan ditolak ([RelayRoundOutcome.ALREADY_RUNNING]).
 *   Ini menjaga giliran tetap sekuensial (klien native + cache
 *   kredensial tidak dirancang untuk dua round paralel) dan transkrip
 *   tidak tercampur.
 * - R1b — RECALL MEMORI + HEURISTIK KEPUTUSAN v1: prompt giliran
 *   membawa recall memori room — leader dapat brief lengkap, anggota
 *   lain brief terbatas peran (lihat
 *   [RelayRoomManager.memberPromptContext]); bila balasan LEADER
 *   mengandung baris "KEPUTUSAN: ..." maka baris itu dicatat sebagai
 *   fakta keputusan ke memori room ([recordDecisionLines]). Tanpa
 *   penanda itu tidak ada yang auto-dicatat.
 */
class RelayEngine(
    private val manager: RelayRoomManager,
    private val sender: RelayMemberSender,
) {

    companion object {
        /** Maks giliran (balasan anggota) per round — ikut perilaku lama. */
        const val DEFAULT_MAX_TURNS = 10

        /**
         * Batas panjang transkrip (jumlah karakter) sebelum prompt
         * giliran memakai ROLLOVER: ringkasan konteks
         * ([RelayRoomManager.buildRolloverSummary]) + 5 entri terakhir,
         * bukan riwayat penuh. Mencegah prompt membengkak tanpa batas;
         * konteks tidak pernah di-reset kosong.
         */
        const val MAX_CONTEXT_CHARS = 12_000

        /** Jumlah entri terakhir yang ikut di prompt rollover. */
        const val ROLLOVER_TAIL_ENTRIES = 5

        /** Jalan masuk produksi (manager + pengirim native asli). */
        fun forContext(context: Context): RelayEngine {
            val appContext = context.applicationContext
            return RelayEngine(
                RelayRoomManager.forContext(appContext),
                NativeRelayMemberSender(appContext),
            )
        }
    }

    private val lock = Any()

    /** RoomId round yang sedang berjalan, atau null bila tidak ada. */
    @Volatile
    var currentRoomId: String? = null
        private set

    /** True bila ada round yang sedang berjalan. */
    val isRunning: Boolean get() = currentRoomId != null

    /** Permintaan berhenti — dicek sebelum tiap giliran dimulai. */
    private val stopRequested = AtomicBoolean(false)

    // ------------------------------------------------------------------
    // Round
    // ------------------------------------------------------------------

    /**
     * Jalankan satu round di room [roomId]: kirim [adminMessage] ke
     * tiap anggota sasaran (semua anggota, atau hanya yang di-@mention
     * — lihat [parseMentionTargets]), terima balasan tiap anggota
     * lewat [sender], tambahkan tiap balasan ke transkrip room dengan
     * nama + jam anggota (nama tampil live via manager).
     *
     * BLOCKING — panggil di luar main thread (produksi: [RelayService]).
     * Giliran berjalan sekuensial (satu anggota dalam satu waktu).
     * Kegagalan satu anggota TIDAK menghentikan round: kegagalan
     * dicatat sebagai entri sistem di transkrip, round lanjut ke
     * anggota berikutnya.
     *
     * [maxTurns] = jumlah MAKSIMUM balasan anggota per round (default
     * [DEFAULT_MAX_TURNS]); satu "giliran" = satu balasan satu anggota.
     * Round berhenti saat mencapai [maxTurns], saat [stopRound]
     * dipanggil, atau saat room dihapus di tengah jalan.
     */
    fun startRound(
        roomId: String,
        adminMessage: String,
        maxTurns: Int = DEFAULT_MAX_TURNS,
        listener: RelayRoundListener? = null,
    ): RelayRoundResult {
        require(adminMessage.isNotBlank()) { "Pesan admin tidak boleh kosong." }
        require(maxTurns >= 1) { "maxTurns minimal 1." }
        synchronized(lock) {
            val running = currentRoomId
            if (running != null) {
                return RelayRoundResult(
                    roomId = roomId,
                    roundNumber = 0,
                    turnsCompleted = 0,
                    outcome = RelayRoundOutcome.ALREADY_RUNNING,
                    message = "Round lain sedang berjalan di room $running — " +
                        "tunggu selesai atau hentikan dulu.",
                )
            }
            currentRoomId = roomId
        }
        stopRequested.set(false)
        val room0 = manager.getRoom(roomId)
            ?: return finishStart(roomId, 0, RelayRoundOutcome.ROOM_NOT_FOUND, "Room tidak ditemukan.")
        val roundNumber =
            (room0.transcript.mapNotNull { it.round }.maxOrNull() ?: 0) + 1
        manager.setRoundStatus(roomId, RelayRoom.RoundStatus.RUNNING)
        // Pesan admin dicatat SEKALI di transkrip (bukan per anggota),
        // supaya rekaman round lengkap dan prompt tiap anggota sudah
        // membawa pesan ini lewat riwayat.
        manager.appendMessage(
            roomId, RelayRoom.SENDER_ADMIN, adminMessage, round = roundNumber,
        )
        val targets = parseMentionTargets(
            adminMessage, room0, manager.detectedNamesFor(room0),
        )
        var turns = 0
        var stopped = false
        var roomGone = false
        try {
            outer@ while (turns < maxTurns) {
                if (stopRequested.get()) {
                    stopped = true
                    break
                }
                for (member in targets) {
                    if (turns >= maxTurns) break
                    if (stopRequested.get()) {
                        stopped = true
                        break@outer
                    }
                    val room = manager.getRoom(roomId)
                    if (room == null) {
                        roomGone = true
                        break@outer
                    }
                    val names = manager.detectedNamesFor(room)
                    val displayName =
                        RelayRoom.Display.displayName(names[member.slotId])
                    val prompt = buildTurnPrompt(
                        room, member.slotId, adminMessage, names, roundNumber,
                    )
                    listener?.onTurnStarted(roomId, member.slotId, turns + 1)
                    val result = try {
                        sender.sendTurn(member.slotId, prompt) { partial ->
                            listener?.onTurnProgress(roomId, member.slotId, partial)
                        }
                    } catch (e: Exception) {
                        // Pengirim tidak boleh membunuh round dengan
                        // exception — ubah jadi kegagalan tercatat.
                        RelayTurnResult.Failed(e.message ?: e.javaClass.simpleName)
                    }
                    when (result) {
                        is RelayTurnResult.Replied -> {
                            manager.appendMessage(
                                roomId, member.slotId, result.text, round = roundNumber,
                            )
                            // R1b — HEURISTIK KEPUTUSAN v1 (eksplisit saja):
                            // bila balasan LEADER mengandung baris
                            // "KEPUTUSAN: ..." (format di
                            // [RoomMemory.DECISION_MARKER]), tiap baris
                            // itu dicatat sebagai fakta keputusan ke
                            // memori room. Balasan anggota BUKAN leader
                            // tidak dipindai. TANPA penanda ini tidak ada
                            // yang auto-dicatat. Kegagalan pencatatan
                            // (mis. teks pernah di-retract / tombstone)
                            // TIDAK boleh membunuh round — dilewati.
                            if (manager.isLeader(room, member.slotId)) {
                                recordDecisionLines(
                                    roomId, member.slotId, result.text,
                                )
                            }
                            result.approvalDenied?.let { summary ->
                                manager.appendMessage(
                                    roomId, RelayRoom.SENDER_ADMIN,
                                    "[Sistem] $displayName meminta izin di tengah giliran " +
                                        "($summary) — ditolak otomatis (kebijakan relay: " +
                                        "tidak ada auto-setuju). Balasan lanjutan tetap diterima.",
                                    round = roundNumber,
                                )
                            }
                        }
                        is RelayTurnResult.ApprovalDenied -> {
                            if (result.partialText.isNotBlank()) {
                                manager.appendMessage(
                                    roomId, member.slotId, result.partialText,
                                    round = roundNumber,
                                )
                            }
                            manager.appendMessage(
                                roomId, RelayRoom.SENDER_ADMIN,
                                "[Sistem] $displayName meminta izin (${result.summary}) — " +
                                    "ditolak otomatis (kebijakan relay: tidak ada " +
                                    "auto-setuju). Balasan lanjutan tidak diterima.",
                                round = roundNumber,
                            )
                        }
                        is RelayTurnResult.Failed -> {
                            manager.appendMessage(
                                roomId, RelayRoom.SENDER_ADMIN,
                                "[Sistem] Giliran $displayName gagal: ${result.reason}. " +
                                    "Round lanjut ke anggota berikutnya.",
                                round = roundNumber,
                            )
                        }
                    }
                    turns++
                    listener?.onTurnFinished(roomId, member.slotId, turns)
                }
            }
        } finally {
            manager.setRoundStatus(roomId, RelayRoom.RoundStatus.IDLE)
            synchronized(lock) {
                if (currentRoomId == roomId) currentRoomId = null
            }
            stopRequested.set(false)
        }
        val outcome = when {
            roomGone -> RelayRoundOutcome.ROOM_NOT_FOUND
            stopped -> RelayRoundOutcome.STOPPED
            else -> RelayRoundOutcome.COMPLETED
        }
        val message = when (outcome) {
            RelayRoundOutcome.COMPLETED ->
                "Round $roundNumber selesai: $turns giliran."
            RelayRoundOutcome.STOPPED ->
                "Round $roundNumber dihentikan: $turns giliran selesai."
            RelayRoundOutcome.ROOM_NOT_FOUND ->
                "Room dihapus di tengah round $roundNumber: $turns giliran selesai."
            RelayRoundOutcome.ALREADY_RUNNING -> "Round lain sedang berjalan."
        }
        val result = RelayRoundResult(roomId, roundNumber, turns, outcome, message)
        listener?.onRoundFinished(result)
        return result
    }

    /** Kembalikan [finishStart]-style result untuk jalan gagal awal. */
    private fun finishStart(
        roomId: String,
        roundNumber: Int,
        outcome: RelayRoundOutcome,
        message: String,
    ): RelayRoundResult {
        synchronized(lock) {
            if (currentRoomId == roomId) currentRoomId = null
        }
        stopRequested.set(false)
        return RelayRoundResult(roomId, roundNumber, 0, outcome, message)
    }

    /**
     * Hentikan round yang sedang berjalan di [roomId]. Efektif pada
     * batas giliran BERIKUTNYA: giliran yang sedang streaming
     * diselesaikan dulu (balasannya tetap dicatat), lalu round
     * berhenti — klien native tidak menyediakan pembatalan
     * streaming. Return true bila ada round berjalan di room itu.
     */
    fun stopRound(roomId: String): Boolean {
        if (currentRoomId != roomId) return false
        stopRequested.set(true)
        return true
    }

    // ------------------------------------------------------------------
    // Heuristik keputusan v1 (R1b)
    // ------------------------------------------------------------------

    /**
     * Ambil baris-baris keputusan dari satu balasan: baris yang
     * diawali [RoomMemory.DECISION_MARKER] ("KEPUTUSAN:", tanpa
     * memperhatikan huruf besar-kecil), isi setelah penanda yang
     * tidak kosong. Bukan penanda -> bukan keputusan (tidak ada
     * auto-catat dari teks bebas).
     */
    fun extractDecisionLines(text: String): List<String> =
        text.lines()
            .map { it.trim() }
            .filter { it.startsWith(RoomMemory.DECISION_MARKER, ignoreCase = true) }
            .map { it.substring(RoomMemory.DECISION_MARKER.length).trim() }
            .filter { it.isNotBlank() }

    /**
     * Catat tiap baris keputusan dari balasan leader ke memori room
     * ([RelayRoomManager.recordDecision], sumber "KEPUTUSAN: dari
     * balasan leader"). Kegagalan satu baris (tombstone, manager
     * tanpa memoryStore) dilewati — round tidak boleh crash karena
     * pencatatan memori.
     */
    private fun recordDecisionLines(roomId: String, leaderSlotId: String, text: String) {
        for (line in extractDecisionLines(text)) {
            try {
                manager.recordDecision(
                    roomId = roomId,
                    text = line,
                    source = "KEPUTUSAN: dari balasan leader",
                    createdBy = leaderSlotId,
                )
            } catch (e: Exception) {
                // Sengaja ditelan: pencatatan memori tidak boleh
                // membunuh round (tombstone / store tidak terpasang).
            }
        }
    }

    // ------------------------------------------------------------------
    // Target giliran: @mention
    // ------------------------------------------------------------------

    /**
     * Sasaran giliran dari [adminMessage]: bila pesan menyebut
     * `@NamaAnggota` (nama tampil live / nama terdeteksi / nama depan /
     * slotId, tanpa memperhatikan huruf besar-kecil), HANYA anggota
     * yang disebut yang mendapat giliran — anggota lain dilewati.
     * Bila tidak ada mention yang cocok dengan anggota mana pun,
     * SEMUA anggota mendapat giliran (broadcast). Anggota yang
     * namanya belum terdeteksi ("Mendeteksi…") tidak bisa di-mention
     * dengan nama — sebut slotId-nya, atau tunggu namanya terdeteksi.
     *
     * RESOLUSI MENTION HANYA TRANSIEN (R1c): nama ketikan di
     * [adminMessage] di-resolusi ke slotId SEGAR tiap round dari nama
     * terdeteksi live saat itu — hasilnya (daftar slotId sasaran)
     * tidak pernah disimpan sebagai identitas, dan nama tampil TIDAK
     * PERNAH dipakai sebagai key penyimpanan / routing / atribusi
     * (transkrip + audit + memori selalu keyed by slotId / roomId).
     * Bila nama berubah, mention nama lama otomatis tidak cocok lagi
     * (→ broadcast) — tidak ada pemetaan nama lama yang tersimpan.
     *
     * AMBIGUITAS NAMA (R1c): satu kandidat nama (tampil / terdeteksi /
     * nama depan) hanya menarget anggota bila UNIK di room. Bila dua
     * anggota punya nama tampil yang sama (atau nama depan yang sama),
     * mention nama itu AMBIGU — keduanya TIDAK cocok lewat nama dan
     * round jadi broadcast; sebut nama LENGKAP yang unik (bila ada)
     * atau slotId untuk menarget satu anggota. slotId selalu unik,
     * jadi mention @slotId selalu menarget pemiliknya.
     */
    fun parseMentionTargets(
        adminMessage: String,
        room: RelayRoom.Room,
        detectedNameBySlot: Map<String, String> = emptyMap(),
    ): List<RelayRoom.Member> {
        val names = RelayRoom.Display.memberNames(room, detectedNameBySlot)
        // Kandidat NAMA per anggota (transien — dihitung segar tiap
        // round dari nama live; tidak pernah disimpan). Anggota yang
        // namanya belum terdeteksi tidak punya kandidat nama, tapi
        // tetap bisa di-mention lewat slotId (lihat filter di bawah).
        val nameCandidates: Map<String, Set<String>> =
            room.members.associate { member ->
                val display = names.getValue(member.slotId)
                val candidates = mutableSetOf<String>()
                if (display != RelayRoom.Display.DETECTING_LABEL) {
                    candidates += display
                    val raw = (detectedNameBySlot[member.slotId] ?: "").trim()
                    if (raw.isNotBlank()) candidates += raw
                    val firstName = display.substringBefore(" ").trim()
                    if (firstName.isNotBlank()) candidates += firstName
                }
                member.slotId to candidates
            }
        // Hitung pemilik tiap kandidat nama: hanya nama dengan SATU
        // pemilik yang boleh menarget (nama milik ≥2 anggota = ambigu).
        val ownersByName: Map<String, Int> =
            nameCandidates.values.flatten()
                .groupingBy { it.lowercase() }
                .eachCount()
        val matched = room.members.filter { member ->
            // slotId selalu unik — mention @slotId menarget pemiliknya,
            // termasuk bila namanya belum terdeteksi ("Mendeteksi…").
            if (containsMention(adminMessage, member.slotId)) return@filter true
            nameCandidates.getValue(member.slotId).any { name ->
                ownersByName[name.lowercase()] == 1 &&
                    containsMention(adminMessage, name)
            }
        }
        return if (matched.isEmpty()) room.members else matched
    }

    /** True bila [text] mengandung "@[name]" (case-insensitive). */
    private fun containsMention(text: String, name: String): Boolean {
        val needle = "@$name"
        var from = 0
        while (true) {
            val idx = text.indexOf(needle, from, ignoreCase = true)
            if (idx < 0) return false
            val after = idx + needle.length
            // Batas sesudah nama: akhir teks, spasi, atau tanda baca —
            // "@Budi" tidak boleh cocok dengan "@Budiman".
            if (after >= text.length || !text[after].isLetterOrDigit()) return true
            from = idx + 1
        }
    }

    // ------------------------------------------------------------------
    // Prompt giliran
    // ------------------------------------------------------------------

    /** True bila transkrip sudah terlalu panjang untuk konteks penuh. */
    fun needsRollover(room: RelayRoom.Room): Boolean =
        room.transcript.sumOf { it.text.length } > MAX_CONTEXT_CHARS

    /**
     * Prompt SATU giliran untuk akun [slotId]: konteks room +
     * pesan admin ronde ini. Jalur normal memakai
     * [RelayRoomManager.memberPromptContext] (brief/peran + recall
     * memori room: lengkap untuk leader, terbatas peran untuk anggota
     * + riwayat terakhir). Bila transkrip terlalu panjang
     * ([needsRollover]), riwayat diganti ringkasan rollover
     * ([RelayRoomManager.buildRolloverSummary] — kini memuat fakta
     * memori aktif + transkrip terakhir) + 5 entri terakhir —
     * konteks tidak pernah di-reset kosong.
     */
    fun buildTurnPrompt(
        room: RelayRoom.Room,
        slotId: String,
        adminMessage: String,
        detectedNameBySlot: Map<String, String> = emptyMap(),
        roundNumber: Int = 1,
    ): String {
        val names = RelayRoom.Display.memberNames(room, detectedNameBySlot)
        val myName = names[slotId] ?: slotId
        val context = if (needsRollover(room)) {
            val member = room.members.firstOrNull { it.slotId == slotId }
                ?: throw IllegalArgumentException("Slot $slotId bukan anggota room.")
            val myRole = member.role.ifBlank { "anggota" }
            val others = room.members.filter { it.slotId != slotId }.joinToString(", ") { m ->
                val role = m.role.ifBlank { "anggota" }
                "${names.getValue(m.slotId)} ($role)"
            }
            val tail = room.transcript.takeLast(ROLLOVER_TAIL_ENTRIES)
            val tailText = tail.joinToString("\n") { e ->
                val who = if (e.isAdmin) "Admin" else names[e.sender] ?: e.sender
                "- $who: ${e.text.take(300)}"
            }
            buildString {
                append("Kamu berada di room relay \"${room.name}\" (lanjutan setelah rollover).\n")
                append("Peranmu: $myRole.\n")
                append("Anggota lain: $others.\n")
                append(manager.buildRolloverSummary(room, detectedNameBySlot))
                append("\nPercakapan terakhir:\n")
                append(tailText)
            }
        } else {
            manager.memberPromptContext(room, slotId, detectedNameBySlot)
        }
        return buildString {
            append(context)
            append("\n\nPesan Admin (ronde $roundNumber):\n")
            append(adminMessage)
            append("\n\nBalas sebagai $myName sesuai peranmu, lanjutkan percakapan room ini.")
        }
    }
}

/**
 * Pengirim SATU giliran ke SATU anggota — dipisah dari [RelayEngine]
 * supaya logika round bisa di-unit-test tanpa jaringan (mock).
 * Implementasi produksi: [NativeRelayMemberSender] (jalur native
 * yang sudah terbukti live di PoC M4/M5).
 */
interface RelayMemberSender {
    /**
     * Kirim [prompt] ke akun [slotId] dan terima balasan lengkapnya.
     * [onProgress] menerima teks balasan sejauh ini saat streaming
     * (boleh null). Implementasi TIDAK BOLEH melempar untuk kegagalan
     * protokol — kembalikan [RelayTurnResult.Failed]; exception yang
     * lolos tetap ditangkap [RelayEngine] supaya round tidak crash.
     */
    fun sendTurn(
        slotId: String,
        prompt: String,
        onProgress: ((String) -> Unit)? = null,
    ): RelayTurnResult
}

/** Hasil satu giliran ke satu anggota. */
sealed class RelayTurnResult {
    /** Balasan lengkap diterima. [approvalDenied] = ringkasan izin yang ditolak otomatis di tengah giliran (bila ada). */
    data class Replied(val text: String, val approvalDenied: String? = null) : RelayTurnResult()

    /**
     * Giliran gagal (sesi kedaluwarsa, lease/token gagal, jaringan,
     * dsb). [reason] tampil di entri sistem transkrip — JANGAN berisi
     * secret (token/cookie/URL lengkap).
     */
    data class Failed(val reason: String) : RelayTurnResult()

    /**
     * Model meminta izin di tengah giliran dan izin itu DITOLAK
     * otomatis (kebijakan relay) — balasan lanjutan tidak diterima.
     * [partialText] = balasan sejauh ini (dicatat apa adanya bila
     * tidak kosong).
     */
    data class ApprovalDenied(val summary: String, val partialText: String) : RelayTurnResult()
}

/** Hasil satu round. */
enum class RelayRoundOutcome {
    COMPLETED,
    STOPPED,
    ALREADY_RUNNING,
    ROOM_NOT_FOUND,
}

data class RelayRoundResult(
    val roomId: String,
    val roundNumber: Int,
    val turnsCompleted: Int,
    val outcome: RelayRoundOutcome,
    val message: String,
)

/**
 * Pengamat jalannya round (untuk notifikasi foreground service R2 /
 * UI R3). Semua callback dipanggil dari thread worker round, BUKAN
 * main thread. Default no-op supaya pemanggil boleh mengisi sebagian.
 */
interface RelayRoundListener {
    fun onTurnStarted(roomId: String, slotId: String, turnNumber: Int) {}
    fun onTurnProgress(roomId: String, slotId: String, partialText: String) {}
    fun onTurnFinished(roomId: String, slotId: String, turnsCompleted: Int) {}
    fun onRoundFinished(result: RelayRoundResult) {}
}
