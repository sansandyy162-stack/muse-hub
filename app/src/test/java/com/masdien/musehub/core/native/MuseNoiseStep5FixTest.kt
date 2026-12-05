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
 * Unit test M5 — perbaikan langkah 5 PoC native (v1.0.8).
 *
 * Hermetic: TIDAK ADA jaringan asli. WS lewat pasangan soket
 * antrean + server palsu (pola M3) yang melakukan handshake Noise
 * responder sungguhan. Semua nilai dummy. Yang diuji:
 * - keputusan retry host (murni): host lease == host default →
 *   tanpa lease-retry; host lease lain → lease, lease-retry, default;
 * - percobaan 1 gagal → ulangan gateway lease YANG SAMA (bukan
 *   langsung default); ulangan gagal juga → baru URL default;
 * - jejak percobaan (alasan gagal + host/vmId tiap percobaan)
 *   diredaksi — tanpa URL/token;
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

    // ---- Keputusan retry host (murni) ----------------------------------------

    @Test
    fun planConnectAttempts_defaultHost_skipsLeaseRetry() {
        assertTrue(MuseNoiseClient.isDefaultHost("https://hatch.metaaivm.com"))
        assertTrue(MuseNoiseClient.isDefaultHost("https://hatch.metaaivm.com/v1/noise"))
        assertEquals(
            listOf("lease", "default"),
            MuseNoiseClient.planConnectAttempts(leaseIsDefaultHost = true),
        )
    }

    @Test
    fun planConnectAttempts_leaseHost_retriesSameLeaseFirst() {
        assertFalse(MuseNoiseClient.isDefaultHost("https://gw1.metaaivm.com"))
        assertFalse(MuseNoiseClient.isDefaultHost("https://gw2.metaaivm.com"))
        // Gateway tidak valid → resolver jatuh ke URL default, jadi
        // dianggap host default (ulangan lease dilewati — benar).
        assertTrue(MuseNoiseClient.isDefaultHost("bukan-url"))
        assertEquals(
            listOf("lease", "lease-retry", "default"),
            MuseNoiseClient.planConnectAttempts(leaseIsDefaultHost = false),
        )
    }

    // ---- Retry gateway lease (integrasi soket palsu) -------------------------

    @Test
    fun connect_leaseRetrySameHost_succeeds_tracesRedacted() {
        val pair = SocketPair()
        val server = FakeServer(pair.serverSocket, chatEvents())
        val serverThread = Thread { server.run() }.also { it.start() }
        val openedUrls = mutableListOf<String>()
        val refreshFlags = mutableListOf<Boolean>()
        val factory = NoiseSocketFactory { url, _ ->
            openedUrls.add(url)
            if (openedUrls.size == 1) throw IOException("fake koneksi gagal")
            pair.clientSocket
        }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReplyDetailed(
            getCreds = { force ->
                refreshFlags.add(force)
                NativeOutcome.Ok(dummyCreds())
            },
            prompt = "OK",
        )
        serverThread.join(15_000)
        assertNull(server.error?.let { "server error: $it" }, server.error)
        assertTrue("expected Ok, got ${result.outcome}", result.outcome is NativeOutcome.Ok)
        // Ulangan memakai gateway lease YANG SAMA, bukan default.
        assertEquals(listOf(false, true), refreshFlags)
        assertEquals(2, openedUrls.size)
        assertTrue(openedUrls[0].startsWith("wss://gw1.metaaivm.com/v1/noise?"))
        assertTrue(openedUrls[1].startsWith("wss://gw1.metaaivm.com/v1/noise?"))
        assertFalse(result.usedDefaultUrl)
        assertEquals(1, result.attemptIndex)
        // Jejak: percobaan 1 gagal (kelas + pesan saja), percobaan 2 OK.
        assertEquals(2, result.attemptTraces.size)
        val first = result.attemptTraces[0]
        assertEquals("lease", first.kind)
        assertEquals("gw1.metaaivm.com", first.gatewayHost)
        assertEquals("vm-1", first.vmId)
        assertEquals(NoiseWsUrl.CONNECT_TIMEOUT_MS, first.timeoutMs)
        assertNotNull(first.failure)
        assertTrue("failure: ${first.failure}", first.failure!!.startsWith("IOException:"))
        assertFalse("failure bocor URL/token: ${first.failure}", first.failure!!.contains("wss://"))
        assertFalse(first.failure!!.contains("auth_token"))
        assertFalse(first.failure!!.contains("dummy-auth-token"))
        val second = result.attemptTraces[1]
        assertEquals("lease-retry", second.kind)
        assertEquals("gw1.metaaivm.com", second.gatewayHost)
        assertEquals("vm-1", second.vmId)
        assertEquals(MuseNoiseClient.LEASE_RETRY_TIMEOUT_MS, second.timeoutMs)
        assertNull(second.failure)
        // Diagnostik stream ikut terlampir (bukan null).
        assertNotNull(result.diagnostics)
        assertEquals(0, result.diagnostics!!.decryptFail)
    }

    @Test
    fun connect_leaseRetryFails_thenDefault_succeeds() {
        val pair = SocketPair()
        val server = FakeServer(pair.serverSocket, chatEvents())
        val serverThread = Thread { server.run() }.also { it.start() }
        val openedUrls = mutableListOf<String>()
        val factory = NoiseSocketFactory { url, _ ->
            openedUrls.add(url)
            if (openedUrls.size <= 2) throw IOException("fake koneksi gagal")
            pair.clientSocket
        }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReplyDetailed(
            { NativeOutcome.Ok(dummyCreds()) },
            "OK",
        )
        serverThread.join(15_000)
        assertNull(server.error?.let { "server error: $it" }, server.error)
        assertTrue("expected Ok, got ${result.outcome}", result.outcome is NativeOutcome.Ok)
        assertEquals(3, openedUrls.size)
        assertTrue(openedUrls[0].startsWith("wss://gw1.metaaivm.com/v1/noise?"))
        assertTrue(openedUrls[1].startsWith("wss://gw1.metaaivm.com/v1/noise?"))
        assertTrue(openedUrls[2].startsWith(NoiseWsUrl.DEFAULT_NOISE_WS + "?"))
        assertTrue(result.usedDefaultUrl)
        assertEquals(2, result.attemptIndex)
        assertEquals(
            listOf("lease", "lease-retry", "default"),
            result.attemptTraces.map { it.kind },
        )
        assertTrue(result.attemptTraces[2].failure == null)
    }

    @Test
    fun connect_leaseHostIsDefault_noExtraRetry() {
        val pair = SocketPair()
        val server = FakeServer(pair.serverSocket, chatEvents())
        val serverThread = Thread { server.run() }.also { it.start() }
        val openedUrls = mutableListOf<String>()
        val factory = NoiseSocketFactory { url, _ ->
            openedUrls.add(url)
            if (openedUrls.size == 1) throw IOException("fake koneksi gagal")
            pair.clientSocket
        }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReplyDetailed(
            { NativeOutcome.Ok(dummyCreds("https://hatch.metaaivm.com")) },
            "OK",
        )
        serverThread.join(15_000)
        assertNull(server.error?.let { "server error: $it" }, server.error)
        assertTrue("expected Ok, got ${result.outcome}", result.outcome is NativeOutcome.Ok)
        // Host lease == host default → langsung default, tanpa lease-retry.
        assertEquals(2, openedUrls.size)
        assertTrue(openedUrls[1].startsWith(NoiseWsUrl.DEFAULT_NOISE_WS + "?"))
        assertEquals(listOf("lease", "default"), result.attemptTraces.map { it.kind })
    }

    @Test
    fun connect_allAttemptsFail_tracesKeptInResult() {
        val factory = NoiseSocketFactory { _, _ -> throw IOException("fake gagal total") }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReplyDetailed(
            { NativeOutcome.Ok(dummyCreds()) },
            "OK",
        )
        assertTrue("expected Fallback, got ${result.outcome}", result.outcome is NativeOutcome.FallbackWebView)
        assertEquals(-1, result.attemptIndex)
        assertEquals(3, result.attemptTraces.size)
        assertEquals(
            listOf("lease", "lease-retry", "default"),
            result.attemptTraces.map { it.kind },
        )
        assertTrue(result.attemptTraces.all { it.failure?.startsWith("IOException:") == true })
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
