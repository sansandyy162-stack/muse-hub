package com.masdien.musehub.core.native

import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test M5 — perbaikan langkah 5 PoC native (v1.0.8), diperbarui
 * R4 (v1.0.9, tanpa bump versi): urutan percobaan DIBALIK —
 * default dulu, lease sebagai fallback terakhir.
 *
 * Hermetic: TIDAK ADA jaringan asli. WS lewat pasangan soket
 * antrean + server palsu (pola M3) yang melakukan handshake Noise
 * responder sungguhan. Semua nilai dummy. Yang diuji:
 * - keputusan retry host (murni): default dulu; lease hanya bila
 *   host lease != host default; host lease == host default →
 *   hanya default;
 * - percobaan default gagal → fallback gateway lease (bukan
 *   sebaliknya); kredensial diambil SEKALI untuk semua percobaan;
 * - jejak percobaan membawa actualHost (host yang benar-benar
 *   didial) + kelas exception ASLI yang diredaksi — tanpa
 *   URL/token;
 * - refresh kredensial hanya bila kegagalan WS membuktikan basi
 *   (401/403);
 * - hitungan diagnostik koneksi (rawWsFrames, decrypt, frame per
 *   jenis, event per stream, subscribeAck, status Response pertama
 *   stream 2, baris subscribe);
 * - hasil probe /approvals tercatat (tidak lagi ditelan null).
 */
class MuseNoiseStep5FixTest {

    // ---- Soket palsu (pola M3) ----------------------------------------------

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

    /** Server palsu: handshake + baca subscribe/stream + kirim event. */
    private class FakeServer(
        private val socket: NoiseSocket,
        private val eventsToSend: List<String>,
        private val readTimeoutMs: Long = 10_000L,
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

    private fun chatEvents(): List<String> = listOf(
        """{"event":"delta.message_start","payload":{}}""",
        """{"event":"delta.text_append","payload":{"text":"Halo "}}""",
        """{"event":"delta.text_append","payload":{"text":"dari Muse"}}""",
        """{"event":"delta.message_done","payload":{}}""",
        """{"event":"agent.status","payload":{"activity_code":"idle"}}""",
    )

    private fun dummyCreds(gatewayUrl: String = "https://gw1.metaaivm.com") =
        MuseGatewayCreds(
            vmId = "vm-1",
            gatewayUrl = gatewayUrl,
            authToken = "dummy-auth-token",
            notaryToken = null,
        )

    // ---- Keputusan retry host (murni, R4: default dulu) ----------------------

    @Test
    fun planConnectAttempts_defaultHost_onlyDefault() {
        assertTrue(MuseNoiseClient.isDefaultHost("https://hatch.metaaivm.com"))
        assertTrue(MuseNoiseClient.isDefaultHost("https://hatch.metaaivm.com/v1/noise"))
        assertEquals(
            listOf("default"),
            MuseNoiseClient.planConnectAttempts(leaseIsDefaultHost = true),
        )
    }

    @Test
    fun planConnectAttempts_leaseHost_defaultFirstThenLease() {
        assertFalse(MuseNoiseClient.isDefaultHost("https://gw1.metaaivm.com"))
        assertFalse(MuseNoiseClient.isDefaultHost("https://gw2.metaaivm.com"))
        // Gateway tidak valid → resolver jatuh ke URL default, jadi
        // dianggap host default (percobaan lease dilewati — benar).
        assertTrue(MuseNoiseClient.isDefaultHost("bukan-url"))
        assertEquals(
            listOf("default", "lease"),
            MuseNoiseClient.planConnectAttempts(leaseIsDefaultHost = false),
        )
    }

    @Test
    fun looksLikeAuthFailure_only401or403() {
        assertTrue(
            MuseNoiseClient.looksLikeAuthFailure(
                java.io.IOException("Expected HTTP 101 response but was '401 Unauthorized'"),
            ),
        )
        assertTrue(
            MuseNoiseClient.looksLikeAuthFailure(
                java.io.IOException("Expected HTTP 101 response but was '403 Forbidden'"),
            ),
        )
        assertFalse(
            MuseNoiseClient.looksLikeAuthFailure(
                java.net.UnknownHostException("Unable to resolve host \"gw1.metaaivm.com\""),
            ),
        )
        assertFalse(
            MuseNoiseClient.looksLikeAuthFailure(
                java.net.SocketTimeoutException("timeout"),
            ),
        )
        assertFalse(MuseNoiseClient.looksLikeAuthFailure(null))
    }

    @Test
    fun attemptTrace_describe_showsActualHostNotLeaseHost() {
        val trace = NoiseAttemptTrace(
            attemptIndex = 0,
            kind = "default",
            gatewayHost = "gw1.metaaivm.com",
            vmId = "vm-1",
            usedDefaultUrl = true,
            timeoutMs = NoiseWsUrl.CONNECT_TIMEOUT_MS,
            actualHost = "hatch.metaaivm.com",
            failure = "SocketTimeoutException: timeout",
        )
        // R4: yang tampil host yang BENAR-BENAR didial (default),
        // bukan host lease — inilah sumber salah baca "host SAMA".
        assertEquals(
            "percobaan 1 · URL default hatch.metaaivm.com · gagal: SocketTimeoutException: timeout",
            trace.describe(),
        )
        assertFalse(trace.describe().contains("gw1.metaaivm.com"))
    }

    // ---- Default dulu, lease sebagai fallback (soket palsu) ------------------

    @Test
    fun connect_defaultSucceedsFirstTry_singleAttempt_singleCredsFetch() {
        val pair = SocketPair()
        val server = FakeServer(pair.serverSocket, chatEvents())
        val serverThread = Thread { server.run() }.also { it.start() }
        val openedUrls = mutableListOf<String>()
        val refreshFlags = mutableListOf<Boolean>()
        val factory = NoiseSocketFactory { url, _ ->
            openedUrls.add(url)
            pair.clientSocket
        }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReplyDetailed(
            getCreds = { force ->
                refreshFlags.add(force)
                NativeOutcome.Ok(dummyCreds())
            },
            prompt = "OK",
            onProgress = null,
        )
        serverThread.join(15_000)
        assertNull(server.error?.let { "server error: $it" }, server.error)
        assertTrue("expected Ok, got ${result.outcome}", result.outcome is NativeOutcome.Ok)
        // R4: default langsung berhasil — tidak ada percobaan lease,
        // kredensial hanya diambil sekali (cache).
        assertEquals(listOf(false), refreshFlags)
        assertEquals(1, openedUrls.size)
        assertTrue(openedUrls[0].startsWith(NoiseWsUrl.DEFAULT_NOISE_WS + "?"))
        assertTrue(result.usedDefaultUrl)
        assertEquals(0, result.attemptIndex)
        assertEquals(1, result.attemptTraces.size)
        val only = result.attemptTraces[0]
        assertEquals("default", only.kind)
        assertEquals("hatch.metaaivm.com", only.actualHost)
        assertEquals("gw1.metaaivm.com", only.gatewayHost)
        assertEquals(NoiseWsUrl.CONNECT_TIMEOUT_MS, only.timeoutMs)
        assertNull(only.failure)
    }

    @Test
    fun connect_defaultFails_thenLease_succeeds_singleCredsFetch() {
        val pair = SocketPair()
        val server = FakeServer(pair.serverSocket, chatEvents())
        val serverThread = Thread { server.run() }.also { it.start() }
        val openedUrls = mutableListOf<String>()
        val refreshFlags = mutableListOf<Boolean>()
        val factory = NoiseSocketFactory { url, _ ->
            openedUrls.add(url)
            if (openedUrls.size == 1) throw java.net.SocketTimeoutException("fake timeout default")
            pair.clientSocket
        }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReplyDetailed(
            getCreds = { force ->
                refreshFlags.add(force)
                NativeOutcome.Ok(dummyCreds())
            },
            prompt = "OK",
            onProgress = null,
        )
        serverThread.join(15_000)
        assertNull(server.error?.let { "server error: $it" }, server.error)
        assertTrue("expected Ok, got ${result.outcome}", result.outcome is NativeOutcome.Ok)
        // R4: kredensial TETAP diambil sekali — percobaan lease
        // memakai kredensial yang sama, bukan wake+lease+token baru.
        assertEquals(listOf(false), refreshFlags)
        assertEquals(2, openedUrls.size)
        assertTrue(openedUrls[0].startsWith(NoiseWsUrl.DEFAULT_NOISE_WS + "?"))
        assertTrue(openedUrls[1].startsWith("wss://gw1.metaaivm.com/v1/noise?"))
        assertFalse(result.usedDefaultUrl)
        assertEquals(1, result.attemptIndex)
        // Jejak: percobaan 1 (default) gagal dengan KELAS ASLI +
        // actualHost default; percobaan 2 (lease) OK, timeout pendek.
        assertEquals(2, result.attemptTraces.size)
        val first = result.attemptTraces[0]
        assertEquals("default", first.kind)
        assertEquals("gw1.metaaivm.com", first.gatewayHost)
        assertEquals("hatch.metaaivm.com", first.actualHost)
        assertEquals("vm-1", first.vmId)
        assertEquals(NoiseWsUrl.CONNECT_TIMEOUT_MS, first.timeoutMs)
        assertNotNull(first.failure)
        assertTrue("failure: ${first.failure}", first.failure!!.startsWith("SocketTimeoutException:"))
        assertFalse("failure bocor URL/token: ${first.failure}", first.failure!!.contains("wss://"))
        assertFalse(first.failure!!.contains("auth_token"))
        assertFalse(first.failure!!.contains("dummy-auth-token"))
        assertTrue("describe: ${first.describe()}", first.describe().contains("hatch.metaaivm.com"))
        val second = result.attemptTraces[1]
        assertEquals("lease", second.kind)
        assertEquals("gw1.metaaivm.com", second.gatewayHost)
        assertEquals("gw1.metaaivm.com", second.actualHost)
        assertEquals("vm-1", second.vmId)
        assertEquals(MuseNoiseClient.LEASE_FALLBACK_TIMEOUT_MS, second.timeoutMs)
        assertNull(second.failure)
        // Diagnostik stream ikut terlampir (bukan null).
        assertNotNull(result.diagnostics)
        assertEquals(0, result.diagnostics!!.decryptFail)
    }

    @Test
    fun connect_leaseHostIsDefault_noLeaseAttempt() {
        val factory = NoiseSocketFactory { _, _ -> throw java.net.UnknownHostException("fake DNS gagal") }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReplyDetailed(
            { NativeOutcome.Ok(dummyCreds("https://hatch.metaaivm.com")) },
            "OK",
            null,
        )
        assertTrue("expected Fallback, got ${result.outcome}", result.outcome is NativeOutcome.FallbackWebView)
        assertEquals(-1, result.attemptIndex)
        // Host lease == host default → hanya 1 percobaan (default).
        assertEquals(1, result.attemptTraces.size)
        assertEquals(listOf("default"), result.attemptTraces.map { it.kind })
        // R4: kelas exception ASLI diteruskan (DNS gagal bisa
        // dibedakan dari TCP timeout / TLS gagal).
        assertTrue(
            "failure: ${result.attemptTraces[0].failure}",
            result.attemptTraces[0].failure?.startsWith("UnknownHostException:") == true,
        )
        assertEquals("hatch.metaaivm.com", result.attemptTraces[0].actualHost)
        assertNull(result.diagnostics)
    }

    @Test
    fun connect_allAttemptsFail_tracesKeptInResult() {
        val factory = NoiseSocketFactory { _, _ -> throw java.net.SocketTimeoutException("fake gagal total") }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReplyDetailed(
            { NativeOutcome.Ok(dummyCreds()) },
            "OK",
            null,
        )
        assertTrue("expected Fallback, got ${result.outcome}", result.outcome is NativeOutcome.FallbackWebView)
        assertEquals(-1, result.attemptIndex)
        assertEquals(2, result.attemptTraces.size)
        assertEquals(
            listOf("default", "lease"),
            result.attemptTraces.map { it.kind },
        )
        assertTrue(result.attemptTraces.all { it.failure?.startsWith("SocketTimeoutException:") == true })
        // actualHost tiap percobaan: default → host default, lease → host lease.
        assertEquals("hatch.metaaivm.com", result.attemptTraces[0].actualHost)
        assertEquals("gw1.metaaivm.com", result.attemptTraces[1].actualHost)
        assertNull(result.diagnostics)
    }

    // ---- Hitungan diagnostik koneksi ------------------------------------------

    @Test
    fun connection_diagnostics_countsFramesStreamsAndFirstResponseStatus() {
        // Transport pair langsung dari handshake M1 (tanpa WS).
        val init = NoiseHandshake.createInitiator()
        val resp = NoiseHandshake.createResponder()
        resp.readMessage(init.writeMessage(ByteArray(0)))
        init.readMessage(resp.writeMessage(ByteArray(0)))
        resp.readMessage(init.writeMessage(ByteArray(0)))
        val (initSend, initRecv) = init.split()
        val (respSend, _) = resp.split()
        val pair = SocketPair()
        val conn = MuseNoiseConnection(pair.clientSocket, initSend, initRecv, SystemMuseClock)
        val serverThread = Thread {
            // 1 frame sampah (decode gagal) + 5 frame bagus.
            pair.serverSocket.sendBinary(respSend.encrypt(byteArrayOf(0x80.toByte())))
            fun sendFrame(frame: ServiceFrame) {
                val req = encodeServiceRequest(0, encodeServiceFrame(frame))
                for (chunk in splitIntoChunks(req, 55L)) {
                    pair.serverSocket.sendBinary(respSend.encrypt(encodeNoiseChunk(chunk)))
                }
            }
            sendFrame(ServiceFrame(1L, null, AppResponse(200L, "x".toByteArray(), true), null, null))
            sendFrame(ServiceFrame(1L, null, null, BodyChunkData("y".toByteArray(), false), null))
            sendFrame(ServiceFrame(2L, null, AppResponse(201L, "z".toByteArray(), true), null, null))
            sendFrame(ServiceFrame(3L, null, null, null, StreamReset(404L, "gone")))
            // Gema AppRequest: frame tanpa Response/BodyChunk/Reset.
            sendFrame(ServiceFrame(2L, "echo".toByteArray(), null, null, null))
        }.also { it.start() }
        assertEquals(StreamEvent.Response(1L, 200L, "x".toByteArray(), true), conn.readNextEvent(5_000))
        assertEquals(StreamEvent.BodyChunk(1L, "y".toByteArray(), false), conn.readNextEvent(5_000))
        assertEquals(StreamEvent.Response(2L, 201L, "z".toByteArray(), true), conn.readNextEvent(5_000))
        assertEquals(StreamEvent.Reset(3L, 404L, "gone"), conn.readNextEvent(5_000))
        // Gema dilewati → baca berikutnya timeout (tidak ada lagi).
        assertNull(conn.readNextEvent(500))
        serverThread.join(5_000)
        val d = conn.snapshotDiagnostics()
        assertEquals(1, conn.skippedDecodeCount)
        assertEquals(6, d.rawWsFrames)
        assertEquals(6, d.decryptOk)
        assertEquals(0, d.decryptFail)
        assertEquals(2, d.responseFrames)
        assertEquals(1, d.bodyChunkFrames)
        assertEquals(1, d.resetFrames)
        assertEquals(1, d.echoFrames)
        assertEquals(2, d.eventsByStream[1L])
        assertEquals(1, d.eventsByStream[2L])
        assertEquals(1, d.eventsByStream[3L])
        assertEquals(200L, d.subscribeAckStatus)
        assertEquals(201L, d.streamFirstResponseStatus)
        assertEquals(2L, d.streamFirstResponseStreamId)
        // Ringkasan memuat status yang dulu hilang.
        val summary = d.summary()
        assertTrue(summary, summary.contains("subscribeAck=200"))
        assertTrue(summary, summary.contains("stream 2=201"))
        assertTrue(summary, summary.contains("rawWsFrames=6"))
    }

    @Test
    fun connection_queuedLines_totalCounted() {
        val init = NoiseHandshake.createInitiator()
        val resp = NoiseHandshake.createResponder()
        resp.readMessage(init.writeMessage(ByteArray(0)))
        init.readMessage(resp.writeMessage(ByteArray(0)))
        resp.readMessage(init.writeMessage(ByteArray(0)))
        val (initSend, initRecv) = init.split()
        val pair = SocketPair()
        val conn = MuseNoiseConnection(pair.clientSocket, initSend, initRecv, SystemMuseClock)
        conn.pushSubBytes("{\"event\":\"a\"}\n{\"event\":\"b\"}\n".toByteArray(Charsets.UTF_8))
        assertEquals(2, conn.snapshotDiagnostics().queuedLinesTotal)
        assertEquals("{\"event\":\"a\"}", conn.pollQueuedLine())
        // Baris terpotong yang dilengkapi belakangan ikut terhitung.
        conn.pushSubBytes("{\"event\":\"c\"".toByteArray(Charsets.UTF_8))
        assertEquals(2, conn.snapshotDiagnostics().queuedLinesTotal)
        conn.pushSubBytes("}\n".toByteArray(Charsets.UTF_8))
        assertEquals(3, conn.snapshotDiagnostics().queuedLinesTotal)
        assertEquals("{\"event\":\"b\"}", conn.pollQueuedLine())
        assertEquals("{\"event\":\"c\"}", conn.pollQueuedLine())
    }

    // ---- Probe /approvals tercatat --------------------------------------------

    /**
     * Server probe: handshake → baca satu AppRequest (GET /approvals)
     * → jawab Response [status] untuk stream itu.
     */
    private fun runProbeScenario(status: Int, body: String): NoiseStreamDiagnostics {
        val pair = SocketPair()
        val serverThread = Thread {
            try {
                val resp = NoiseHandshake.createResponder()
                resp.readMessage(pair.serverSocket.nextBinary(10_000)!!)
                pair.serverSocket.sendBinary(resp.writeMessage(ByteArray(0)))
                resp.readMessage(pair.serverSocket.nextBinary(10_000)!!)
                val (send, recv) = resp.split()
                val asm = ChunkAssembler()
                while (true) {
                    val raw = pair.serverSocket.nextBinary(10_000) ?: break
                    val chunk = decodeNoiseChunk(recv.decrypt(raw)) ?: continue
                    val whole = asm.feed(chunk) ?: continue
                    val sr = decodeServiceRequest(whole) ?: continue
                    val frame = decodeServiceFrame(sr.frameBytes) ?: continue
                    val app = decodeAppRequest(frame.appRequestBytes ?: continue) ?: continue
                    if (app.verb == "GET" && app.path == "/approvals") {
                        val respFrame = encodeServiceFrame(
                            ServiceFrame(
                                frame.streamId, null,
                                AppResponse(status.toLong(), body.toByteArray(Charsets.UTF_8), true),
                                null, null,
                            ),
                        )
                        val reqBytes = encodeServiceRequest(0, respFrame)
                        for (c in splitIntoChunks(reqBytes, 77L)) {
                            pair.serverSocket.sendBinary(send.encrypt(encodeNoiseChunk(c)))
                        }
                        break
                    }
                }
            } catch (t: Throwable) {
                // Diabaikan — assert utama di sisi klien.
            }
        }.also { it.start() }
        val client = MuseNoiseClient(
            socketFactory = NoiseSocketFactory { _, _ -> pair.clientSocket },
        )
        val connOutcome = client.connectNoise { NativeOutcome.Ok(dummyCreds()) }
        assertTrue(connOutcome is NativeOutcome.Ok)
        val conn = (connOutcome as NativeOutcome.Ok).data
        // fetchPendingApproval mengembalikan null di kedua skenario —
        // yang diuji: jejak probe TERCATAT, tidak ditelan.
        assertNull(conn.fetchPendingApproval(emptySet()))
        val diagnostics = conn.snapshotDiagnostics()
        conn.closeQuietly()
        serverThread.join(15_000)
        return diagnostics
    }

    @Test
    fun approvalProbe_non2xx_recorded() {
        val d = runProbeScenario(500, "{}")
        assertEquals(listOf(ApprovalProbeTrace("non-2xx", 500)), d.approvalProbes)
    }

    @Test
    fun approvalProbe_2xxNoPending_recorded() {
        val d = runProbeScenario(200, """{"approvals":[]}""")
        assertEquals(listOf(ApprovalProbeTrace("2xx-tanpa-pending")), d.approvalProbes)
    }

    // ---- Redaksi ---------------------------------------------------------------

    @Test
    fun redaction_sanitizeErrorMessage_stripsUrlAndToken() {
        val dirty = "gagal buka wss://gw1.metaaivm.com/v1/noise?vm_id=vm-1&auth_token=SECRET123 dan https://x.test/a?notary_token=NOTARY9"
        val clean = DiagnosticRedaction.sanitizeErrorMessage(dirty)
        assertFalse(clean.contains("SECRET123"))
        assertFalse(clean.contains("NOTARY9"))
        assertFalse(clean.contains("auth_token=SECRET123"))
        assertFalse(clean.contains("gw1.metaaivm.com"))
        assertFalse(clean.contains("vm_id=vm-1"))
        assertEquals("—", DiagnosticRedaction.sanitizeErrorMessage(null))
        assertEquals("—", DiagnosticRedaction.sanitizeErrorMessage("  "))
    }
}
