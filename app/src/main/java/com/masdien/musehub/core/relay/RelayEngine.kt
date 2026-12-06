package com.masdien.musehub.core.relay

import android.content.Context
import android.os.Environment
import com.masdien.musehub.core.DownloadSaver
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
 *   Ini menjaga transkrip tidak tercampur.
 * - v1.0.13 — PARALEL (ganti round-robin sebagai model
 *   utama): satu round = SATU siaran ke semua anggota sekaligus.
 *   Tiap anggota dikirimi di thread-nya sendiri (satu thread per
 *   anggota, masing-masing lewat jalur stateless yang sudah ada —
 *   koneksi native baru per anggota, kredensial/cookie per slot,
 *   jadi tidak saling berebut), dan masing-masing menjawab dari
 *   perannya (ditentukan admin; kosong = generik). TIDAK ADA urutan
 *   giliran, TIDAK
 *   ADA yang menunggu jawaban anggota lain. [maxTurns] membatasi
 *   jumlah anggota yang dihubungi dalam satu round (bukan jumlah
 *   putaran — satu anggota = satu balasan per round).
 * - v1.0.13 — TANPA LEADER, TANPA MEMORI: prompt giliran tidak lagi
 *   membawa recall memori room, dan balasan TIDAK LAGI dipindai
 *   untuk baris "KEPUTUSAN:" — tidak ada yang dicatat ke memori
 *   room dari round. Konteks tiap agen jalan lewat chat-nya
 *   masing-masing (stateless relay + konteks di prompt).
 */
class RelayEngine(
    private val manager: RelayRoomManager,
    private val sender: RelayMemberSender,
    /**
     * Folder unduhan "Muse Hub" untuk deteksi file hasil giliran
     * (v1.0.19 — [TurnFileDetector]). null = tidak ada deteksi
     * snapshot (hanya tautan di teks balasan); disuntik supaya
     * unit test JVM bisa memakai folder temp.
     */
    private val downloadsDir: File? = null,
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
            val downloadsDir = File(
                Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS,
                ),
                DownloadSaver.MUSE_HUB_SUBDIR,
            )
            return RelayEngine(
                RelayRoomManager.forContext(appContext),
                NativeRelayMemberSender(appContext),
                downloadsDir = downloadsDir,
            )
        }

        /**
         * Sasaran giliran dari [adminMessage] — MURNI (tanpa I/O),
     * dipakai [RelayEngine] dan UI room (label "Ditujukan ke").
     *
     * - `@all` (tanpa memperhatikan huruf besar-kecil) → SEMUA
     *   anggota, eksplisit. v1.0.15: dulu `@all` hanya "kebetulan"
     *   jadi broadcast karena tidak cocok dengan nama siapa pun;
     *   kini ditangani eksplisit supaya UI bisa membedakannya
     *   dari pesan tanpa mention.
     * - `@NamaAnggota` (nama tampil live / nama terdeteksi / nama
     *   depan / slotId, tanpa memperhatikan huruf besar-kecil) →
     *   HANYA anggota yang disebut — anggota lain dilewati.
     * - Bila tidak ada mention yang cocok dengan anggota mana
     *   pun, SEMUA anggota mendapat giliran (broadcast). Anggota
     *   yang namanya belum terdeteksi ("Mendeteksi…") tidak bisa
     *   di-mention dengan nama — sebut slotId-nya, atau tunggu
     *   namanya terdeteksi.
     *
     * RESOLUSI MENTION HANYA TRANSIEN (R1c): nama ketikan di
     * [adminMessage] di-resolusi ke slotId SEGAR tiap round dari
     * nama terdeteksi live saat itu — hasilnya (daftar slotId
     * sasaran) tidak pernah disimpan sebagai identitas, dan nama
     * tampil TIDAK PERNAH dipakai sebagai key penyimpanan /
     * routing / atribusi (transkrip + audit + memori selalu keyed
     * by slotId / roomId). Bila nama berubah, mention nama lama
     * otomatis tidak cocok lagi (→ broadcast) — tidak ada
     * pemetaan nama lama yang tersimpan.
     *
     * AMBIGUITAS NAMA (R1c): satu kandidat nama (tampil /
     * terdeteksi / nama depan) hanya menarget anggota bila UNIK
     * di room. Bila dua anggota punya nama tampil yang sama
     * (atau nama depan yang sama), mention nama itu AMBIGU —
     * keduanya TIDAK cocok lewat nama dan round jadi broadcast;
     * sebut nama LENGKAP yang unik (bila ada) atau slotId untuk
     * menarget satu anggota. slotId selalu unik, jadi mention
     * @slotId selalu menarget pemiliknya.
     */
    fun resolveMentionTargets(
        adminMessage: String,
        members: List<RelayRoom.Member>,
        displayNames: Map<String, String>,
        detectedNameBySlot: Map<String, String> = emptyMap(),
    ): List<RelayRoom.Member> {
        if (containsMention(adminMessage, "all")) return members
        // Kandidat NAMA per anggota (transien — dihitung segar tiap
        // round dari nama live; tidak pernah disimpan). Anggota yang
        // namanya belum terdeteksi tidak punya kandidat nama, tapi
        // tetap bisa di-mention lewat slotId (lihat filter di bawah).
        val nameCandidates: Map<String, Set<String>> =
            members.associate { member ->
                val display = displayNames[member.slotId]
                    ?: RelayRoom.Display.DETECTING_LABEL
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
        val matched = members.filter { member ->
            // slotId selalu unik — mention @slotId menarget pemiliknya,
            // termasuk bila namanya belum terdeteksi ("Mendeteksi…").
            if (containsMention(adminMessage, member.slotId)) return@filter true
            nameCandidates.getValue(member.slotId).any { name ->
                ownersByName[name.lowercase()] == 1 &&
                    containsMention(adminMessage, name)
            }
        }
        return if (matched.isEmpty()) members else matched
    }

    /** True bila [text] mengandung "@[name]" (case-insensitive). */
    fun containsMention(text: String, name: String): Boolean {
        val needle = "@$name"
        var from = 0
        while (true) {
            val idx = text.indexOf(needle, from, ignoreCase = true)
            if (idx < 0) return false
            val after = idx + needle.length
            // Batas sesudah nama: akhir teks, spasi, atau tanda baca —
            // "@Budi" tidak boleh cocok dengan "@Budiman"; "@all"
            // tidak boleh cocok dengan "@allow".
            if (after >= text.length || !text[after].isLetterOrDigit()) return true
            from = idx + 1
        }
    }

    /**
     * Label "Ditujukan ke" untuk bubble admin — null bila pesan
     * TIDAK menyebut siapa pun secara eksplisit (broadcast
     * default, tidak perlu label). "@all" → "Semua anggota";
     * "@Nama" → nama tampil anggota yang dituju (dipisah koma
     * bila beberapa). Dipakai UI saja; routing tetap lewat
     * [resolveMentionTargets] (keyed by slotId).
     */
    fun targetDescription(
        adminMessage: String,
        members: List<RelayRoom.Member>,
        displayNames: Map<String, String>,
        detectedNameBySlot: Map<String, String> = emptyMap(),
    ): String? {
        if (containsMention(adminMessage, "all")) return "Semua anggota"
        val matched = resolveMentionTargets(
            adminMessage, members, displayNames, detectedNameBySlot,
        )
        if (matched.size == members.size) return null
        return matched.joinToString(", ") { member ->
            displayNames[member.slotId]
                ?: RelayRoom.Display.DETECTING_LABEL
        }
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
     * — lihat [parseMentionTargets]) SECARA PARALEL, terima balasan
     * tiap anggota lewat [sender], tambahkan tiap balasan ke transkrip
     * room dengan nama + jam anggota (nama tampil live via manager).
     *
     * BLOCKING — panggil di luar main thread (produksi: [RelayService]).
     * Satu round = satu siaran paralel: tiap anggota jalan di
     * thread-nya sendiri (satu thread per anggota) dan menjawab sesuai
     * perannya (atau generik bila tanpa peran), tanpa menunggu anggota
     * lain. Kegagalan satu anggota
     * TIDAK menghentikan round: kegagalan dicatat sebagai entri sistem
     * di transkrip, anggota lain tetap berjalan paralel).
     *
     * [maxTurns] = jumlah MAKSIMUM anggota yang dihubungi per round
     * (default [DEFAULT_MAX_TURNS]); satu "giliran" = satu balasan
     * satu anggota, satu anggota = satu balasan per round. Round
     * berhenti saat semua anggota sasaran selesai, saat [stopRound]
     * dipanggil sebelum giliran dimulai, atau saat room dihapus di
     * tengah jalan. Giliran yang SUDAH dimulai diselesaikan dulu
     * (klien native tidak menyediakan pembatalan streaming) — stop
     * di tengah siaran paralel praktis hanya mencegah giliran yang
     * belum sempat dimulai.
     *
     * [recordAdminMessage] = true (default): pesan admin dicatat ke
     * transkrip di awal round (jalan lama — pesan dikirim saat tidak
     * ada round berjalan). false: pesan SUDAH dicatat pemanggil
     * ([RelayRoomManager.sendAdminMessage] — jalan antrean v1.0.19:
     * pesan tampil di transkrip sejak dikirim, jauh sebelum round-nya
     * jalan) — JANGAN dicatat dua kali.
     */
    fun startRound(
        roomId: String,
        adminMessage: String,
        maxTurns: Int = DEFAULT_MAX_TURNS,
        listener: RelayRoundListener? = null,
        recordAdminMessage: Boolean = true,
        /**
         * Slot anggota yang pesannya dibalas (v1.0.20 — balasan):
         * HANYA anggota ini yang mendapat giliran, TANPA perlu
         * @mention. null = aturan @mention biasa (broadcast bila
         * tidak ada mention yang cocok).
         */
        replyToSlotId: String? = null,
        /** Kutipan pesan yang dibalas (v1.0.20) — masuk konteks prompt. */
        replyToText: String? = null,
        /** Catatan lampiran admin (v1.0.20) — masuk konteks prompt. */
        attachmentNote: String? = null,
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
        // membawa pesan ini lewat riwayat — KECUALI pemanggil sudah
        // mencatatnya (jalan antrean v1.0.19: pesan tampil di
        // transkrip sejak dikirim, sebelum round-nya jalan).
        if (recordAdminMessage) {
            manager.appendMessage(
                roomId, RelayRoom.SENDER_ADMIN, adminMessage, round = roundNumber,
            )
        }
        // Sasaran = HANYA anggota yang pesannya dibalas (v1.0.20 —
        // tanpa @mention), atau semua anggota / yang di-@mention;
        // dibatasi [maxTurns] anggota per round. Balasan ke slot
        // yang bukan anggota = jatuh kembali ke aturan @mention.
        val targets = if (replyToSlotId != null &&
            room0.members.any { it.slotId == replyToSlotId }
        ) {
            room0.members.filter { it.slotId == replyToSlotId }
        } else {
            parseMentionTargets(
                adminMessage, room0, manager.detectedNamesFor(room0),
            )
        }.take(maxTurns)
        val turnsDone = AtomicInteger(0)
        val roomGone = AtomicBoolean(false)
        var stopped = false
        // v1.0.19: SATU detektor file untuk round ini (dipakai bersama
        // semua giliran paralel) — satu file lokal hanya diklaim satu
        // giliran, tidak muncul di dua kartu sekaligus.
        val fileDetector = TurnFileDetector(downloadsDir)
        try {
            if (stopRequested.get()) {
                stopped = true
            } else {
                // Satu thread per anggota — semua mulai bersamaan,
                // masing-masing lewat jalur stateless-nya sendiri.
                // Thread (bukan coroutine): startRound memang sudah
                // blocking dan dipanggil dari thread worker service;
                // thread per anggota di sini = unit paralel terkecil
                // tanpa menambah dependensi baru.
                val threads = targets.mapIndexed { index, member ->
                    Thread {
                        runTurn(
                            roomId = roomId,
                            member = member,
                            adminMessage = adminMessage,
                            roundNumber = roundNumber,
                            turnNumber = index + 1,
                            listener = listener,
                            turnsDone = turnsDone,
                            roomGone = roomGone,
                            fileDetector = fileDetector,
                            replyToSlotId = replyToSlotId,
                            replyToText = replyToText,
                            attachmentNote = attachmentNote,
                        )
                    }.apply { name = "relay-turn-$roomId-${member.slotId}" }
                }
                threads.forEach { it.start() }
                threads.forEach { it.join() }
                stopped = stopRequested.get() && turnsDone.get() < targets.size
            }
        } finally {
            manager.setRoundStatus(roomId, RelayRoom.RoundStatus.IDLE)
            synchronized(lock) {
                if (currentRoomId == roomId) currentRoomId = null
            }
            stopRequested.set(false)
        }
        val turns = turnsDone.get()
        val outcome = when {
            roomGone.get() -> RelayRoundOutcome.ROOM_NOT_FOUND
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

    /**
     * Satu giliran paralel untuk satu anggota: bangun prompt peran,
     * kirim lewat [sender], catat hasilnya ke transkrip. Dijalankan
     * di thread-nya sendiri (lihat [startRound]); pengecualian apa
     * pun di sini TIDAK BOLEH membunuh thread lain — kegagalan
     * dicatat sebagai entri sistem. [turnsDone] naik bila giliran
     * ini diproses (bukan bila room sudah hilang).
     *
     * Keputusan giliran jalan/tidak dibuat SEKALI di [startRound]
     * sebelum thread diluncurkan — begitu thread diluncurkan, giliran
     * ini SELALU diselesaikan meski [stopRound] dipanggil di tengah
     * jalan (klien native tidak menyediakan pembatalan streaming).
     * Dulu ada cek `stopRequested` di sini yang membatalkan giliran
     * yang thread-nya baru diluncurkan tapi belum sempat jalan —
     * balapan itu membuat stop di tengah siaran membatalkan giliran
     * yang sudah "jalan" dan hasil round jadi STOPPED padahal semua
     * anggota sudah menjawab (regresi v1.0.13, test stopRound).
     */
    private fun runTurn(
        roomId: String,
        member: RelayRoom.Member,
        adminMessage: String,
        roundNumber: Int,
        turnNumber: Int,
        listener: RelayRoundListener?,
        turnsDone: AtomicInteger,
        roomGone: AtomicBoolean,
        fileDetector: TurnFileDetector,
        replyToSlotId: String? = null,
        replyToText: String? = null,
        attachmentNote: String? = null,
    ) {
        val room = manager.getRoom(roomId)
        if (room == null) {
            roomGone.set(true)
            return
        }
        val names = manager.detectedNamesFor(room)
        val displayName =
            RelayRoom.Display.displayName(names[member.slotId])
        val prompt = buildTurnPrompt(
            room, member.slotId, adminMessage, names, roundNumber,
            replyToSlotId = replyToSlotId,
            replyToText = replyToText,
            attachmentNote = attachmentNote,
        )
        listener?.onTurnStarted(roomId, member.slotId, turnNumber)
        // v1.0.19: potret folder unduhan SEBELUM giliran — file yang
        // muncul selama giliran ini dilampirkan ke entri giliran ini.
        val filesBefore = fileDetector.snapshot()
        val result = try {
            sender.sendTurn(member.slotId, prompt) { partial ->
                listener?.onTurnProgress(roomId, member.slotId, partial)
            }
        } catch (e: Exception) {
            // Pengirim tidak boleh membunuh round dengan exception —
            // ubah jadi kegagalan tercatat.
            RelayTurnResult.Failed(e.message ?: e.javaClass.simpleName)
        }
        // v1.0.19: file hasil giliran — tautan di teks balasan + file
        // baru di folder unduhan selama giliran. Giliran gagal tidak
        // menghasilkan file (tidak ada teks balasan untuk dipindai).
        val attachedFiles: List<RelayRoom.AttachedFile> = when (result) {
            is RelayTurnResult.Replied ->
                fileDetector.detect(result.text, filesBefore)
            is RelayTurnResult.ApprovalDenied ->
                fileDetector.detect(result.partialText, filesBefore)
            is RelayTurnResult.Failed -> emptyList()
        }
        // Catat hasil ke transkrip. appendMessage mengembalikan null
        // bila room dihapus di tengah jalan — tandai, jangan crash.
        // (RoomStore.addTranscriptEntry @Synchronized, jadi penulisan
        // dari thread-thread paralel tidak saling menimpa.)
        fun record(
            senderId: String,
            text: String,
            files: List<RelayRoom.AttachedFile> = emptyList(),
        ): Boolean =
            manager.appendMessage(roomId, senderId, text, round = roundNumber, files = files) != null
        when (result) {
            is RelayTurnResult.Replied -> {
                if (!record(member.slotId, result.text, attachedFiles)) {
                    roomGone.set(true)
                }
                result.approvalDenied?.let { summary ->
                    record(
                        RelayRoom.SENDER_ADMIN,
                        "[Sistem] $displayName meminta izin di tengah giliran " +
                            "($summary) — ditolak otomatis (kebijakan relay: " +
                            "tidak ada auto-setuju). Balasan lanjutan tetap diterima.",
                    )
                }
            }
            is RelayTurnResult.ApprovalDenied -> {
                if (result.partialText.isNotBlank()) {
                    record(member.slotId, result.partialText, attachedFiles)
                }
                record(
                    RelayRoom.SENDER_ADMIN,
                    "[Sistem] $displayName meminta izin (${result.summary}) — " +
                        "ditolak otomatis (kebijakan relay: tidak ada " +
                        "auto-setuju). Balasan lanjutan tidak diterima.",
                )
            }
            is RelayTurnResult.Failed -> {
                record(
                    RelayRoom.SENDER_ADMIN,
                    "[Sistem] Giliran $displayName gagal: ${result.reason}. " +
                        "Anggota lain tetap berjalan.",
                )
            }
        }
        turnsDone.incrementAndGet()
        listener?.onTurnFinished(roomId, member.slotId, turnsDone.get())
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
     * streaming. Dalam mode paralel (v1.0.13) semua giliran dimulai
     * bersamaan, jadi stop di tengah siaran praktis hanya mencegah
     * giliran yang belum sempat dimulai. Return true bila ada round
     * berjalan di room itu.
     */
    fun stopRound(roomId: String): Boolean {
        if (currentRoomId != roomId) return false
        stopRequested.set(true)
        return true
    }

    // ------------------------------------------------------------------
    // Target giliran: @mention
    // ------------------------------------------------------------------

    /**
     * Sasaran giliran dari [adminMessage] (lihat
     * [Companion.resolveMentionTargets] untuk aturan lengkap):
     * `@all` → semua anggota; `@NamaAnggota` → hanya yang disebut;
     * tanpa mention yang cocok → semua anggota (broadcast).
     */
    fun parseMentionTargets(
        adminMessage: String,
        room: RelayRoom.Room,
        detectedNameBySlot: Map<String, String> = emptyMap(),
    ): List<RelayRoom.Member> {
        val names = RelayRoom.Display.memberNames(room, detectedNameBySlot)
        return resolveMentionTargets(adminMessage, room.members, names, detectedNameBySlot)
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
     * [RelayRoomManager.memberPromptContext] (peran + topik + riwayat
     * terakhir). Bila transkrip terlalu panjang ([needsRollover]),
     * riwayat diganti ringkasan rollover
     * ([RelayRoomManager.buildRolloverSummary]) + 5 entri terakhir —
     * konteks tidak pernah di-reset kosong.
     *
     * v1.0.13: tidak ada lagi recall memori / peran leader di prompt
     * — tiap anggota menjawab sesuai perannya.
     *
     * v1.0.18: peran HANYA dari yang tersimpan (admin); tanpa peran
     * = brief generik, tanpa tebakan dari nama.
     *
     * v1.0.20 — balasan + lampiran: bila pesan ini membalas jawaban
     * anggota ([replyToSlotId]/[replyToText]), prompt menyebut
     * kutipan yang dibalas dan menegaskan anggota ini satu-satunya
     * yang dituju. Bila ada lampiran ([attachmentNote]), prompt
     * menyebut nama/jenis/ukuran file — DENGAN catatan jujur bahwa
     * jalur native TIDAK punya input gambar/file (grep "image" di
     * modul native: nol hasil), jadi agen TIDAK menerima isi
     * file/gambarnya langsung, hanya info file ini.
     */
    fun buildTurnPrompt(
        room: RelayRoom.Room,
        slotId: String,
        adminMessage: String,
        detectedNameBySlot: Map<String, String> = emptyMap(),
        roundNumber: Int = 1,
        replyToSlotId: String? = null,
        replyToText: String? = null,
        attachmentNote: String? = null,
    ): String {
        val names = RelayRoom.Display.memberNames(room, detectedNameBySlot)
        val myName = names[slotId] ?: slotId
        val context = if (needsRollover(room)) {
            val member = room.members.firstOrNull { it.slotId == slotId }
                ?: throw IllegalArgumentException("Slot $slotId bukan anggota room.")
            val myRole = RelayRoom.effectiveRole(member.role)
            val others = room.members.filter { it.slotId != slotId }.joinToString(", ") { m ->
                val role = RelayRoom.effectiveRole(m.role)
                val roleLabel = if (role.isNotBlank()) " ($role)" else ""
                "${names.getValue(m.slotId)}$roleLabel"
            }
            val tail = room.transcript.takeLast(ROLLOVER_TAIL_ENTRIES)
            val tailText = tail.joinToString("\n") { e ->
                val who = if (e.isAdmin) "Admin" else names[e.sender] ?: e.sender
                "- $who: ${e.text.take(300)}"
            }
            buildString {
                append("Kamu berada di room relay \"${room.name}\" (lanjutan setelah rollover).\n")
                if (room.topic.isNotBlank()) {
                    append("Topik room: ${room.topic}\n")
                }
                if (myRole.isNotBlank()) {
                    append("Peranmu: $myRole. Kerjakan sesuai peranmu — ")
                } else {
                    append("Kamu belum punya peran tetap di room ini — jawab dari konteks ")
                    append("percakapan dan topik room. ")
                }
                append("Jawabanmu dibaca bersama jawaban anggota lain yang bekerja ")
                append("paralel di bidangnya masing-masing; jangan menunggu mereka.\n")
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
            // v1.0.20 — konteks balasan: pesan ini membalas jawaban
            // anggota; kutipan + penegasan "kamu satu-satunya yang
            // dituju" masuk prompt (routing-nya sudah dipastikan
            // di startRound — hanya anggota ini yang mendapat giliran).
            if (!replyToText.isNullOrBlank() && replyToSlotId != null) {
                val repliedName = names[replyToSlotId] ?: replyToSlotId
                append("\nKonteks balasan: Admin membalas pesan $repliedName: ")
                append("\"$replyToText\" — jawab balasan itu secara langsung; ")
                append("kamu satu-satunya anggota yang dituju kali ini.\n")
            }
            // v1.0.20 — konteks lampiran: nama/jenis/ukuran file +
            // batas jujur (jalur native tidak punya input gambar/file
            // — agen TIDAK menerima isi file/gambarnya langsung).
            // Blok ini dilewati bila catatan lampiran SAMA dengan isi
            // pesan (caption kosong → teks antrean = catatan itu).
            if (!attachmentNote.isNullOrBlank() &&
                attachmentNote.trim() != adminMessage.trim()
            ) {
                append("\nLampiran admin: $attachmentNote. Catatan: kamu ")
                append("TIDAK menerima isi file/gambarnya langsung melalui ")
                append("jalur ini — hanya info nama, jenis, dan ukuran di ")
                append("atas. Bila isi file penting untuk jawabanmu, minta ")
                append("admin menjelaskan isinya.\n")
            }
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
