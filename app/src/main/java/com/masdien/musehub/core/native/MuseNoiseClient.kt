package com.masdien.musehub.core.native

import java.io.IOException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Hasil konek WS + handshake Noise (M4): koneksi + info percobaan
 * mana yang berhasil — supaya layar diagnostik bisa menampilkan
 * "percobaan 1 (gateway lease)" vs "percobaan 2 (URL default)".
 */
data class NoiseConnectResult(
    val connection: MuseNoiseConnection,
    /** 0 = gateway dari lease, 1 = URL default. */
    val attemptIndex: Int,
    val usedDefaultUrl: Boolean,
    /** Host gateway dari lease (null bila percobaan default / tidak diketahui). */
    val gatewayHost: String?,
    /** Jejak tiap percobaan konek (M5) — termasuk yang gagal. */
    val attempts: List<NoiseAttemptTrace> = emptyList(),
)

/**
 * Jejak SATU percobaan konek WS (M5, diagnostik langkah 5).
 * Hanya host + vmId + kelas/pesan wrapper kegagalan — TIDAK PERNAH
 * berisi URL lengkap, token, atau cookie. [failure] null bila
 * percobaan ini yang berhasil (atau handshake yang gagal dicatat
 * terpisah di [NoiseConnectDetailedResult]).
 *
 * R4: [actualHost] = host yang BENAR-BENAR didial percobaan ini
 * (host URL default untuk percobaan default, host gateway lease
 * untuk percobaan lease — bila gateway tidak valid, resolver jatuh
 * ke URL default sehingga actualHost = host default). [gatewayHost]
 * tetap host lease dari kredensial (untuk perbandingan vs baseline
 * langkah 2–3). Sebelum R4, [describe] menampilkan [gatewayHost]
 * untuk SEMUA percobaan — termasuk percobaan default — sehingga
 * laporan live v1.0.8 salah baca "host SAMA" padahal yang didial
 * adalah host default.
 */
data class NoiseAttemptTrace(
    val attemptIndex: Int,
    /** "lease" | "default". ("lease-retry" dihapus R4 — lihat rencana percobaan.) */
    val kind: String,
    /** Host gateway dari lease (host saja); null bila tidak diketahui. */
    val gatewayHost: String?,
    /** vmId dari lease (bukan secret — dipakai membandingkan lease antar percobaan). */
    val vmId: String?,
    val usedDefaultUrl: Boolean,
    val timeoutMs: Long,
    /** Host yang benar-benar didial percobaan ini (R4); null bila tidak diketahui. */
    val actualHost: String? = null,
    /** "KelasException: pesan wrapper (sudah diredaksi)" — null bila open() sukses. */
    val failure: String? = null,
) {
    /** Satu baris tampil: "percobaan 1 · URL default hatch.metaaivm.com · OK" / "… · gagal: IOException: …". */
    fun describe(): String {
        val label = when (kind) {
            "default" -> "URL default"
            else -> "gateway lease"
        }
        // R4: tampilkan host yang BENAR-BENAR didial, bukan host lease.
        val host = actualHost ?: gatewayHost ?: "?"
        val result = failure?.let { "gagal: $it" } ?: "OK"
        return "percobaan ${attemptIndex + 1} · $label $host · $result"
    }
}

/** Hasil [MuseNoiseClient.connectNoiseDetailed] (M5): outcome + jejak percobaan. */
data class NoiseConnectDetailedResult(
    val outcome: NativeOutcome<NoiseConnectResult>,
    val attempts: List<NoiseAttemptTrace>,
)

/**
 * Hasil kirim + streaming lengkap (M4): outcome + info koneksi +
 * hitungan frame yang dilewati + catatan penyelesaian streamer
 * ("message_done → agent.status idle" vs "settle +2 dtk").
 * [skippedDecodeCount] dibaca dari koneksi SEBELUM ditutup.
 */
data class StreamReplyResult(
    val outcome: NativeOutcome<String>,
    /** -1 = koneksi tidak pernah terbentuk. */
    val attemptIndex: Int,
    val usedDefaultUrl: Boolean,
    val gatewayHost: String?,
    val skippedDecodeCount: Int,
    /** Catatan penyelesaian dari [MuseReplyStreamer.finishNote]. */
    val finishNote: String?,
    /**
     * Durasi konek WS + handshake Noise saja (diukur di dalam
     * klien, jam [MuseClock]). Null bila koneksi tidak terbentuk.
     */
    val connectDurationMs: Long? = null,
    /** Jejak tiap percobaan konek (M5) — termasuk yang gagal. */
    val attemptTraces: List<NoiseAttemptTrace> = emptyList(),
    /**
     * Hitungan diagnostik streaming (M5, lihat
     * [NoiseStreamDiagnostics]) — dibaca dari koneksi SEBELUM
     * ditutup. Null bila koneksi tidak pernah terbentuk.
     */
    val diagnostics: NoiseStreamDiagnostics? = null,
)

/**
 * Kontrak minimal pengiriman native (v1.0.15): [NativeRelayMemberSender]
 * memakai interface ini, bukan kelas konkret [MuseNoiseClient], supaya
 * logika retry per giliran bisa di-unit-test dengan klien palsu tanpa
 * jaringan. Implementasi produksi tetap [MuseNoiseClient].
 */
interface NoiseReplyClient {
    fun sendAndStreamReplyDetailed(
        getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
        prompt: String,
        onProgress: ((String) -> Unit)? = null,
    ): StreamReplyResult

    fun resolveApprovalAndResumeDetailed(
        getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
        approvalId: String,
        decision: String,
        expectedMessageRevision: Long? = null,
        allowAlwaysScope: String? = null,
        onProgress: ((String) -> Unit)? = null,
    ): StreamReplyResult
}

/**
 * Klien chat Noise (M3) — port `connect_muse_noise()` +
 * `send_and_stream_reply()` + `resolve_approval_and_resume()`
 * ldjx7 (`protocol_muse.rs` ~baris 1422–1560, 2094–2160, 2162–2260).
 *
 * Alur `sendAndStreamReply` (R4 — urutan percobaan dibalik dari M5):
 * 1. Konek WS (maks. 2 percobaan: URL default dulu, lalu gateway
 *    lease sebagai fallback terakhir dengan timeout pendek) +
 *    handshake Noise XX (initiator, payload kosong) →
 *    [MuseNoiseConnection].
 * 2. stream_id 1, SERVICE_DAEMON, POST /chat/subscribe,
 *    body `{"delta_stream": true}`.
 * 3. stream_id baru, POST /chat/stream, body
 *    `{"items": [{"type": "text", "text": prompt}], "node_id":
 *    "<uuid>", "capabilities": ["delta_stream"]}`.
 * 4. Streaming balasan lewat [MuseReplyStreamer].
 *
 * Teks saja — lampiran/file ditunda ke tahap lanjut (ikut brief M3).
 *
 * Keamanan: URL WS mengandung auth_token — TIDAK PERNAH di-log
 * atau dimasukkan ke pesan error di file ini.
 */
class MuseNoiseClient(
    private val socketFactory: NoiseSocketFactory,
    private val clock: MuseClock = SystemMuseClock,
) : NoiseReplyClient {

    companion object {
        /** Stream subscribe selalu id 1 (ldjx7). */
        const val SUBSCRIBE_STREAM_ID = 1L

        /** Body /chat/subscribe. */
        const val SUBSCRIBE_BODY = """{"delta_stream": true}"""

        /** Jeda tunggu ack subscribe di jalur resume (ldjx7: 2 detik). */
        const val SUBSCRIBE_ACK_TIMEOUT_MS = 2_000L

        /**
         * Timeout konek WS untuk percobaan fallback gateway lease
         * (R4): PENDEK, 5 dtk — bukti live 2 run: lease tidak pernah
         * berhasil, default selalu berhasil. Lease hanya jalan
         * terakhir yang murah; menunggu 24 dtk di sana (aturan M5
         * lama) hanya membuang waktu sebelum fallback.
         */
        const val LEASE_FALLBACK_TIMEOUT_MS = 5_000L

        /**
         * Apakah exception kegagalan open WS menunjukkan kredensial
         * terbukti basi — penolakan upgrade HTTP 401/403 (OkHttp:
         * "Expected HTTP 101 response but was '401 …'"). Murni
         * (tanpa I/O) supaya bisa diuji. Hanya 401/403 yang
         * memicu refresh kredensial sekali di [connectNoiseDetailed];
         * DNS gagal / TCP timeout / TLS gagal TIDAK membuktikan
         * kredensial basi (refresh di sana hanya mengulang wake +
         * lease + token tanpa guna).
         */
        fun looksLikeAuthFailure(failure: Throwable?): Boolean {
            val msg = failure?.message ?: return false
            return msg.contains("401") || msg.contains("403")
        }

        /**
         * Rencana percobaan konek (R4 — dibalik dari M5) — murni, tanpa I/O:
         * `[default, lease]`, atau `[default]` saja bila host lease
         * sama dengan host default (mengulang URL yang sama tidak ada
         * gunanya).
         *
         * Alasan (bukti live v1.0.8, 2 run): percobaan gateway lease
         * TIDAK PERNAH berhasil, percobaan URL default SELALU
         * berhasil — jadi default jalan dulu (memangkas ~36 dtk
         * latensi koneksi per pesan: 12 dtk lease + 24 dtk
         * lease-retry sebelum default dicoba).
         */
        fun planConnectAttempts(leaseIsDefaultHost: Boolean): List<String> =
            if (leaseIsDefaultHost) listOf("default")
            else listOf("default", "lease")

        /**
         * Apakah host gateway dari lease SAMA dengan host URL
         * default ([NoiseWsUrl.DEFAULT_NOISE_WS]) — murni, tanpa I/O.
         * Bila sama, percobaan lease dilewati: percobaan default itu
         * sendiri sudah mencoba host yang sama.
         */
        fun isDefaultHost(gatewayUrl: String): Boolean {
            val resolvedHost = try {
                java.net.URI(NoiseWsUrl.resolveNoiseWsUrl(gatewayUrl)).host?.lowercase()
            } catch (e: Exception) {
                null
            } ?: return false
            val defaultHost = try {
                java.net.URI(NoiseWsUrl.DEFAULT_NOISE_WS).host?.lowercase()
            } catch (e: Exception) {
                null
            } ?: return false
            return resolvedHost == defaultHost
        }

        private val CONFIDENTIAL_BYTES = "confidential".toByteArray(Charsets.UTF_8)
    }

    /**
     * Kirim satu pesan teks dan terima balasannya.
     * [getCreds] dipanggil SEKALI dengan `forceRefresh = false`
     * (kredensial cache — R4: satu fetch untuk semua percobaan
     * dalam satu koneksi; refresh hanya bila kegagalan WS
     * membuktikan kredensial basi, 401/403) — produksi meneruskan
     * `MuseAuthClient::fetchGatewayCreds`.
     * [onProgress] menerima teks balasan sejauh ini saat streaming
     * (throttle ≥8 karakter / 40 ms, ikut ldjx7).
     */
    fun sendAndStreamReply(
        getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
        prompt: String,
        onProgress: ((String) -> Unit)? = null,
    ): NativeOutcome<String> =
        sendAndStreamReplyDetailed(getCreds, prompt, onProgress).outcome

    /**
     * Varian detailed (M4, diagnostik): sama seperti
     * [sendAndStreamReply] tapi mengembalikan info koneksi +
     * [MuseNoiseConnection.skippedDecodeCount] (dibaca sebelum
     * koneksi ditutup) + [MuseReplyStreamer.finishNote].
     * Bila koneksi tidak terbentuk, `attemptIndex = -1`.
     */
    override fun sendAndStreamReplyDetailed(
        getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
        prompt: String,
        onProgress: ((String) -> Unit)? = null,
    ): StreamReplyResult {
        val connectStart = clock.nowMillis()
        val connect = connectNoiseDetailed(getCreds)
        val connResult = when (val c = connect.outcome) {
            is NativeOutcome.Ok -> c.data
            is NativeOutcome.NeedsAuth ->
                return StreamReplyResult(c, -1, false, null, 0, null, attemptTraces = connect.attempts)
            is NativeOutcome.FallbackWebView ->
                return StreamReplyResult(c, -1, false, null, 0, null, attemptTraces = connect.attempts)
            is NativeOutcome.NeedsApproval ->
                return StreamReplyResult(
                    NativeOutcome.FallbackWebView("Kredensial gateway tidak terduga"),
                    -1, false, null, 0, null, attemptTraces = connect.attempts,
                )
        }
        val connectDurationMs = clock.nowMillis() - connectStart
        val conn = connResult.connection
        // Hitungan diagnostik (M5) dibaca SEBELUM koneksi ditutup
        // (finally di bawah) — snapshot di tiap jalur return.
        fun result(outcome: NativeOutcome<String>, finishNote: String?): StreamReplyResult =
            StreamReplyResult(
                outcome, connResult.attemptIndex, connResult.usedDefaultUrl,
                connResult.gatewayHost, conn.skippedDecodeCount, finishNote,
                connectDurationMs, attemptTraces = connect.attempts,
                diagnostics = conn.snapshotDiagnostics(),
            )
        try {
            try {
                conn.sendRequest(
                    SUBSCRIBE_STREAM_ID, SERVICE_DAEMON, "POST", "/chat/subscribe",
                    SUBSCRIBE_BODY.toByteArray(Charsets.UTF_8),
                )
            } catch (e: Exception) {
                return result(
                    NativeOutcome.FallbackWebView("chat.subscribe gagal dikirim"), null,
                )
            }
            val nodeId = UUID.randomUUID().toString()
            val chatBody = buildChatStreamBody(prompt, nodeId)
            val streamId = conn.allocStreamId()
            try {
                conn.sendRequest(
                    streamId, SERVICE_DAEMON, "POST", "/chat/stream",
                    chatBody.toByteArray(Charsets.UTF_8),
                )
            } catch (e: Exception) {
                return result(
                    NativeOutcome.FallbackWebView("chat.stream gagal dikirim"), null,
                )
            }
            val (outcome, finishNote) = streamReply(conn, onProgress)
            return result(outcome, finishNote)
        } finally {
            conn.closeQuietly()
        }
    }

    /**
     * Jalankan [MuseReplyStreamer] di atas koneksi yang sudah
     * terbentuk; kembalikan outcome + catatan penyelesaian.
     * Dipakai [sendAndStreamReplyDetailed] dan
     * [resolveApprovalAndResumeDetailed] supaya logika streaming
     * tidak diduplikasi.
     */
    private fun streamReply(
        conn: MuseNoiseConnection,
        onProgress: ((String) -> Unit)? = null,
        ignoredApprovalIds: Set<String> = emptySet(),
    ): Pair<NativeOutcome<String>, String?> {
        val streamer = MuseReplyStreamer(
            channel = conn,
            clock = clock,
            approvalLookup = { ids -> conn.fetchPendingApproval(ids) },
            onProgress = onProgress,
        )
        val outcome = streamer.stream(ignoredApprovalIds)
        return outcome to streamer.finishNote
    }

    /**
     * Overload praktis: kredensial sudah di tangan (dipakai test +
     * M4). Percobaan ulang memakai kredensial yang sama — untuk
     * kredensial benar-benar baru per percobaan, pakai overload
     * [sendAndStreamReply] dengan supplier.
     */
    fun sendAndStreamReply(
        creds: MuseGatewayCreds,
        prompt: String,
        onProgress: ((String) -> Unit)? = null,
    ): NativeOutcome<String> =
        sendAndStreamReply({ NativeOutcome.Ok(creds) }, prompt, onProgress)

    /**
     * Lanjutkan streaming setelah user memutuskan satu approval
     * (port `resolve_approval_and_resume()` ldjx7): konek baru →
     * subscribe → tunggu ack 2 dtk → decide → streaming lagi
     * dengan approval itu di daftar abaikan.
     */
    fun resolveApprovalAndResume(
        getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
        approvalId: String,
        decision: String,
        expectedMessageRevision: Long? = null,
        allowAlwaysScope: String? = null,
        onProgress: ((String) -> Unit)? = null,
    ): NativeOutcome<String> =
        resolveApprovalAndResumeDetailed(
            getCreds, approvalId, decision,
            expectedMessageRevision, allowAlwaysScope, onProgress,
        ).outcome

    /**
     * Varian detailed (M4, diagnostik): sama seperti
     * [resolveApprovalAndResume] tapi mengembalikan info koneksi +
     * skippedDecodeCount + finishNote (lihat [StreamReplyResult]).
     */
    override fun resolveApprovalAndResumeDetailed(
        getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
        approvalId: String,
        decision: String,
        expectedMessageRevision: Long? = null,
        allowAlwaysScope: String? = null,
        onProgress: ((String) -> Unit)? = null,
    ): StreamReplyResult {
        val cleanId = approvalId.trim()
        if (!MuseApproval.isValidApprovalId(cleanId)) {
            return StreamReplyResult(
                NativeOutcome.FallbackWebView("ID approval tidak valid"),
                -1, false, null, 0, null,
            )
        }
        val connectStart = clock.nowMillis()
        val connect = connectNoiseDetailed(getCreds)
        val connResult = when (val c = connect.outcome) {
            is NativeOutcome.Ok -> c.data
            is NativeOutcome.NeedsAuth ->
                return StreamReplyResult(c, -1, false, null, 0, null, attemptTraces = connect.attempts)
            is NativeOutcome.FallbackWebView ->
                return StreamReplyResult(c, -1, false, null, 0, null, attemptTraces = connect.attempts)
            is NativeOutcome.NeedsApproval ->
                return StreamReplyResult(
                    NativeOutcome.FallbackWebView("Kredensial gateway tidak terduga"),
                    -1, false, null, 0, null, attemptTraces = connect.attempts,
                )
        }
        val connectDurationMs = clock.nowMillis() - connectStart
        val conn = connResult.connection
        fun result(outcome: NativeOutcome<String>, finishNote: String?): StreamReplyResult =
            StreamReplyResult(
                outcome, connResult.attemptIndex, connResult.usedDefaultUrl,
                connResult.gatewayHost, conn.skippedDecodeCount, finishNote,
                connectDurationMs, attemptTraces = connect.attempts,
                diagnostics = conn.snapshotDiagnostics(),
            )
        try {
            try {
                conn.sendRequest(
                    SUBSCRIBE_STREAM_ID, SERVICE_DAEMON, "POST", "/chat/subscribe",
                    SUBSCRIBE_BODY.toByteArray(Charsets.UTF_8),
                )
            } catch (e: Exception) {
                return result(
                    NativeOutcome.FallbackWebView("chat.subscribe gagal dikirim"), null,
                )
            }
            conn.awaitSubscribeAck(SUBSCRIBE_ACK_TIMEOUT_MS)
            when (val decided = conn.decideApproval(
                cleanId, decision, expectedMessageRevision, allowAlwaysScope,
            )) {
                is NativeOutcome.Ok -> { /* lanjut streaming */ }
                is NativeOutcome.NeedsAuth ->
                    return result(decided, null)
                is NativeOutcome.FallbackWebView ->
                    return result(decided, null)
                is NativeOutcome.NeedsApproval ->
                    return result(
                        NativeOutcome.FallbackWebView("Keputusan approval tidak terduga"), null,
                    )
            }
            val (outcome, finishNote) = streamReply(conn, onProgress, setOf(cleanId))
            return result(outcome, finishNote)
        } finally {
            conn.closeQuietly()
        }
    }

    /**
     * Konek WS + handshake Noise (port `connect_muse_noise()`).
     * Percobaan WS (R4 — urutan dibalik dari M5, bukti live 2 run):
     * (1) URL default + kredensial cache,
     * (2) gateway dari lease (fallback terakhir, timeout pendek
     *     5 dtk) + kredensial YANG SAMA.
     * Percobaan (2) dilewati bila host lease SAMA dengan host
     * default — mengulang URL yang sama tidak ada gunanya.
     * Kredensial diambil SEKALI untuk semua percobaan (R4): tiap
     * percobaan lama memanggil wake + lease + token penuh. Refresh
     * hanya bila kegagalan WS membuktikan kredensial basi (upgrade
     * ditolak 401/403) — sekali, lalu percobaan yang sama diulang.
     * Gagal WS → coba lagi; gagal handshake / CVM → Fallback
     * langsung (tidak dicoba lagi, ikut ldjx7).
     * NeedsAuth dari kredensial langsung diteruskan.
     */
    fun connectNoise(
        getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
    ): NativeOutcome<MuseNoiseConnection> {
        return when (val r = connectNoiseDetailed(getCreds).outcome) {
            is NativeOutcome.Ok -> NativeOutcome.Ok(r.data.connection)
            is NativeOutcome.NeedsAuth -> r
            is NativeOutcome.FallbackWebView -> r
            is NativeOutcome.NeedsApproval ->
                NativeOutcome.FallbackWebView("Kredensial gateway tidak terduga")
        }
    }

    /**
     * Varian detailed (M4, diagnostik): sama seperti [connectNoise]
     * tapi mengembalikan [NoiseConnectResult] — percobaan mana yang
     * berhasil (URL default vs gateway lease) + host gateway — plus
     * jejak tiap percobaan ([NoiseConnectDetailedResult.attempts]),
     * termasuk alasan gagal percobaan 1 (kelas exception ASLI +
     * pesan wrapper saja, TANPA URL — R4: `openFailed` diteruskan
     * dari `OkHttpNoiseSocketFactory`, jadi DNS gagal / TCP timeout
     * / TLS gagal / penolakan upgrade bisa dibedakan) dan
     * gatewayHost/vmId/actualHost lease pada TIAP percobaan.
     */
    fun connectNoiseDetailed(
        getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
    ): NoiseConnectDetailedResult {
        val traces = mutableListOf<NoiseAttemptTrace>()
        // R4: kredensial diambil SEKALI (cache, forceRefresh=false)
        // dan dipakai semua percobaan — tiap percobaan lama memanggil
        // wake + lease + token penuh tanpa guna. Refresh hanya bila
        // kegagalan WS membuktikan kredensial basi (401/403).
        var creds = when (val r = getCreds(false)) {
            is NativeOutcome.Ok -> r.data
            is NativeOutcome.NeedsAuth -> return NoiseConnectDetailedResult(r, traces)
            is NativeOutcome.FallbackWebView -> return NoiseConnectDetailedResult(r, traces)
            is NativeOutcome.NeedsApproval ->
                return NoiseConnectDetailedResult(
                    NativeOutcome.FallbackWebView("Kredensial gateway tidak terduga"),
                    traces,
                )
        }
        var refreshedForAuth = false
        // Rencana percobaan ditentukan setelah kredensial pertama
        // dibaca (host lease baru diketahui di situ): default →
        // lease, atau default saja bila host lease sama dengan host
        // default.
        val plan = planConnectAttempts(isDefaultHost(creds.gatewayUrl))
        var attemptIndex = 0
        while (attemptIndex < plan.size) {
            val nextKind = plan[attemptIndex]
            val isDefault = nextKind == "default"
            val leaseHost = gatewayHostOf(creds.gatewayUrl)
            val timeoutMs = if (isDefault) NoiseWsUrl.CONNECT_TIMEOUT_MS else LEASE_FALLBACK_TIMEOUT_MS
            val requestId = UUID.randomUUID().toString()
            // URL mengandung auth_token — jangan pernah di-log.
            val wsUrl = NoiseWsUrl.buildNoiseWsUrl(
                creds.gatewayUrl, creds, requestId, useDefault = isDefault,
            )
            // R4: host yang BENAR-BENAR didial (bukan host lease
            // untuk percobaan default) — sumber salah baca "host
            // SAMA" di laporan live v1.0.8.
            val actualHost = actualHostOf(wsUrl)
            val socket = try {
                socketFactory.open(wsUrl, timeoutMs)
            } catch (e: IOException) {
                // Kredensial terbukti basi (upgrade ditolak 401/403)
                // → refresh SEKALI, ulangi percobaan yang sama dengan
                // kredensial baru (tanpa menambah jejak — jejak
                // mencatat hasil akhir percobaan ini).
                if (!refreshedForAuth && looksLikeAuthFailure(e)) {
                    when (val r = getCreds(true)) {
                        is NativeOutcome.Ok -> {
                            creds = r.data
                            refreshedForAuth = true
                            continue
                        }
                        is NativeOutcome.NeedsAuth ->
                            return NoiseConnectDetailedResult(r, traces)
                        is NativeOutcome.FallbackWebView ->
                            return NoiseConnectDetailedResult(r, traces)
                        is NativeOutcome.NeedsApproval ->
                            return NoiseConnectDetailedResult(
                                NativeOutcome.FallbackWebView("Kredensial gateway tidak terduga"),
                                traces,
                            )
                    }
                }
                // v1.0.15: jejak mencatat alasan tiap percobaan —
                // pesan akhir dirangkai dari jejak (lihat akhir
                // fungsi), bukan hanya nomor percobaan terakhir.
                traces += NoiseAttemptTrace(
                    attemptIndex = attemptIndex,
                    kind = nextKind,
                    gatewayHost = leaseHost,
                    vmId = creds.vmId,
                    usedDefaultUrl = isDefault,
                    timeoutMs = timeoutMs,
                    actualHost = actualHost,
                    // R4: kelas exception ASLI (UnknownHostException /
                    // SocketTimeoutException / SSLHandshakeException /
                    // IOException "Expected HTTP 101 …") + pesan yang
                    // sudah diredaksi — cukup membedakan DNS / TCP /
                    // TLS / penolakan upgrade, tanpa URL/token.
                    failure = "${e.javaClass.simpleName}: " +
                        DiagnosticRedaction.sanitizeErrorMessage(e.message),
                )
                attemptIndex++
                continue
            }
            // Handshake — kegagalan di sini terminal (ikut ldjx7).
            // Soket ditutup bila handshake gagal (koneksi yang
            // berhasil menjadi milik MuseNoiseConnection).
            val handshakeResult: NativeOutcome<NoiseConnectResult> = try {
                val hs = NoiseHandshake.createInitiator()
                socket.sendBinary(hs.writeMessage(ByteArray(0)))
                val msg2 = socket.nextBinary(NoiseWsUrl.MSG2_TIMEOUT_MS)
                if (msg2 == null) {
                    NativeOutcome.FallbackWebView("Noise Msg2 tidak diterima (timeout)")
                } else {
                    val payload2 = try {
                        hs.readMessage(msg2)
                    } catch (e: Exception) {
                        null
                    }
                    when {
                        payload2 == null ->
                            NativeOutcome.FallbackWebView("Noise Msg2 gagal didekripsi")
                        containsBytes(payload2, CONFIDENTIAL_BYTES) ->
                            NativeOutcome.FallbackWebView(
                                "Confidential VM (CVM) butuh pembuktian WebView — beralih ke WebView",
                            )
                        else -> {
                            socket.sendBinary(hs.writeMessage(ByteArray(0)))
                            val (send, recv) = hs.split()
                            traces += NoiseAttemptTrace(
                                attemptIndex = attemptIndex,
                                kind = nextKind,
                                gatewayHost = leaseHost,
                                vmId = creds.vmId,
                                usedDefaultUrl = isDefault,
                                timeoutMs = timeoutMs,
                                actualHost = actualHost,
                            )
                            NativeOutcome.Ok(
                                NoiseConnectResult(
                                    connection = MuseNoiseConnection(socket, send, recv, clock),
                                    attemptIndex = attemptIndex,
                                    usedDefaultUrl = isDefault,
                                    gatewayHost = leaseHost,
                                    attempts = traces.toList(),
                                ),
                            )
                        }
                    }
                }
            } catch (e: IOException) {
                NativeOutcome.FallbackWebView("Handshake Noise gagal (jaringan)")
            } catch (e: NoiseException) {
                NativeOutcome.FallbackWebView("Handshake Noise gagal")
            }
            if (handshakeResult !is NativeOutcome.Ok) {
                // M5: kegagalan handshake terminal tetap dicatat
                // jejaknya (host + pesan saja, tanpa URL).
                traces += NoiseAttemptTrace(
                    attemptIndex = attemptIndex,
                    kind = nextKind,
                    gatewayHost = leaseHost,
                    vmId = creds.vmId,
                    usedDefaultUrl = isDefault,
                    timeoutMs = timeoutMs,
                    actualHost = actualHost,
                    failure = "Handshake: ${outcomeMessage(handshakeResult)}",
                )
                try {
                    socket.close()
                } catch (e: Exception) {
                    // Diabaikan — penutupan best-effort.
                }
            }
            return NoiseConnectDetailedResult(handshakeResult, traces)
        }
        // Semua percobaan WS gagal.
        // v1.0.15: sebutkan kelas kegagalan TIAP percobaan (bukan
        // hanya "percobaan 2") — tanpa URL/token, hanya kelas
        // exception yang sudah diredaksi di jejak. Contoh:
        // "Koneksi WebSocket Noise gagal (2 percobaan:
        // SocketTimeoutException, SocketTimeoutException)".
        // Ini yang tampil di entri sistem transkrip bila giliran
        // gagal — dulu hanya nomor percobaan terakhir yang terlihat,
        // sehingga tidak bisa dibedakan timeout vs DNS vs TLS.
        val attemptSummary = traces
            .mapNotNull { it.failure?.substringBefore(":")?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .distinct()
        val detail = if (traces.isEmpty()) {
            ""
        } else if (attemptSummary.isEmpty()) {
            " (${traces.size} percobaan)"
        } else {
            " (${traces.size} percobaan: ${attemptSummary.joinToString(", ")})"
        }
        return NoiseConnectDetailedResult(
            NativeOutcome.FallbackWebView("Koneksi WebSocket Noise gagal$detail"), traces,
        )
    }

    /**
     * Host dari URL WS lengkap (R4) — hanya host, tanpa path/query/
     * token. Null bila bukan URL valid.
     */
    private fun actualHostOf(wsUrl: String): String? {
        return try {
            java.net.URI(wsUrl).host?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }

    /** Pesan outcome (tanpa secret) untuk jejak kegagalan handshake. */
    private fun outcomeMessage(outcome: NativeOutcome<*>): String = when (outcome) {
        is NativeOutcome.Ok -> "OK"
        is NativeOutcome.NeedsAuth -> outcome.message
        is NativeOutcome.NeedsApproval -> "Muse meminta izin"
        is NativeOutcome.FallbackWebView -> outcome.message
    }

    /**
     * Host dari gatewayUrl lease (mis. `gw1.metaaivm.com`) — hanya
     * host, tanpa path/query/token. Null bila bukan URL valid.
     */
    private fun gatewayHostOf(gatewayUrl: String): String? {
        return try {
            java.net.URI(gatewayUrl).host?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }

    /** Body /chat/stream — dibangun via org.json supaya escaping aman. */
    fun buildChatStreamBody(prompt: String, nodeId: String): String {
        val item = JSONObject()
        item.put("type", "text")
        item.put("text", prompt)
        val items = JSONArray()
        items.put(item)
        val capabilities = JSONArray()
        capabilities.put("delta_stream")
        val body = JSONObject()
        body.put("items", items)
        body.put("node_id", nodeId)
        body.put("capabilities", capabilities)
        return body.toString()
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }
}
