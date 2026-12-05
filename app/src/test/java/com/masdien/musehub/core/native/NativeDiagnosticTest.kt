package com.masdien.musehub.core.native

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test M4 — layar diagnostik Native PoC.
 *
 * Hermetic: TIDAK ADA jaringan asli. HTTP lewat [FakeHttpClient]
 * (pola M2), WS lewat pasangan soket antrean + server palsu
 * (pola M3) yang melakukan handshake Noise responder sungguhan.
 * Semua cookie/token DUMMY. Yang diuji:
 * - redaksi (token/URL/cookie tidak pernah tampil lengkap),
 * - pembaca header cookie dari baris DB + salin file fallback,
 * - self-test Noise loopback,
 * - runner: happy path, dari-cache, NeedsAuth (tanpa cookie /
 *   401), CVM, lease gagal, approval (tanpa auto-decide) + resume
 *   allow_once.
 */
class NativeDiagnosticTest {

    companion object {
        private const val COOKIE = "session=dummy-cookie-value; other=dummy2"
        private const val AUTH_CHECK = "https://muse.ai/api/auth/check"
        private const val WAKE = "https://muse.ai/api/hatch/vm/wake"
        private const val LEASE = "https://muse.ai/api/hatch/lease-vm"
        private const val TOKEN = "https://muse.ai/api/hatch/token"
        private const val NOTARY = "https://muse.ai/api/hatch/noise-notary-token"
        private const val TOKEN_VALUE = "dummy-auth-token"
    }

    // ---- Fake HTTP (pola M2) ------------------------------------------------

    private class FakeHttpClient : MuseHttpClient {
        val requests = mutableListOf<HttpRequest>()
        private val responses = mutableMapOf<String, ArrayDeque<HttpResponse>>()
        var totalCalls = 0

        fun respond(url: String, vararg r: HttpResponse) {
            responses.getOrPut(url) { ArrayDeque() }.addAll(r.toList())
        }

        fun callsTo(url: String): Int = requests.count { it.url == url }

        override fun post(request: HttpRequest): HttpResponse {
            totalCalls++
            requests.add(request)
            val queue = responses[request.url]
                ?: throw IOException("fake: no response stubbed for ${request.url}")
            return queue.removeFirstOrNull()
                ?: throw IOException("fake: response queue empty for ${request.url}")
        }
    }

    private class FakeClock(var now: Long = 1_000_000L) : MuseClock {
        override fun nowMillis(): Long = now
    }

    private fun ok(body: String) = HttpResponse(200, body)

    /** Satu ronde stub gateway sukses (dipanggil 1x per ronde fetch). */
    private fun stubGatewayRound(
        fake: FakeHttpClient,
        tokenBody: String = """{"token":"$TOKEN_VALUE"}""",
        leaseBody: String = """{"status":"assigned","gatewayUrl":"https://gw1.metaaivm.com","vmId":"vm-123","vmName":"vm-name-1"}""",
        notaryBody: String = """{"notaryToken":"dummy-notary"}""",
    ) {
        fake.respond(WAKE, ok("{}"))
        fake.respond(LEASE, ok(leaseBody))
        fake.respond(TOKEN, ok(tokenBody))
        fake.respond(NOTARY, ok(notaryBody))
    }

    private fun stubAuthOk(fake: FakeHttpClient) {
        // Dua ronde: auth_check TIDAK di-cache (hanya fetchGatewayCreds
        // yang di-cache), jadi jalan kedua butuh stub kedua.
        fake.respond(AUTH_CHECK, ok("""{"ok": true}"""), ok("""{"ok": true}"""))
    }

    // ---- Fake soket + server (pola M3) --------------------------------------

    private class QueueNoiseSocket(
        private val inbound: LinkedBlockingQueue<ByteArray>,
        private val outbound: LinkedBlockingQueue<ByteArray>,
    ) : NoiseSocket {
        @Volatile
        var closed = false

        override fun sendBinary(bytes: ByteArray) {
            if (closed) throw IOException("soket palsu ditutup")
            outbound.put(bytes.copyOf())
        }

        override fun nextBinary(timeoutMs: Long): ByteArray? =
            inbound.poll(timeoutMs, TimeUnit.MILLISECONDS)

        override fun close() {
            closed = true
        }
    }

    private class SocketPair {
        val aToB = LinkedBlockingQueue<ByteArray>()
        val bToA = LinkedBlockingQueue<ByteArray>()
        val clientSocket = QueueNoiseSocket(bToA, aToB)
        val serverSocket = QueueNoiseSocket(aToB, bToA)
    }

    private class CountingSocketFactory(
        private val pairs: ArrayDeque<SocketPair>,
    ) : NoiseSocketFactory {
        var opens = 0
        override fun open(url: String, connectTimeoutMs: Long): NoiseSocket {
            opens++
            return pairs.removeFirst().clientSocket
        }
    }

    /** Server palsu: handshake + baca subscribe/stream + kirim event. */
    private class FakeChatServer(
        private val socket: NoiseSocket,
        private val eventsToSend: List<String>,
        /** Bila tidak null: jawab GET /approvals dengan body ini. */
        private val approvalsBody: String? = null,
        private val readTimeoutMs: Long = 5_000L,
    ) {
        var error: Throwable? = null

        fun run() {
            try {
                val resp = NoiseHandshake.createResponder()
                val m1 = socket.nextBinary(readTimeoutMs)
                    ?: throw IOException("server: tidak ada msg1")
                resp.readMessage(m1)
                socket.sendBinary(resp.writeMessage(ByteArray(0)))
                val m3 = socket.nextBinary(readTimeoutMs)
                    ?: throw IOException("server: tidak ada msg3")
                resp.readMessage(m3)
                val (send, recv) = resp.split()
                val asm = ChunkAssembler()
                val requests = mutableListOf<AppRequest>()
                while (requests.size < 2) {
                    val raw = socket.nextBinary(readTimeoutMs)
                        ?: throw IOException("server: timeout menunggu request")
                    val plain = recv.decrypt(raw)
                    val chunk = decodeNoiseChunk(plain) ?: continue
                    val whole = asm.feed(chunk) ?: continue
                    val frame = decodeServiceFrame(decodeServiceRequest(whole)!!.frameBytes)!!
                    requests += decodeAppRequest(frame.appRequestBytes!!)!!
                }
                sendFrame(send, ServiceFrame(1L, null, AppResponse(200L, ByteArray(0), true), null, null))
                val all = eventsToSend.joinToString("") { it + "\n" }
                    .toByteArray(Charsets.UTF_8)
                val half = all.size / 2
                sendFrame(send, ServiceFrame(1L, null, null, BodyChunkData(all.copyOfRange(0, half), false), null))
                sendFrame(send, ServiceFrame(1L, null, null, BodyChunkData(all.copyOfRange(half, all.size), false), null))
                if (approvalsBody != null) {
                    // Jawab GET /approvals sekali, lalu selesai.
                    while (true) {
                        val raw = socket.nextBinary(readTimeoutMs) ?: break
                        val chunk = decodeNoiseChunk(recv.decrypt(raw)) ?: continue
                        val whole = asm.feed(chunk) ?: continue
                        val sr = decodeServiceRequest(whole) ?: continue
                        val frame = decodeServiceFrame(sr.frameBytes) ?: continue
                        val app = decodeAppRequest(frame.appRequestBytes ?: continue) ?: continue
                        if (app.verb == "GET" && app.path == "/approvals") {
                            sendFrame(
                                send,
                                ServiceFrame(
                                    frame.streamId, null,
                                    AppResponse(
                                        200L,
                                        approvalsBody.toByteArray(Charsets.UTF_8), true,
                                    ), null, null,
                                ),
                            )
                            break
                        }
                    }
                }
            } catch (t: Throwable) {
                error = t
            }
        }

        private fun sendFrame(send: StatelessTransport, frame: ServiceFrame) {
            val req = encodeServiceRequest(0, encodeServiceFrame(frame))
            for (chunk in splitIntoChunks(req, 12345L)) {
                socket.sendBinary(send.encrypt(encodeNoiseChunk(chunk)))
            }
        }
    }

    /**
     * Server palsu jalur resume: handshake → ack subscribe → jawab
     * decide → kirim event balasan. Merekam request decide.
     */
    private class FakeResumeServer(
        private val socket: NoiseSocket,
        private val eventsToSend: List<String>,
        private val readTimeoutMs: Long = 5_000L,
    ) {
        var error: Throwable? = null
        var decideRequest: AppRequest? = null

        fun run() {
            try {
                val resp = NoiseHandshake.createResponder()
                resp.readMessage(socket.nextBinary(readTimeoutMs)!!)
                socket.sendBinary(resp.writeMessage(ByteArray(0)))
                resp.readMessage(socket.nextBinary(readTimeoutMs)!!)
                val (send, recv) = resp.split()
                val asm = ChunkAssembler()
                var decideAnswered = false
                while (!decideAnswered) {
                    val raw = socket.nextBinary(readTimeoutMs)
                        ?: throw IOException("server resume: timeout menunggu request")
                    val chunk = decodeNoiseChunk(recv.decrypt(raw)) ?: continue
                    val whole = asm.feed(chunk) ?: continue
                    val sr = decodeServiceRequest(whole) ?: continue
                    val frame = decodeServiceFrame(sr.frameBytes) ?: continue
                    val app = decodeAppRequest(frame.appRequestBytes ?: continue) ?: continue
                    if (app.path == "/chat/subscribe") {
                        sendFrame(send, ServiceFrame(1L, null, AppResponse(200L, ByteArray(0), true), null, null))
                    } else if (app.path.startsWith("/approvals/")) {
                        decideRequest = app
                        sendFrame(
                            send,
                            ServiceFrame(
                                frame.streamId, null,
                                AppResponse(200L, "{}".toByteArray(Charsets.UTF_8), true),
                                null, null,
                            ),
                        )
                        decideAnswered = true
                    }
                }
                val all = eventsToSend.joinToString("") { it + "\n" }
                    .toByteArray(Charsets.UTF_8)
                val half = all.size / 2
                sendFrame(send, ServiceFrame(1L, null, null, BodyChunkData(all.copyOfRange(0, half), false), null))
                sendFrame(send, ServiceFrame(1L, null, null, BodyChunkData(all.copyOfRange(half, all.size), false), null))
            } catch (t: Throwable) {
                error = t
            }
        }

        private fun sendFrame(send: StatelessTransport, frame: ServiceFrame) {
            val req = encodeServiceRequest(0, encodeServiceFrame(frame))
            for (chunk in splitIntoChunks(req, 54321L)) {
                socket.sendBinary(send.encrypt(encodeNoiseChunk(chunk)))
            }
        }
    }

    private fun chatEvents(vararg texts: String): List<String> {
        val out = mutableListOf(
            """{"event":"delta.message_start","payload":{}}""",
        )
        for (t in texts) {
            out += """{"event":"delta.text_append","payload":{"text":"$t"}}"""
        }
        out += """{"event":"delta.message_done","payload":{}}"""
        out += """{"event":"agent.status","payload":{"activity_code":"idle"}}"""
        return out
    }

    private fun makeRunner(
        fakeHttp: FakeHttpClient,
        socketFactory: NoiseSocketFactory,
        clock: FakeClock,
        cookie: String? = COOKIE,
    ): NativeDiagnosticRunner {
        return NativeDiagnosticRunner(
            authClient = MuseAuthClient(fakeHttp, clock),
            noiseClient = MuseNoiseClient(socketFactory, clock),
            cookieReader = { _ -> cookie },
            clock = clock,
        )
    }

    private fun stepOf(
        report: DiagnosticReport,
        id: DiagnosticStepId,
    ): DiagnosticStepResult =
        report.steps.first { it.id == id }

    // ---- Redaksi -------------------------------------------------------------

    @Test
    fun redaction_maskToken_showsOnlyLast4AndLength() {
        assertEquals("••••oken (16 karakter)", DiagnosticRedaction.maskToken(TOKEN_VALUE))
        assertFalse(
            DiagnosticRedaction.maskToken(TOKEN_VALUE).contains("dummy-auth-t"),
        )
        assertEquals("•••• (4 karakter)", DiagnosticRedaction.maskToken("abcd"))
        assertEquals("— (kosong)", DiagnosticRedaction.maskToken(""))
        assertEquals("— (kosong)", DiagnosticRedaction.maskToken(null))
    }

    @Test
    fun redaction_maskWsUrl_stripsQuery() {
        val full = "wss://gw1.metaaivm.com/v1/noise?vm_id=vm-1&auth_token=secret-token&app_id=hatch-web"
        val masked = DiagnosticRedaction.maskWsUrl(full)
        assertEquals("wss://gw1.metaaivm.com/v1/noise", masked)
        assertFalse(masked.contains("auth_token"))
        assertFalse(masked.contains("secret-token"))
        assertEquals("—", DiagnosticRedaction.maskWsUrl(null))
        assertEquals("wss://(host tidak dikenal)", DiagnosticRedaction.maskWsUrl("bukan-url"))
    }

    @Test
    fun redaction_maskCookieHeader_namesOnly() {
        val masked = DiagnosticRedaction.maskCookieHeader(COOKIE)
        assertEquals("2 cookie (session, other)", masked)
        assertFalse(masked.contains("dummy-cookie-value"))
        assertEquals("— (kosong)", DiagnosticRedaction.maskCookieHeader(""))
    }

    @Test
    fun redaction_formatDuration_and_truncateReply() {
        assertEquals("120 mdtk", DiagnosticRedaction.formatDuration(120))
        assertEquals("1,5 dtk", DiagnosticRedaction.formatDuration(1500))
        assertEquals("—", DiagnosticRedaction.formatDuration(null))
        assertEquals("abc…", DiagnosticRedaction.truncateReply("abcdef", 3))
        assertEquals("abc", DiagnosticRedaction.truncateReply("abc", 500))
    }

    // ---- Header cookie dari baris DB ----------------------------------------

    @Test
    fun cookieHeader_buildsFromRows_skipsEmptyExpiredAndDuplicates() {
        // nowMs = 1.800.000.000.000 (2027-01) → batas Chromium
        // (1.800.000.000 + 11.644.473.600) * 1.000.000.
        val nowMs = 1_800_000_000_000L
        val rows = listOf(
            CookieRow("session", "dummy-cookie-value", 0L),
            CookieRow("other", "dummy2", 14_000_000_000_000_000L),
            CookieRow("expired", "x", 13_000_000_000_000_000L),
            CookieRow("empty", "", 0L),
            CookieRow("session", "second-wins-never", 0L),
        )
        assertEquals(
            "session=dummy-cookie-value; other=dummy2",
            buildCookieHeader(rows, nowMs),
        )
        assertNull(buildCookieHeader(emptyList(), nowMs))
        assertNull(buildCookieHeader(listOf(CookieRow("a", "", 0L)), nowMs))
    }

    @Test
    fun cookieDb_copyFiles_copiesCookiesAndWal() {
        val src = Files.createTempDirectory("m4-src").toFile()
        val dst = Files.createTempDirectory("m4-dst").toFile()
        File(src, "Cookies").writeText("db-bytes")
        File(src, "Cookies-wal").writeText("wal-bytes")
        File(src, "other.txt").writeText("jangan-ikut")
        AccountCookieReader.copyCookiesDbFiles(src, dst)
        assertEquals("db-bytes", File(dst, "Cookies").readText())
        assertEquals("wal-bytes", File(dst, "Cookies-wal").readText())
        assertFalse(File(dst, "other.txt").exists())
    }

    // ---- Self-test -----------------------------------------------------------

    @Test
    fun selfTest_loopback_ok() {
        val runner = makeRunner(FakeHttpClient(), NoiseSocketFactory { _, _ -> throw IOException("no socket") }, FakeClock())
        val step = runner.runNoiseLoopback()
        assertEquals(DiagnosticStepStatus.OK, step.status)
        assertTrue(step.detail.contains("Noise XX"))
    }

    // ---- Runner: happy path + cache -----------------------------------------

    @Test
    fun runner_happyPath_allStepsOk_summaryRedacted() {
        val fake = FakeHttpClient()
        stubAuthOk(fake)
        stubGatewayRound(fake)
        val pair = SocketPair()
        val pair2 = SocketPair()
        val factory = CountingSocketFactory(ArrayDeque(listOf(pair, pair2)))
        val serverThread = Thread {
            FakeChatServer(pair.serverSocket, chatEvents("Halo ", "dari Muse")).run()
        }.also { it.start() }
        val runner = makeRunner(fake, factory, FakeClock())
        val seen = mutableListOf<DiagnosticStepResult>()
        val report = runner.runAll("acc_dhy", "Dhy") { seen += it }
        serverThread.join(15_000)

        assertEquals(DiagnosticStepStatus.OK, stepOf(report, DiagnosticStepId.SELF_TEST).status)
        assertEquals(DiagnosticStepStatus.OK, stepOf(report, DiagnosticStepId.AUTH_CHECK).status)
        val lease = stepOf(report, DiagnosticStepId.LEASE)
        assertEquals(DiagnosticStepStatus.OK, lease.status)
        assertTrue("lease detail: ${lease.detail}", lease.detail.contains("standard"))
        assertFalse(lease.fromCache)
        val token = stepOf(report, DiagnosticStepId.TOKEN)
        assertEquals(DiagnosticStepStatus.OK, token.status)
        assertTrue("token detail: ${token.detail}", token.detail.contains("••••oken (16 karakter)"))
        assertTrue("token detail: ${token.detail}", token.detail.contains("notary: terisi"))
        assertFalse(token.detail.contains(TOKEN_VALUE))
        val ws = stepOf(report, DiagnosticStepId.WS_HANDSHAKE)
        assertEquals(DiagnosticStepStatus.OK, ws.status)
        assertTrue("ws detail: ${ws.detail}", ws.detail.contains("percobaan 1"))
        // R4: percobaan 1 kini URL default — detail menampilkan host
        // yang BENAR-BENAR didial (hatch.metaaivm.com), dan host
        // lease (gw1…) TIDAK BOLEH muncul sebagai host percobaan —
        // itulah salah baca "host SAMA" di laporan live v1.0.8.
        assertTrue("ws detail: ${ws.detail}", ws.detail.contains("hatch.metaaivm.com"))
        assertTrue("ws detail: ${ws.detail}", ws.detail.contains("URL default"))
        assertFalse("ws detail: ${ws.detail}", ws.detail.contains("gw1.metaaivm.com"))
        assertFalse(ws.detail.contains("auth_token"))
        val send = stepOf(report, DiagnosticStepId.SEND_REPLY)
        assertEquals(DiagnosticStepStatus.OK, send.status)
        assertTrue("send detail: ${send.detail}", send.detail.contains("Halo dari Muse"))
        assertTrue("send detail: ${send.detail}", send.detail.contains("message_done"))
        assertTrue("send detail: ${send.detail}", send.detail.contains("skippedDecodeCount=0"))
        assertEquals("Halo dari Muse", report.replyText)
        assertNull(report.pendingApproval)
        assertTrue(seen.any { it.id == DiagnosticStepId.SEND_REPLY && it.status == DiagnosticStepStatus.RUNNING })

        val summary = report.toRedactedSummary()
        assertFalse(summary.contains(TOKEN_VALUE))
        assertFalse(summary.contains("dummy-cookie-value"))
        assertFalse(summary.contains("auth_token"))
        assertTrue(summary.contains("Halo dari Muse"))
        // R4: ringkasan memakai label kursi netral — suffix slot
        // mentah tidak boleh lolos ke ringkasan/clipboard.
        assertTrue(summary.contains("(Slot 1)"))
        assertFalse(summary.contains("acc_dhy"))

        // Jalan kedua: cache 240 dtk — lease/token/notary tanpa HTTP
        // baru (auth_check memang jalan lagi: tidak di-cache).
        val serverThread2 = Thread {
            FakeChatServer(pair2.serverSocket, chatEvents("Halo ", "dari Muse")).run()
        }.also { it.start() }
        val report2 = runner.runAll("acc_dhy", "Dhy")
        serverThread2.join(15_000)
        assertTrue(stepOf(report2, DiagnosticStepId.LEASE).fromCache)
        assertTrue(stepOf(report2, DiagnosticStepId.TOKEN).fromCache)
        assertEquals(DiagnosticStepStatus.OK, stepOf(report2, DiagnosticStepId.SEND_REPLY).status)
        assertEquals(1, fake.callsTo(WAKE))
        assertEquals(1, fake.callsTo(LEASE))
        assertEquals(1, fake.callsTo(TOKEN))
        assertEquals(1, fake.callsTo(NOTARY))
        assertEquals(2, fake.callsTo(AUTH_CHECK))
    }

    // ---- Runner: NeedsAuth ---------------------------------------------------

    @Test
    fun runner_noCookie_needsAuthAndSkipsRest_noHttp() {
        val fake = FakeHttpClient()
        val runner = makeRunner(
            fake,
            NoiseSocketFactory { _, _ -> throw IOException("no socket") },
            FakeClock(),
            cookie = null,
        )
        val report = runner.runAll("acc_dhy", "Dhy")
        assertEquals(DiagnosticStepStatus.OK, stepOf(report, DiagnosticStepId.SELF_TEST).status)
        val auth = stepOf(report, DiagnosticStepId.AUTH_CHECK)
        assertEquals(DiagnosticStepStatus.NEEDS_AUTH, auth.status)
        assertTrue(auth.detail.contains("login"))
        for (id in listOf(
            DiagnosticStepId.LEASE, DiagnosticStepId.TOKEN,
            DiagnosticStepId.WS_HANDSHAKE, DiagnosticStepId.SEND_REPLY,
        )) {
            assertEquals(id.toString(), DiagnosticStepStatus.SKIPPED, stepOf(report, id).status)
        }
        assertEquals(0, fake.totalCalls)
        assertNull(report.replyText)
    }

    @Test
    fun runner_authCheck401_needsAuth() {
        val fake = FakeHttpClient()
        fake.respond(AUTH_CHECK, HttpResponse(401, ""))
        val runner = makeRunner(
            fake,
            NoiseSocketFactory { _, _ -> throw IOException("no socket") },
            FakeClock(),
        )
        val report = runner.runAll("acc_dhy", "Dhy")
        assertEquals(DiagnosticStepStatus.NEEDS_AUTH, stepOf(report, DiagnosticStepId.AUTH_CHECK).status)
        assertEquals(DiagnosticStepStatus.SKIPPED, stepOf(report, DiagnosticStepId.LEASE).status)
        assertEquals(1, fake.totalCalls)
    }

    // ---- Runner: CVM + lease gagal -------------------------------------------

    @Test
    fun runner_cvmNotary_leaseOkTokenFallback() {
        val fake = FakeHttpClient()
        stubAuthOk(fake)
        stubGatewayRound(
            fake,
            tokenBody = """{"token":"$TOKEN_VALUE","notary_token":"delegation.abc123"}""",
        )
        val runner = makeRunner(
            fake,
            NoiseSocketFactory { _, _ -> throw IOException("no socket") },
            FakeClock(),
        )
        val report = runner.runAll("acc_dhy", "Dhy")
        assertEquals(DiagnosticStepStatus.OK, stepOf(report, DiagnosticStepId.LEASE).status)
        assertEquals(DiagnosticStepStatus.FALLBACK, stepOf(report, DiagnosticStepId.TOKEN).status)
        assertEquals(DiagnosticStepStatus.SKIPPED, stepOf(report, DiagnosticStepId.WS_HANDSHAKE).status)
        assertEquals(DiagnosticStepStatus.SKIPPED, stepOf(report, DiagnosticStepId.SEND_REPLY).status)
    }

    @Test
    fun runner_leaseNeverAssigned_leaseFallbackTokenSkipped() {
        val fake = FakeHttpClient()
        stubAuthOk(fake)
        fake.respond(WAKE, ok("{}"))
        fake.respond(
            LEASE,
            ok("""{"status":"pending","gatewayUrl":"https://gw1.metaaivm.com","vmId":"vm-1","vmName":"vm-1"}"""),
            ok("""{"status":"pending","gatewayUrl":"https://gw1.metaaivm.com","vmId":"vm-1","vmName":"vm-1"}"""),
        )
        val runner = makeRunner(
            fake,
            NoiseSocketFactory { _, _ -> throw IOException("no socket") },
            FakeClock(),
        )
        val report = runner.runAll("acc_dhy", "Dhy")
        assertEquals(DiagnosticStepStatus.FALLBACK, stepOf(report, DiagnosticStepId.LEASE).status)
        assertEquals(DiagnosticStepStatus.SKIPPED, stepOf(report, DiagnosticStepId.TOKEN).status)
        assertEquals(DiagnosticStepStatus.SKIPPED, stepOf(report, DiagnosticStepId.SEND_REPLY).status)
    }

    // ---- Runner: approval — tanpa auto-decide, lalu resume -------------------

    @Test
    fun runner_approval_noAutoDecide_thenResumeAllowOnce() {
        val fake = FakeHttpClient()
        stubAuthOk(fake)
        stubGatewayRound(fake)
        stubGatewayRound(fake) // ronde ke-2 untuk resume (forceRefresh)
        val pair1 = SocketPair()
        val pair2 = SocketPair()
        val factory = CountingSocketFactory(ArrayDeque(listOf(pair1, pair2)))
        val approvalsBody = """{"approvals":[{"approval_id":"appr-1","status":"pending","title":"Izin test","summary":"Muse meminta izin test","decision_options":["allow_once","deny"]}]}"""
        val approvalEvents = listOf(
            """{"event":"delta.message_start","payload":{}}""",
            """{"event":"delta.text_append","payload":{"text":"Sebagian "}}""",
            """{"event":"approval.requested","payload":{"approval_id":"appr-1"}}""",
        )
        val server1 = FakeChatServer(pair1.serverSocket, approvalEvents, approvalsBody)
        val serverThread1 = Thread { server1.run() }.also { it.start() }
        val runner = makeRunner(fake, factory, FakeClock())
        val report = runner.runAll("acc_dhy", "Dhy")
        serverThread1.join(15_000)

        // runAll berhenti di approval — TANPA membuka koneksi ke-2
        // (decide butuh koneksi baru, jadi opens == 1 membuktikan
        // tidak ada auto-decide).
        assertEquals(1, factory.opens)
        assertEquals(DiagnosticStepStatus.NEEDS_APPROVAL, stepOf(report, DiagnosticStepId.SEND_REPLY).status)
        assertEquals(DiagnosticStepStatus.NEEDS_APPROVAL, stepOf(report, DiagnosticStepId.APPROVAL).status)
        val pending = report.pendingApproval
        assertNotNull(pending)
        assertEquals("appr-1", pending!!.approvalId)
        assertTrue(pending.summary.contains("Izin test"))
        assertEquals("Sebagian ", report.replyText)

        // Resume HANYA setelah ketukan eksplisit (di sini: pemanggilan
        // resumeAfterApproval) — decide allow_once terkirim, lalu
        // balasan selesai.
        val resumeServer = FakeResumeServer(
            pair2.serverSocket,
            chatEvents("Lanjutan ", "selesai"),
        )
        val serverThread2 = Thread { resumeServer.run() }.also { it.start() }
        val resumed = runner.resumeAfterApproval(
            "acc_dhy", "Dhy", report.steps, pending, "allow_once",
        )
        serverThread2.join(15_000)
        assertEquals(2, factory.opens)
        assertEquals(DiagnosticStepStatus.OK, stepOf(resumed, DiagnosticStepId.APPROVAL).status)
        assertEquals(DiagnosticStepStatus.OK, stepOf(resumed, DiagnosticStepId.SEND_REPLY).status)
        assertEquals("Lanjutan selesai", resumed.replyText)
        assertNull(resumed.pendingApproval)
        val decide = resumeServer.decideRequest
        assertNotNull(decide)
        assertEquals("POST", decide!!.verb)
        assertEquals("/approvals/appr-1/decide", decide.path)
        val decideBody = JSONObject(String(decide.body, Charsets.UTF_8))
        assertEquals("appr-1", decideBody.getString("approval_id"))
        assertEquals("allow_once", decideBody.getString("decision"))
        assertEquals("ui", decideBody.getString("notification_channel"))
    }
}
