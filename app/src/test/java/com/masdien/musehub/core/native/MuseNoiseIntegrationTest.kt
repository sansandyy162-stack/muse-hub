package com.masdien.musehub.core.native

import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test M3 — integrasi end-to-end di atas soket palsu.
 *
 * TIDAK ADA jaringan asli: pasangan soket antrian menghubungkan
 * klien ([MuseNoiseClient]) dengan "server" palsu (thread) yang
 * melakukan handshake Noise responder M1 sungguhan, membaca
 * AppRequest, lalu mengirim event subscribe. Semua nilai dummy.
 *
 * Satu-satunya yang TIDAK diuji di sini (tidak mungkin dari VM):
 * server Muse sungguhan — itu M4.
 */
class MuseNoiseIntegrationTest {

    /** Soket palsu: kirim → antrean lawan, terima ← antrean sendiri. */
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

    /** Server palsu: handshake responder + baca 2 request + kirim event. */
    private class FakeServer(
        private val socket: NoiseSocket,
        private val msg2Payload: ByteArray = ByteArray(0),
        private val readTimeoutMs: Long = 10_000L,
        private val onRequests: (List<AppRequest>) -> Unit = {},
        private val eventsToSend: List<String> = emptyList(),
    ) {
        var error: Throwable? = null

        fun run() {
            try {
                val resp = NoiseHandshake.createResponder()
                val m1 = socket.nextBinary(readTimeoutMs)
                    ?: throw IOException("server: tidak ada msg1")
                resp.readMessage(m1)
                socket.sendBinary(resp.writeMessage(msg2Payload))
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
                onRequests(requests)
                // Ack subscribe: Response stream 1, body kosong.
                sendFrame(send, ServiceFrame(1L, null, AppResponse(200L, ByteArray(0), true), null, null))
                // Event: semua baris JSON, dipecah dua BodyChunk
                // supaya penyangga baris diuji (baris terpotong).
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

    private fun dummyCreds() = MuseGatewayCreds(
        vmId = "vm-1",
        gatewayUrl = "https://gw1.metaaivm.com",
        authToken = "dummy-auth-token",
        notaryToken = null,
    )

    @Test
    fun endToEnd_sendAndStreamReply() {
        val pair = SocketPair()
        val received = mutableListOf<AppRequest>()
        val server = FakeServer(
            pair.serverSocket,
            onRequests = { received.addAll(it) },
            eventsToSend = chatEvents(),
        )
        val serverThread = Thread { server.run() }.also { it.start() }
        val client = MuseNoiseClient(
            socketFactory = NoiseSocketFactory { _, _ -> pair.clientSocket },
        )
        val result = client.sendAndStreamReply(dummyCreds(), "OK")
        serverThread.join(15_000)
        assertNull(server.error?.let { "server error: $it" }, server.error)
        assertTrue("expected Ok, got $result", result is NativeOutcome.Ok)
        assertEquals("Halo dari Muse", (result as NativeOutcome.Ok).data)

        assertEquals(2, received.size)
        assertEquals("POST", received[0].verb)
        assertEquals("/chat/subscribe", received[0].path)
        assertEquals("""{"delta_stream": true}""", String(received[0].body, Charsets.UTF_8))
        assertEquals("POST", received[1].verb)
        assertEquals("/chat/stream", received[1].path)
        val chatBody = JSONObject(String(received[1].body, Charsets.UTF_8))
        assertEquals("OK", chatBody.getJSONArray("items").getJSONObject(0).getString("text"))
        assertEquals("text", chatBody.getJSONArray("items").getJSONObject(0).getString("type"))
        assertEquals("delta_stream", chatBody.getJSONArray("capabilities").getString(0))
        assertTrue(chatBody.getString("node_id").isNotEmpty())
    }

    @Test
    fun endToEnd_msg2Confidential_fallbackWebView() {
        val pair = SocketPair()
        val server = FakeServer(
            pair.serverSocket,
            msg2Payload = "this is a confidential vm".toByteArray(Charsets.UTF_8),
            readTimeoutMs = 2_000L,
        )
        val serverThread = Thread { server.run() }.also { it.start() }
        val client = MuseNoiseClient(
            socketFactory = NoiseSocketFactory { _, _ -> pair.clientSocket },
        )
        val result = client.sendAndStreamReply(dummyCreds(), "OK")
        assertTrue("expected FallbackWebView, got $result", result is NativeOutcome.FallbackWebView)
        serverThread.join(15_000)
    }

    @Test
    fun connect_defaultFails_thenLeaseGateway_succeeds_singleCredsFetch() {
        // R4 (urutan dibalik dari M5): percobaan 1 (URL default)
        // gagal → percobaan 2 (gateway lease, fallback terakhir)
        // berhasil — dengan kredensial YANG SAMA (satu fetch, bukan
        // wake+lease+token baru per percobaan).
        val pair = SocketPair()
        val server = FakeServer(pair.serverSocket, eventsToSend = chatEvents())
        val serverThread = Thread { server.run() }.also { it.start() }
        val openedUrls = mutableListOf<String>()
        val refreshFlags = mutableListOf<Boolean>()
        val factory = NoiseSocketFactory { url, _ ->
            openedUrls.add(url)
            if (openedUrls.size == 1) throw IOException("fake koneksi gagal")
            pair.clientSocket
        }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReply(
            getCreds = { force ->
                refreshFlags.add(force)
                NativeOutcome.Ok(dummyCreds())
            },
            prompt = "OK",
        )
        serverThread.join(15_000)
        assertNull(server.error?.let { "server error: $it" }, server.error)
        assertEquals(listOf(false), refreshFlags)
        assertEquals(2, openedUrls.size)
        assertTrue(openedUrls[0].startsWith(NoiseWsUrl.DEFAULT_NOISE_WS + "?"))
        assertTrue(openedUrls[1].startsWith("wss://gw1.metaaivm.com/v1/noise?"))
        assertTrue(openedUrls[1].contains("app_id=hatch-web"))
        assertTrue("expected Ok, got $result", result is NativeOutcome.Ok)
        assertEquals("Halo dari Muse", (result as NativeOutcome.Ok).data)
    }

    @Test
    fun connect_bothAttemptsFail_fallback() {
        val factory = NoiseSocketFactory { _, _ -> throw IOException("fake gagal") }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReply(dummyCreds(), "OK")
        assertTrue("expected FallbackWebView, got $result", result is NativeOutcome.FallbackWebView)
    }

    @Test
    fun sendAndStreamReply_needsAuthPropagated_socketNeverOpened() {
        var opened = 0
        val factory = NoiseSocketFactory { _, _ ->
            opened++
            throw IOException("tidak boleh dipanggil")
        }
        val client = MuseNoiseClient(socketFactory = factory)
        val result = client.sendAndStreamReply(
            getCreds = { NativeOutcome.NeedsAuth("sesi mati") },
            prompt = "OK",
        )
        assertTrue("expected NeedsAuth, got $result", result is NativeOutcome.NeedsAuth)
        assertEquals(0, opened)
    }

    @Test
    fun connection_skipsUndecodableFrames_countsThem() {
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
            // Frame sampah: plaintext 1 byte 0x80 → varint terpotong → decode gagal.
            pair.serverSocket.sendBinary(respSend.encrypt(byteArrayOf(0x80.toByte())))
            // Frame bagus sesudahnya: Response stream 1.
            val frame = encodeServiceFrame(
                ServiceFrame(1L, null, AppResponse(200L, "x".toByteArray(), true), null, null),
            )
            val req = encodeServiceRequest(0, frame)
            for (chunk in splitIntoChunks(req, 55L)) {
                pair.serverSocket.sendBinary(respSend.encrypt(encodeNoiseChunk(chunk)))
            }
        }.also { it.start() }
        val ev = conn.readNextEvent(5_000)
        assertEquals(StreamEvent.Response(1L, 200L, "x".toByteArray(), true), ev)
        assertEquals(1, conn.skippedDecodeCount)
        serverThread.join(5_000)
    }

    /**
     * Server decide: handshake → baca subscribe + decide → jawab
     * Response [status] untuk stream decide. Mengembalikan hasil
     * `decideApproval()` + request decide yang tertangkap.
     */
    private fun runDecideScenario(status: Int): Triple<NativeOutcome<Unit>, AppRequest, Int> {
        val pair = SocketPair()
        var decideRequest: AppRequest? = null
        var decideService = -1
        val serverThread = Thread {
            try {
                val resp = NoiseHandshake.createResponder()
                resp.readMessage(pair.serverSocket.nextBinary(10_000)!!)
                pair.serverSocket.sendBinary(resp.writeMessage(ByteArray(0)))
                resp.readMessage(pair.serverSocket.nextBinary(10_000)!!)
                val (send, recv) = resp.split()
                val asm = ChunkAssembler()
                var subscribeSeen = false
                while (true) {
                    val raw = pair.serverSocket.nextBinary(10_000) ?: break
                    val chunk = decodeNoiseChunk(recv.decrypt(raw)) ?: continue
                    val whole = asm.feed(chunk) ?: continue
                    val sr = decodeServiceRequest(whole)!!
                    val frame = decodeServiceFrame(sr.frameBytes)!!
                    val app = decodeAppRequest(frame.appRequestBytes!!)!!
                    if (!subscribeSeen) {
                        subscribeSeen = true
                        continue
                    }
                    decideRequest = app
                    decideService = sr.service.toInt()
                    val respFrame = encodeServiceFrame(
                        ServiceFrame(
                            frame.streamId, null,
                            AppResponse(status.toLong(), "{}".toByteArray(), true), null, null,
                        ),
                    )
                    val reqBytes = encodeServiceRequest(0, respFrame)
                    for (c in splitIntoChunks(reqBytes, 77L)) {
                        pair.serverSocket.sendBinary(send.encrypt(encodeNoiseChunk(c)))
                    }
                    break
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
        conn.sendRequest(
            MuseNoiseConnection.SUBSCRIBE_STREAM_ID, SERVICE_DAEMON, "POST",
            "/chat/subscribe", """{"delta_stream": true}""".toByteArray(Charsets.UTF_8),
        )
        val result = conn.decideApproval("appr-1", "allow")
        conn.closeQuietly()
        serverThread.join(15_000)
        return Triple(result, decideRequest!!, decideService)
    }

    @Test
    fun decideApproval_success_sendsSentinelDecide() {
        val (result, decideRequest, decideService) = runDecideScenario(200)
        assertTrue("expected Ok, got $result", result is NativeOutcome.Ok)
        assertEquals(SERVICE_SENTINEL, decideService)
        assertEquals("POST", decideRequest.verb)
        assertEquals("/approvals/appr-1/decide", decideRequest.path)
        val body = JSONObject(String(decideRequest.body, Charsets.UTF_8))
        assertEquals("appr-1", body.getString("approval_id"))
        assertEquals("allow_once", body.getString("decision"))
        assertEquals("ui", body.getString("notification_channel"))
    }

    @Test
    fun decideApproval_403_needsAuth() {
        val (result, _, _) = runDecideScenario(403)
        assertTrue("expected NeedsAuth, got $result", result is NativeOutcome.NeedsAuth)
    }
}
