package com.masdien.musehub.core.native

import java.io.IOException

/**
 * Penggerak streaming balasan (M3) — port `stream_muse_reply()`
 * ldjx7 (`protocol_muse.rs` ~baris 1930–2090).
 *
 * Siklus: baca event dari [channel] → dorong body/data ke
 * penyangga baris subscribe → proses tiap baris lewat
 * [MuseEventParser] → selesai / approval / fallback.
 *
 * Batas waktu (ikut ldjx7):
 * - hard deadline 240 dtk sejak mulai;
 * - idle deadline 90 dtk, diperpanjang ke 75 dtk tiap ada event
 *   (dibatasi hard deadline);
 * - settle +2 dtk setelah `delta.message_done` (bila tidak ada
 *   kerja tertunda) — saat settle lewat, cek approval sekali lagi,
 *   lalu selesai bila ada teks.
 * - probe approval berkala: bila tidak ada teks ≥2 dtk dan probe
 *   terakhir ≥2,5 dtk lalu, cek `GET /approvals`.
 *
 * Setelah loop berhenti (deadline / koneksi putus): cek approval
 * sekali lagi; bila ada teks → Ok; bila kosong → FallbackWebView.
 *
 * [clock] bisa disuntik (test memakai jam palsu); [channel] bisa
 * palsu (test memakai event skrip). Produksi memakai jam sistem
 * + [MuseNoiseConnection] nyata.
 */
class MuseReplyStreamer(
    private val channel: NoiseReplyChannel,
    private val clock: MuseClock = SystemMuseClock,
    private val approvalLookup: (Set<String>) -> DirectApprovalRequest? = { null },
    private val onProgress: ((String) -> Unit)? = null,
) {
    companion object {
        /** Hard deadline streaming (ldjx7: 240 detik). */
        const val HARD_DEADLINE_MS = 240_000L

        /** Idle deadline awal (ldjx7: 90 detik). */
        const val IDLE_DEADLINE_MS = 90_000L

        /** Perpanjangan idle tiap ada event (ldjx7: 75 detik). */
        const val IDLE_EXTENSION_MS = 75_000L

        /** Timeout satu kali baca event (ldjx7: 2,5 detik). */
        const val READ_TIMEOUT_MS = 2_500L

        /** Jeda antar probe approval (ldjx7: 2,5 detik). */
        const val APPROVAL_PROBE_INTERVAL_MS = 2_500L

        /** Teks dianggap diam bila tidak ada teks selama ini (ldjx7: 2 detik). */
        const val APPROVAL_PROBE_QUIET_MS = 2_000L

        /**
         * Pengaman: bila channel mengembalikan null berkali-kali
         * TANPA jam bergerak sama sekali (channel palsu/rusak yang
         * tidak memblokir), hentikan loop daripada berputar tanpa
         * henti. Soket nyata memblokir sampai timeout, jadi ini
         * tidak pernah tercapai di produksi.
         */
        const val MAX_STALLED_READS = 10_000
    }

    /**
     * Catatan bagaimana streaming selesai (M4, diagnostik):
     * "message_done → agent.status idle" (selesai via status idle),
     * "message_done → settle +2 dtk" (selesai via settle), atau
     * varian akhir-loop bila idle/settle tidak teramati. Null bila
     * streaming berakhir NeedsApproval / Fallback. Diisi di tiap
     * jalur return `Ok` di [stream].
     */
    var finishNote: String? = null
        private set

    /**
     * Jalankan streaming sampai selesai / approval / fallback.
     * [ignoredApprovalIds] = id approval yang sudah di-decide
     * (jalur resume) — tidak dilaporkan lagi.
     */
    fun stream(ignoredApprovalIds: Set<String> = emptySet()): NativeOutcome<String> {
        val parser = MuseEventParser(clock, ignoredApprovalIds, approvalLookup, onProgress)
        drainLines(parser)?.let { outcome ->
            if (outcome is NativeOutcome.Ok) {
                finishNote = "message_done → agent.status idle"
            }
            return outcome
        }

        val startedAt = clock.nowMillis()
        val hardDeadline = startedAt + HARD_DEADLINE_MS
        var idleDeadline = startedAt + IDLE_DEADLINE_MS
        var lastProbeAt = startedAt
        var stalledReads = 0

        while (clock.nowMillis() < idleDeadline && clock.nowMillis() < hardDeadline) {
            val now = clock.nowMillis()

            // Settle lewat → cek approval, lalu selesai bila ada teks.
            parser.settleDeadlineMs?.let { settle ->
                if (now >= settle) {
                    approvalLookup(ignoredApprovalIds)?.let {
                        return NativeOutcome.NeedsApproval(parser.reply, it)
                    }
                    if (parser.reply.trim().isNotEmpty()) {
                        finishNote = "message_done → settle +2 dtk"
                        return NativeOutcome.Ok(parser.reply)
                    }
                    parser.clearSettle()
                }
            }

            // Probe approval berkala saat teks diam.
            if (now - parser.lastTextAtMs >= APPROVAL_PROBE_QUIET_MS &&
                now - lastProbeAt >= APPROVAL_PROBE_INTERVAL_MS
            ) {
                lastProbeAt = now
                approvalLookup(ignoredApprovalIds)?.let {
                    return NativeOutcome.NeedsApproval(parser.reply, it)
                }
            }

            val readTimeout = parser.settleDeadlineMs?.let { settle ->
                minOf(READ_TIMEOUT_MS, maxOf(10L, settle - clock.nowMillis()))
            } ?: READ_TIMEOUT_MS

            val beforeRead = clock.nowMillis()
            val event = try {
                channel.readNextEvent(readTimeout)
            } catch (e: IOException) {
                break // koneksi putus / dekripsi fatal → ke penanganan akhir
            } catch (e: NoiseException) {
                break
            }
            if (event == null) {
                // Timeout baca: lanjut loop (settle/probe dicek di atas).
                // Pengaman putaran tanpa henti bila jam tidak bergerak.
                if (clock.nowMillis() == beforeRead) {
                    stalledReads++
                    if (stalledReads > MAX_STALLED_READS) break
                } else {
                    stalledReads = 0
                }
                continue
            }
            stalledReads = 0

            // Ada event → idle diperpanjang (dibatasi hard deadline).
            idleDeadline = minOf(clock.nowMillis() + IDLE_EXTENSION_MS, hardDeadline)

            when (event) {
                is StreamEvent.Response -> channel.pushSubBytes(event.body)
                is StreamEvent.BodyChunk -> channel.pushSubBytes(event.data)
                is StreamEvent.Reset -> { /* diabaikan, ikut ldjx7 */ }
            }
            drainLines(parser)?.let { outcome ->
                if (outcome is NativeOutcome.Ok) {
                    finishNote = "message_done → agent.status idle"
                }
                return outcome
            }
        }

        // Penanganan akhir: approval dulu, lalu teks, lalu fallback.
        approvalLookup(ignoredApprovalIds)?.let {
            return NativeOutcome.NeedsApproval(parser.reply, it)
        }
        return if (parser.reply.trim().isNotEmpty()) {
            finishNote = if (parser.sawMessageDone) {
                "message_done tiba, selesai di akhir loop (agent.status idle tidak teramati)"
            } else {
                "selesai di akhir loop (message_done tidak teramati)"
            }
            NativeOutcome.Ok(parser.reply)
        } else {
            NativeOutcome.FallbackWebView(
                "Noise tidak menerima balasan lengkap — beralih ke WebView",
            )
        }
    }

    /** Proses semua baris antrean; kembalikan hasil bila parser selesai. */
    private fun drainLines(parser: MuseEventParser): NativeOutcome<String>? {
        while (true) {
            val line = channel.pollQueuedLine() ?: return null
            when (val decision = parser.processLine(line)) {
                is MuseEventDecision.Finished ->
                    return NativeOutcome.Ok(decision.text)
                is MuseEventDecision.NeedsApproval ->
                    return NativeOutcome.NeedsApproval(decision.partialText, decision.approval)
                null -> { /* lanjut ke baris berikut */ }
            }
        }
    }
}
