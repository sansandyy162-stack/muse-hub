package com.masdien.musehub.core.native

import com.masdien.musehub.core.AccountRegistry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Layar diagnostik "Native PoC" (M4) — menjalankan M1–M3 untuk satu
 * akun, langkah demi langkah, supaya bisa dites live di HP.
 *
 * Urutan langkah (ikuti M2 §"Yang BUTUH tes live" 1–7 + M3 §sama 1–10):
 * 0. Self-test Noise lokal (loopback initiator↔responder, tanpa jaringan).
 * 1. auth_check live.
 * 2. Lease VM live (wake → lease-vm → token → notary cadangan).
 * 3. Token live (hanya 4 karakter terakhir + panjang yang tampil).
 * 4. Koneksi WS + handshake Noise live (percobaan 1 URL default,
 *    percobaan 2 gateway lease — R4, urutan dibalik).
 * 5. Kirim "OK" → terima balasan (teks + durasi + finishNote +
 *    skippedDecodeCount).
 * 6. Approval — HANYA bila muncul: tampilkan ke user, putuskan
 *    `allow_once` HANYA setelah ketukan eksplisit user
 *    ([resumeAfterApproval]); JANGAN PERNAH auto-decide.
 *
 * Aturan berhenti: langkah gagal (NeedsAuth / Fallback) → langkah
 * berikutnya ditandai SKIPPED, bukan hang/crash. Self-test gagal →
 * semua langkah live dilewati.
 *
 * REDAKSI: tidak satu pun detail langkah berisi token/cookie/URL
 * lengkap — semua lewat [DiagnosticRedaction]. [NativeOutcome]
 * message dari M2/M3 sudah aman (tidak berisi secret).
 *
 * Threading: semua pemanggilan klien bersifat sinkron/blocking —
 * pemanggil WAJIB menjalankannya di luar main thread
 * (mis. `Dispatchers.IO`). [onStep] dipanggil tiap langkah selesai
 * (dan sekali saat langkah mulai, status RUNNING).
 */
enum class DiagnosticStepId(val title: String) {
    SELF_TEST("0 · Self-test Noise (lokal)"),
    AUTH_CHECK("1 · Auth check"),
    LEASE("2 · Lease VM"),
    TOKEN("3 · Token gateway"),
    WS_HANDSHAKE("4 · Koneksi WS + handshake Noise"),
    SEND_REPLY("5 · Kirim “OK” → terima balasan"),
    APPROVAL("6 · Approval"),
}

enum class DiagnosticStepStatus(val label: String) {
    PENDING("Menunggu"),
    RUNNING("Berjalan…"),
    OK("OK"),
    NEEDS_AUTH("NeedsAuth"),
    NEEDS_APPROVAL("NeedsApproval"),
    FALLBACK("FallbackWebView"),
    SKIPPED("Dilewati"),
}

data class DiagnosticStepResult(
    val id: DiagnosticStepId,
    val status: DiagnosticStepStatus,
    /** Durasi langkah dalam milidetik; null bila belum jalan. */
    val durationMs: Long? = null,
    /** Detail tampil — SUDAH diredaksi, tidak berisi secret. */
    val detail: String = "",
    /** True bila hasil langkah ini dari cache 240 dtk M2 (tanpa HTTP baru). */
    val fromCache: Boolean = false,
)

/** Approval pending yang menunggu keputusan eksplisit user. */
data class PendingApprovalInfo(
    val approvalId: String,
    val summary: String,
    val partialText: String,
    val optionLabels: List<String>,
    val messageRevision: Long?,
    val allowAlwaysScope: String?,
)

data class DiagnosticReport(
    val slotId: String,
    val accountName: String,
    val steps: List<DiagnosticStepResult>,
    val pendingApproval: PendingApprovalInfo?,
    val replyText: String?,
    val finishedAtMs: Long,
) {
    /**
     * Ringkasan untuk tombol salin — SUDAH diredaksi: hanya status,
     * durasi, host, 4 karakter terakhir token (lewat detail langkah),
     * teks balasan, dan info approval. TIDAK PERNAH berisi
     * token/cookie/URL lengkap.
     */
    fun toRedactedSummary(): String {
        val stamp = try {
            SimpleDateFormat("d MMM yyyy HH:mm", Locale("in", "ID"))
                .format(Date(finishedAtMs))
        } catch (e: Exception) {
            finishedAtMs.toString()
        }
        val sb = StringBuilder()
        // R4: suffix slot mentah (acc_dhy/…) TIDAK tampil — label
        // kursi netral "Slot N" (kursi tetap, penghuni bergeser;
        // lihat docs/r4-fix.md). Nama tampil tetap detectedName.
        sb.appendLine("Native PoC — $accountName (${AccountRegistry.slotLabel(slotId)}) — $stamp")
        for (step in steps) {
            val dur = DiagnosticRedaction.formatDuration(step.durationMs)
            val cache = if (step.fromCache) " · dari cache" else ""
            sb.appendLine("[${step.status.label}] ${step.id.title} — $dur$cache")
            if (step.detail.isNotBlank()) sb.appendLine("    ${step.detail}")
        }
        replyText?.let {
            sb.appendLine("Balasan Muse: ${DiagnosticRedaction.truncateReply(it)}")
        }
        pendingApproval?.let {
            sb.appendLine("Approval pending: ${it.summary}")
        }
        sb.appendLine("Ringkasan ini sudah diredaksi: tidak berisi token/cookie/URL lengkap.")
        return sb.toString().trimEnd()
    }
}

/**
 * Pengumpul sub-langkah auth (M4) — menerima callback
 * [MuseAuthListener] selama satu kali `fetchGatewayCreds`.
 */
private class AuthTrace : MuseAuthListener {
    var wakeMs: Long? = null
    var wakeOk: Boolean = false
    val leaseAttempts = mutableListOf<Triple<String, Long, Boolean>>()
    var tokenMs: Long? = null
    var tokenHasNotary: Boolean = false
    var notaryMs: Long? = null
    var notaryFound: Boolean = false
    var notaryAttempted: Boolean = false

    val leaseAssigned: Boolean get() = leaseAttempts.any { it.third }
    val leaseVmType: String? get() = leaseAttempts.firstOrNull { it.third }?.first

    override fun onWake(durationMs: Long, succeeded: Boolean) {
        wakeMs = durationMs
        wakeOk = succeeded
    }

    override fun onLeaseAttempt(vmType: String, durationMs: Long, assigned: Boolean) {
        leaseAttempts += Triple(vmType, durationMs, assigned)
    }

    override fun onToken(durationMs: Long, hasNotary: Boolean) {
        tokenMs = durationMs
        tokenHasNotary = hasNotary
    }

    override fun onNotaryFallback(durationMs: Long, found: Boolean) {
        notaryMs = durationMs
        notaryFound = found
        notaryAttempted = true
    }

    /** Detail langkah lease: vmType + durasi tiap sub-langkah. */
    fun leaseDetail(fromCache: Boolean): String {
        if (fromCache && leaseAttempts.isEmpty()) {
            return "dari cache (240 dtk) — tanpa HTTP baru"
        }
        val parts = mutableListOf<String>()
        wakeMs?.let { parts += "wake ${DiagnosticRedaction.formatDuration(it)} (${if (wakeOk) "ok" else "gagal, diabaikan"})" }
        for ((vmType, ms, assigned) in leaseAttempts) {
            parts += "lease $vmType ${DiagnosticRedaction.formatDuration(ms)} (${if (assigned) "assigned" else "gagal"})"
        }
        tokenMs?.let { parts += "token ${DiagnosticRedaction.formatDuration(it)}" }
        if (notaryAttempted) {
            notaryMs?.let { parts += "notary cadangan ${DiagnosticRedaction.formatDuration(it)} (${if (notaryFound) "ditemukan" else "tidak ada"})" }
        }
        leaseVmType?.let { parts.add(0, "vmType $it berhasil") }
        if (fromCache) parts += "dari cache"
        return parts.joinToString(" · ").ifEmpty { "—" }
    }
}

class NativeDiagnosticRunner(
    private val authClient: MuseAuthClient,
    private val noiseClient: MuseNoiseClient,
    /** Baca header cookie akun dari file WebView-nya (M4). */
    private val cookieReader: (slotId: String) -> String?,
    private val clock: MuseClock = SystemMuseClock,
) {

    companion object {
        /** Pesan yang dikirim ke Muse di langkah 5 (ikut brief M4). */
        const val TEST_PROMPT = "OK"

        /** Pesan bila cookie tidak ditemukan — arahkan login via WebView. */
        const val NO_COOKIE_MESSAGE =
            "Cookie sesi Muse tidak ditemukan di file WebView akun ini — " +
                "buka akun di WebView dan login dulu, lalu jalankan tes lagi"
    }

    // ------------------------------------------------------------------
    // Langkah 0 — self-test lokal
    // ------------------------------------------------------------------

    /**
     * Handshake Noise XX loopback initiator↔responder + transport
     * dua arah (enkripsi "ping"/"pong"). Tanpa jaringan, tanpa akun.
     */
    fun runNoiseLoopback(): DiagnosticStepResult {
        val start = clock.nowMillis()
        return try {
            val init = NoiseHandshake.createInitiator()
            val resp = NoiseHandshake.createResponder()
            resp.readMessage(init.writeMessage(ByteArray(0)))
            init.readMessage(resp.writeMessage(ByteArray(0)))
            resp.readMessage(init.writeMessage(ByteArray(0)))
            val (initSend, initRecv) = init.split()
            val (respSend, respRecv) = resp.split()
            val ping = "ping".toByteArray(Charsets.UTF_8)
            val plain = respRecv.decrypt(initSend.encrypt(ping))
            check(plain.contentEquals(ping)) { "transport init→resp rusak" }
            val pong = "pong".toByteArray(Charsets.UTF_8)
            val plain2 = initRecv.decrypt(respSend.encrypt(pong))
            check(plain2.contentEquals(pong)) { "transport resp→init rusak" }
            DiagnosticStepResult(
                DiagnosticStepId.SELF_TEST,
                DiagnosticStepStatus.OK,
                clock.nowMillis() - start,
                "handshake Noise XX initiator↔responder + transport dua arah OK",
            )
        } catch (e: Exception) {
            DiagnosticStepResult(
                DiagnosticStepId.SELF_TEST,
                DiagnosticStepStatus.FALLBACK,
                clock.nowMillis() - start,
                "self-test Noise gagal: ${e.message ?: e.javaClass.simpleName}",
            )
        }
    }

    // ------------------------------------------------------------------
    // Jalan penuh (langkah 0–5, +6 bila approval muncul)
    // ------------------------------------------------------------------

    /**
     * Jalankan semua langkah untuk akun [slotId]. [onStep] dipanggil
     * tiap langkah mulai (RUNNING) dan selesai. [forceRefresh]
     * melewati cache kredensial 240 dtk (untuk titik uji cache live).
     * TIDAK PERNAH auto-decide approval — bila langkah 5 menghasilkan
     * NeedsApproval, laporan membawa [PendingApprovalInfo] dan
     * berhenti; lanjutkan lewat [resumeAfterApproval].
     */
    fun runAll(
        slotId: String,
        accountName: String,
        forceRefresh: Boolean = false,
        onStep: (DiagnosticStepResult) -> Unit = {},
    ): DiagnosticReport {
        val steps = mutableListOf<DiagnosticStepResult>()
        fun emit(step: DiagnosticStepResult) {
            val idx = steps.indexOfFirst { it.id == step.id }
            if (idx >= 0) steps[idx] = step else steps += step
            onStep(step)
        }
        fun running(id: DiagnosticStepId) =
            emit(DiagnosticStepResult(id, DiagnosticStepStatus.RUNNING))
        fun skip(ids: List<DiagnosticStepId>) {
            for (id in ids) {
                emit(
                    DiagnosticStepResult(
                        id, DiagnosticStepStatus.SKIPPED, null,
                        "Dilewati karena langkah sebelumnya gagal",
                    ),
                )
            }
        }
        fun report(pending: PendingApprovalInfo? = null, reply: String? = null) =
            DiagnosticReport(
                slotId, accountName, steps.toList(), pending, reply,
                clock.nowMillis(),
            )

        // Langkah 0 — lokal, tanpa jaringan.
        running(DiagnosticStepId.SELF_TEST)
        val selfTest = runNoiseLoopback()
        emit(selfTest)
        if (selfTest.status != DiagnosticStepStatus.OK) {
            skip(
                listOf(
                    DiagnosticStepId.AUTH_CHECK, DiagnosticStepId.LEASE,
                    DiagnosticStepId.TOKEN, DiagnosticStepId.WS_HANDSHAKE,
                    DiagnosticStepId.SEND_REPLY,
                ),
            )
            return report()
        }

        // Cookie akun dari file WebView proses :acc_* (M4).
        val cookie = try {
            cookieReader(slotId)
        } catch (e: Exception) {
            null
        }
        if (cookie.isNullOrBlank()) {
            emit(
                DiagnosticStepResult(
                    DiagnosticStepId.AUTH_CHECK, DiagnosticStepStatus.NEEDS_AUTH, null,
                    NO_COOKIE_MESSAGE,
                ),
            )
            skip(
                listOf(
                    DiagnosticStepId.LEASE, DiagnosticStepId.TOKEN,
                    DiagnosticStepId.WS_HANDSHAKE, DiagnosticStepId.SEND_REPLY,
                ),
            )
            return report()
        }

        // Langkah 1 — auth_check live.
        running(DiagnosticStepId.AUTH_CHECK)
        val authStart = clock.nowMillis()
        val authOutcome = authClient.authCheck(cookie)
        val authDuration = clock.nowMillis() - authStart
        when (authOutcome) {
            is NativeOutcome.Ok -> emit(
                DiagnosticStepResult(
                    DiagnosticStepId.AUTH_CHECK, DiagnosticStepStatus.OK, authDuration,
                    "sesi login (ok=true) · cookie: ${DiagnosticRedaction.maskCookieHeader(cookie)}",
                ),
            )
            is NativeOutcome.NeedsAuth -> {
                emit(
                    DiagnosticStepResult(
                        DiagnosticStepId.AUTH_CHECK, DiagnosticStepStatus.NEEDS_AUTH,
                        authDuration, authOutcome.message,
                    ),
                )
                skip(
                    listOf(
                        DiagnosticStepId.LEASE, DiagnosticStepId.TOKEN,
                        DiagnosticStepId.WS_HANDSHAKE, DiagnosticStepId.SEND_REPLY,
                    ),
                )
                return report()
            }
            is NativeOutcome.FallbackWebView -> {
                emit(
                    DiagnosticStepResult(
                        DiagnosticStepId.AUTH_CHECK, DiagnosticStepStatus.FALLBACK,
                        authDuration, authOutcome.message,
                    ),
                )
                skip(
                    listOf(
                        DiagnosticStepId.LEASE, DiagnosticStepId.TOKEN,
                        DiagnosticStepId.WS_HANDSHAKE, DiagnosticStepId.SEND_REPLY,
                    ),
                )
                return report()
            }
            is NativeOutcome.NeedsApproval -> {
                // authCheck tidak pernah menghasilkan NeedsApproval.
                emit(
                    DiagnosticStepResult(
                        DiagnosticStepId.AUTH_CHECK, DiagnosticStepStatus.FALLBACK,
                        authDuration, "hasil auth_check tidak terduga",
                    ),
                )
                skip(
                    listOf(
                        DiagnosticStepId.LEASE, DiagnosticStepId.TOKEN,
                        DiagnosticStepId.WS_HANDSHAKE, DiagnosticStepId.SEND_REPLY,
                    ),
                )
                return report()
            }
        }

        // Langkah 2 + 3 — fetchGatewayCreds (wake → lease → token → notary).
        running(DiagnosticStepId.LEASE)
        running(DiagnosticStepId.TOKEN)
        val trace = AuthTrace()
        val fromCache = authClient.isCredsCached(cookie)
        val fetchStart = clock.nowMillis()
        val fetchOutcome: NativeOutcome<MuseGatewayCreds>
        authClient.listener = trace
        try {
            fetchOutcome = authClient.fetchGatewayCreds(cookie, forceRefresh)
        } finally {
            authClient.listener = null
        }
        val fetchDuration = clock.nowMillis() - fetchStart
        when (fetchOutcome) {
            is NativeOutcome.Ok -> {
                emit(
                    DiagnosticStepResult(
                        DiagnosticStepId.LEASE, DiagnosticStepStatus.OK, fetchDuration,
                        trace.leaseDetail(fromCache), fromCache,
                    ),
                )
                emit(
                    DiagnosticStepResult(
                        DiagnosticStepId.TOKEN, DiagnosticStepStatus.OK, fetchDuration,
                        "token ${DiagnosticRedaction.maskToken(fetchOutcome.data.authToken)} · " +
                            "notary: ${if (fetchOutcome.data.notaryToken != null) "terisi" else "null"}" +
                            if (fromCache) " · dari cache" else "",
                        fromCache,
                    ),
                )
            }
            is NativeOutcome.NeedsAuth, is NativeOutcome.FallbackWebView -> {
                val status = outcomeStatus(fetchOutcome)
                val message = outcomeMessage(fetchOutcome)
                if (trace.leaseAssigned) {
                    // Lease berhasil, kegagalan di token/notary.
                    emit(
                        DiagnosticStepResult(
                            DiagnosticStepId.LEASE, DiagnosticStepStatus.OK, fetchDuration,
                            trace.leaseDetail(fromCache), fromCache,
                        ),
                    )
                    emit(
                        DiagnosticStepResult(
                            DiagnosticStepId.TOKEN, status, fetchDuration, message,
                            fromCache,
                        ),
                    )
                } else {
                    emit(
                        DiagnosticStepResult(
                            DiagnosticStepId.LEASE, status, fetchDuration,
                            "$message · ${trace.leaseDetail(fromCache)}", fromCache,
                        ),
                    )
                    emit(
                        DiagnosticStepResult(
                            DiagnosticStepId.TOKEN, DiagnosticStepStatus.SKIPPED, null,
                            "Dilewati karena lease VM gagal",
                        ),
                    )
                }
                skip(listOf(DiagnosticStepId.WS_HANDSHAKE, DiagnosticStepId.SEND_REPLY))
                return report()
            }
            is NativeOutcome.NeedsApproval -> {
                // fetchGatewayCreds tidak pernah menghasilkan NeedsApproval.
                emit(
                    DiagnosticStepResult(
                        DiagnosticStepId.LEASE, DiagnosticStepStatus.FALLBACK, fetchDuration,
                        "hasil lease/token tidak terduga", fromCache,
                    ),
                )
                emit(
                    DiagnosticStepResult(
                        DiagnosticStepId.TOKEN, DiagnosticStepStatus.SKIPPED, null,
                        "Dilewati karena langkah sebelumnya gagal",
                    ),
                )
                skip(listOf(DiagnosticStepId.WS_HANDSHAKE, DiagnosticStepId.SEND_REPLY))
                return report()
            }
        }

        // Langkah 4 + 5 — WS + handshake, lalu kirim "OK".
        // Baseline lease langkah 2–3 (host + vmId) diteruskan supaya
        // langkah 5 bisa membandingkan: apakah lease percobaan
        // konek mengembalikan gatewayHost/vmId yang sama (M5).
        val baselineCreds = (fetchOutcome as NativeOutcome.Ok).data
        return runSendSteps(
            slotId, accountName, steps, { step -> emit(step) },
            getCreds = { force -> authClient.fetchGatewayCreds(cookie, force) },
            leaseBaseline = gatewayHostOf(baselineCreds.gatewayUrl) to baselineCreds.vmId,
        )
    }

    /**
     * Lanjutkan setelah user mengetuk "Izinkan sekali" (langkah 6).
     * [decision] harus "allow_once" (satu-satunya tombol yang
     * ditawarkan layar). [previousSteps] = langkah dari [runAll]
     * (APPROVAL + SEND_REPLY ditimpa hasilnya). TIDAK PERNAH
     * dipanggil tanpa ketukan eksplisit user.
     */
    fun resumeAfterApproval(
        slotId: String,
        accountName: String,
        previousSteps: List<DiagnosticStepResult>,
        pending: PendingApprovalInfo,
        decision: String = MuseApproval.DECISION_ALLOW_ONCE,
        onStep: (DiagnosticStepResult) -> Unit = {},
    ): DiagnosticReport {
        val steps = previousSteps.toMutableList()
        fun emit(step: DiagnosticStepResult) {
            val idx = steps.indexOfFirst { it.id == step.id }
            if (idx >= 0) steps[idx] = step else steps += step
            onStep(step)
        }
        fun report(nextPending: PendingApprovalInfo? = null, reply: String? = null) =
            DiagnosticReport(
                slotId, accountName, steps.toList(), nextPending, reply,
                clock.nowMillis(),
            )

        emit(DiagnosticStepResult(DiagnosticStepId.APPROVAL, DiagnosticStepStatus.RUNNING))
        val cookie = try {
            cookieReader(slotId)
        } catch (e: Exception) {
            null
        }
        if (cookie.isNullOrBlank()) {
            emit(
                DiagnosticStepResult(
                    DiagnosticStepId.APPROVAL, DiagnosticStepStatus.NEEDS_AUTH, null,
                    NO_COOKIE_MESSAGE,
                ),
            )
            return report(pending)
        }
        val getCreds: (Boolean) -> NativeOutcome<MuseGatewayCreds> =
            { force -> authClient.fetchGatewayCreds(cookie, force) }
        var firstTextAtMs: Long? = null
        val start = clock.nowMillis()
        val result = noiseClient.resolveApprovalAndResumeDetailed(
            getCreds, pending.approvalId, decision,
            pending.messageRevision, pending.allowAlwaysScope,
        ) { partial ->
            if (firstTextAtMs == null && partial.isNotEmpty()) {
                firstTextAtMs = clock.nowMillis()
            }
        }
        val duration = clock.nowMillis() - start
        return finishSendSteps(
            { step -> emit(step) },
            { pendingResult, replyResult -> report(pendingResult, replyResult) },
            result, start, firstTextAtMs, duration,
            approvalStep = true,
            // Jalur resume tidak membawa baseline lease langkah 2–3
            // (kredensial diambil ulang di dalam klien) — perbandingan
            // host/vmId antar percobaan tetap tampil dari jejak.
            leaseBaseline = null,
        )
    }

    // ------------------------------------------------------------------
    // Langkah 4 + 5 (dipakai runAll; resume punya jalurnya sendiri)
    // ------------------------------------------------------------------

    private fun runSendSteps(
        slotId: String,
        accountName: String,
        steps: MutableList<DiagnosticStepResult>,
        emit: (DiagnosticStepResult) -> Unit,
        getCreds: (Boolean) -> NativeOutcome<MuseGatewayCreds>,
        leaseBaseline: Pair<String?, String?>? = null,
    ): DiagnosticReport {
        fun report(pending: PendingApprovalInfo? = null, reply: String? = null) =
            DiagnosticReport(
                slotId, accountName, steps.toList(), pending, reply,
                clock.nowMillis(),
            )
        emit(DiagnosticStepResult(DiagnosticStepId.WS_HANDSHAKE, DiagnosticStepStatus.RUNNING))
        emit(DiagnosticStepResult(DiagnosticStepId.SEND_REPLY, DiagnosticStepStatus.RUNNING))
        var firstTextAtMs: Long? = null
        val start = clock.nowMillis()
        val result = noiseClient.sendAndStreamReplyDetailed(getCreds, TEST_PROMPT) { partial ->
            if (firstTextAtMs == null && partial.isNotEmpty()) {
                firstTextAtMs = clock.nowMillis()
            }
        }
        val duration = clock.nowMillis() - start
        return finishSendSteps(
            emit,
            { pendingResult, replyResult -> report(pendingResult, replyResult) },
            result, start, firstTextAtMs, duration,
            approvalStep = false,
            leaseBaseline = leaseBaseline,
        )
    }

    /**
     * Selesaikan langkah 4 + 5 (+6 bila resume) dari satu
     * [StreamReplyResult]: isi WS_HANDSHAKE, SEND_REPLY, dan
     * APPROVAL bila outcome NeedsApproval.
     *
     * M5: detail langkah 5 SELALU memuat firstTextDetail,
     * finishNote, connectDurationMs, dan hitungan diagnostik
     * (rawWsFrames, decrypt, frame per jenis, event per stream,
     * subscribeAck, status Response pertama stream 2, baris
     * subscribe, hasil probe /approvals) — di SEMUA outcome,
     * bukan hanya saat Ok. Jejak percobaan konek (alasan gagal
     * percobaan 1 + host/vmId lease tiap percobaan + perbandingan
     * vs baseline langkah 2–3) tampil di langkah 4.
     */
    private fun finishSendSteps(
        emitStep: (DiagnosticStepResult) -> Unit,
        buildReport: (PendingApprovalInfo?, String?) -> DiagnosticReport,
        result: StreamReplyResult,
        start: Long,
        firstTextAtMs: Long?,
        duration: Long,
        approvalStep: Boolean,
        leaseBaseline: Pair<String?, String?>? = null,
    ): DiagnosticReport {
        // Jejak percobaan konek (M5): tiap percobaan + perbandingan
        // host/vmId lease vs baseline langkah 2–3 (bila diketahui).
        val tracesDetail = attemptTracesDetail(result, leaseBaseline)
        if (result.attemptIndex < 0) {
            // Koneksi WS + handshake tidak pernah terbentuk.
            val status = outcomeStatus(result.outcome)
            val detail = buildString {
                append(outcomeMessage(result.outcome))
                if (tracesDetail.isNotEmpty()) append(" · $tracesDetail")
            }
            emitStep(
                DiagnosticStepResult(
                    DiagnosticStepId.WS_HANDSHAKE, status, result.connectDurationMs,
                    detail,
                ),
            )
            emitStep(
                DiagnosticStepResult(
                    DiagnosticStepId.SEND_REPLY, DiagnosticStepStatus.SKIPPED, null,
                    "Dilewati karena koneksi WS gagal",
                ),
            )
            return buildReport(null, null)
        }
        val wsDetail = buildString {
            append("percobaan ${result.attemptIndex + 1} ")
            if (result.usedDefaultUrl) {
                append("(URL default wss://hatch.metaaivm.com/v1/noise) · handshake Noise OK")
            } else {
                append("(gateway lease ${result.gatewayHost ?: "?"}) · ")
                append("wss://${result.gatewayHost ?: "(host tidak dikenal)"}/v1/noise · handshake Noise OK")
            }
            append(" · konek ${DiagnosticRedaction.formatDuration(result.connectDurationMs)}")
            if (tracesDetail.isNotEmpty()) append(" · $tracesDetail")
        }
        emitStep(
            DiagnosticStepResult(
                DiagnosticStepId.WS_HANDSHAKE, DiagnosticStepStatus.OK,
                result.connectDurationMs, wsDetail,
            ),
        )
        val streamDuration = (duration - (result.connectDurationMs ?: 0)).coerceAtLeast(0)
        val firstTextDetail = firstTextAtMs?.let {
            "teks pertama setelah ${DiagnosticRedaction.formatDuration(it - start)}"
        } ?: "tidak ada teks"
        val decodeDetail = "skippedDecodeCount=${result.skippedDecodeCount}"
        val finishDetail = result.finishNote ?: "—"
        val connectDetail =
            "konek ${DiagnosticRedaction.formatDuration(result.connectDurationMs)}"
        val diagDetail = result.diagnostics?.summary() ?: "diagnostik stream tidak tersedia"
        // Sufiks umum langkah 5 — tampil di SEMUA outcome (M5):
        // teks pertama + finishNote + durasi konek + decode + hitungan stream.
        val commonSuffix = "$firstTextDetail · finish: $finishDetail · $connectDetail · " +
            "$decodeDetail · $diagDetail"
        when (val outcome = result.outcome) {
            is NativeOutcome.Ok -> {
                emitStep(
                    DiagnosticStepResult(
                        DiagnosticStepId.SEND_REPLY, DiagnosticStepStatus.OK, streamDuration,
                        "balasan diterima · $commonSuffix · " +
                            "“${DiagnosticRedaction.truncateReply(outcome.data, 300)}”",
                    ),
                )
                if (approvalStep) {
                    emitStep(
                        DiagnosticStepResult(
                            DiagnosticStepId.APPROVAL, DiagnosticStepStatus.OK, duration,
                            "keputusan allow_once terkirim, streaming dilanjutkan sampai selesai",
                        ),
                    )
                }
                return buildReport(null, outcome.data)
            }
            is NativeOutcome.NeedsApproval -> {
                val pending = PendingApprovalInfo(
                    approvalId = outcome.approval.approvalId,
                    summary = outcome.approval.summary,
                    partialText = outcome.partialText,
                    optionLabels = outcome.approval.options.map { it.label },
                    messageRevision = outcome.approval.messageRevision,
                    allowAlwaysScope = outcome.approval.allowAlwaysScope,
                )
                emitStep(
                    DiagnosticStepResult(
                        DiagnosticStepId.SEND_REPLY, DiagnosticStepStatus.NEEDS_APPROVAL,
                        streamDuration,
                        "Muse meminta izin di tengah balasan · $commonSuffix · " +
                            "teks sejauh ini: “${DiagnosticRedaction.truncateReply(outcome.partialText, 200)}”",
                    ),
                )
                emitStep(
                    DiagnosticStepResult(
                        DiagnosticStepId.APPROVAL, DiagnosticStepStatus.NEEDS_APPROVAL, null,
                        "${outcome.approval.summary} · opsi: ${pending.optionLabels.joinToString(", ")} · " +
                            "ketuk “Izinkan sekali” hanya bila Anda setuju — tidak ada keputusan otomatis",
                    ),
                )
                return buildReport(pending, outcome.partialText)
            }
            is NativeOutcome.NeedsAuth -> {
                emitStep(
                    DiagnosticStepResult(
                        DiagnosticStepId.SEND_REPLY, DiagnosticStepStatus.NEEDS_AUTH,
                        streamDuration, "${outcome.message} · $commonSuffix",
                    ),
                )
                if (approvalStep) {
                    emitStep(
                        DiagnosticStepResult(
                            DiagnosticStepId.APPROVAL, DiagnosticStepStatus.NEEDS_AUTH,
                            duration, outcome.message,
                        ),
                    )
                }
                return buildReport(null, null)
            }
            is NativeOutcome.FallbackWebView -> {
                emitStep(
                    DiagnosticStepResult(
                        DiagnosticStepId.SEND_REPLY, DiagnosticStepStatus.FALLBACK,
                        streamDuration, "${outcome.message} · $commonSuffix",
                    ),
                )
                if (approvalStep) {
                    emitStep(
                        DiagnosticStepResult(
                            DiagnosticStepId.APPROVAL, DiagnosticStepStatus.FALLBACK,
                            duration, outcome.message,
                        ),
                    )
                }
                return buildReport(null, null)
            }
        }
    }

    /**
     * Jejak percobaan konek untuk detail langkah 4 (M5, diperbaiki
     * R4): satu baris per percobaan ("percobaan 1 · URL default
     * hatch.metaaivm.com · OK" / "percobaan 2 · gateway lease
     * gw1… · gagal: IOException: …"), ditambah — HANYA untuk
     * percobaan lease — perbandingan host/vmId lease vs baseline
     * langkah 2–3 ("host sama/beda, vmId sama/beda").
     *
     * R4: percobaan default TIDAK dibandingkan host/vmId-nya
     * dengan baseline lease — host default memang BUKAN host lease
     * (itu desain, bukan temuan), dan membandingkannya yang dulu
     * melahirkan salah baca "host SAMA" di laporan live v1.0.8.
     * String kosong bila tidak ada jejak. Sudah diredaksi (host
     * saja, tanpa URL/token).
     */
    private fun attemptTracesDetail(
        result: StreamReplyResult,
        leaseBaseline: Pair<String?, String?>?,
    ): String {
        if (result.attemptTraces.isEmpty()) return ""
        val (baseHost, baseVmId) = leaseBaseline ?: (null to null)
        return result.attemptTraces.joinToString(" → ") { trace ->
            val compare = when {
                // R4: percobaan default memakai URL default by
                // design — tidak ada yang perlu dibandingkan dengan
                // gateway lease langkah 2–3.
                trace.usedDefaultUrl -> " (URL default, bukan gateway lease langkah 2–3)"
                baseHost == null && baseVmId == null -> ""
                else -> {
                    val hostCmp = when {
                        trace.gatewayHost == null -> ""
                        trace.gatewayHost == baseHost -> "host sama vs langkah 2–3"
                        else -> "host BEDA vs langkah 2–3"
                    }
                    val vmCmp = when {
                        trace.vmId == null -> ""
                        trace.vmId == baseVmId -> "vmId sama"
                        else -> "vmId BEDA"
                    }
                    listOf(hostCmp, vmCmp).filter { it.isNotEmpty() }
                        .joinToString(", ").let { if (it.isEmpty()) "" else " ($it)" }
                }
            }
            trace.describe() + compare
        }
    }

    /** Host dari gatewayUrl lease — hanya host, tanpa path/query/token. */
    private fun gatewayHostOf(gatewayUrl: String): String? {
        return try {
            java.net.URI(gatewayUrl).host?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }

    private fun outcomeStatus(outcome: NativeOutcome<*>): DiagnosticStepStatus = when (outcome) {
        is NativeOutcome.Ok -> DiagnosticStepStatus.OK
        is NativeOutcome.NeedsAuth -> DiagnosticStepStatus.NEEDS_AUTH
        is NativeOutcome.NeedsApproval -> DiagnosticStepStatus.NEEDS_APPROVAL
        is NativeOutcome.FallbackWebView -> DiagnosticStepStatus.FALLBACK
    }

    private fun outcomeMessage(outcome: NativeOutcome<*>): String = when (outcome) {
        is NativeOutcome.Ok -> "OK"
        is NativeOutcome.NeedsAuth -> outcome.message
        is NativeOutcome.NeedsApproval -> "Muse meminta izin: ${outcome.approval.summary}"
        is NativeOutcome.FallbackWebView -> outcome.message
    }
}
