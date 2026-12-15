package com.masdien.musehub.core.native

import com.masdien.musehub.core.proxy.ProxyRuntime
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/**
 * Koneksi Noise di atas WebSocket (M3) — port `MuseNoiseConn` +
 * `send_request_with_id` + `read_next_event` + `unary_json` +
 * `fetch_pending_approval` ldjx7 (`protocol_muse.rs` ~baris
 * 859–1165).
 *
 * Lapisan ini TIDAK tahu soal chat: ia mengirim AppRequest dan
 * mengembalikan event stream mentah. Parser event + deadline
 * hidup di [MuseEventParser] / [MuseReplyStreamer].
 *
 * Keamanan: URL WS mengandung auth_token — tidak pernah di-log
 * di file ini (bahkan tidak ada satu pun `Log.*`). Pesan yang
 * gagal decode Protobuf dilewati diam-diam (ikut ldjx7) TAPI
 * dihitung di [skippedDecodeCount] — hitungan saja, tanpa isi.
 * (`android.util.Log` sengaja tidak dipakai: di unit test JVM
 * stub-nya melempar, seperti yang dialami M2 dengan org.json.)
 */

/** Satu pesan WebSocket Noise yang sudah di-decode. */
sealed class StreamEvent {
    data class Response(
        val streamId: Long,
        val status: Long,
        val body: ByteArray,
        val endBody: Boolean,
    ) : StreamEvent() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Response) return false
            return streamId == other.streamId && status == other.status &&
                body.contentEquals(other.body) && endBody == other.endBody
        }

        override fun hashCode(): Int {
            var result = streamId.hashCode()
            result = 31 * result + status.hashCode()
            result = 31 * result + body.contentHashCode()
            result = 31 * result + endBody.hashCode()
            return result
        }
    }

    data class BodyChunk(
        val streamId: Long,
        val data: ByteArray,
        val endBody: Boolean,
    ) : StreamEvent() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is BodyChunk) return false
            return streamId == other.streamId && data.contentEquals(other.data) &&
                endBody == other.endBody
        }

        override fun hashCode(): Int {
            var result = streamId.hashCode()
            result = 31 * result + data.contentHashCode()
            result = 31 * result + endBody.hashCode()
            return result
        }
    }

    data class Reset(
        val streamId: Long,
        val code: Long,
        val reason: String,
    ) : StreamEvent()
}

/**
 * Soket WebSocket biner minimal — abstraksi supaya unit test bisa
 * memakai soket palsu (antrian) tanpa jaringan asli.
 *
 * Kontrak: [nextBinary] mengembalikan null bila timeout habis,
 * melempar [IOException] bila koneksi putus/gagal. Pemanggil
 * ([MuseReplyStreamer]) mengandalkan [nextBinary] memblokir
 * selama [timeoutMs] (waktu nyata) — implementasi palsu yang
 * langsung mengembalikan null WAJIB memajukan jam palsu, kalau
 * tidak streamer berputar tanpa henti.
 */
interface NoiseSocket {
    /** Kirim satu pesan WS Binary; lempar IOException bila gagal. */
    @Throws(IOException::class)
    fun sendBinary(bytes: ByteArray)

    /** Terima satu pesan WS Binary; null = timeout; IOException = putus. */
    @Throws(IOException::class)
    fun nextBinary(timeoutMs: Long): ByteArray?

    fun close()
}

/** Pabrik soket — produksi memakai OkHttp, test memakai soket palsu. */
fun interface NoiseSocketFactory {
    /**
     * Buka koneksi WS ke [url] (sudah berisi query auth).
     * Menunggu sampai handshake WS selesai atau [connectTimeoutMs]
     * habis; lempar [IOException] bila gagal/timeout.
     * JANGAN log [url] — mengandung auth_token.
     */
    @Throws(IOException::class)
    fun open(url: String, connectTimeoutMs: Long): NoiseSocket
}

/** [NoiseSocket] berbasis OkHttp `newWebSocket` (dependensi sudah ada dari M2). */
class OkHttpNoiseSocketFactory(
    private val client: OkHttpClient = defaultWsClient(),
) : NoiseSocketFactory {

    companion object {
        /**
         * Client khusus WS: connect 12 dtk; read timeout 0 (tidak
         * ada — koneksi Noise idle lama antar event); write 15 dtk.
         *
         * R4: [connectTimeout] di sini hanya DEFAULT. [open]
         * membangun client per percobaan dengan connectTimeout =
         * [connectTimeoutMs] yang diminta — angka timeout percobaan
         * (mis. 24 dtk / 5 dtk) sebelumnya TIDAK berlaku untuk
         * TCP/TLS karena client ini mengunci 12 dtk.
         */
        fun defaultWsClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            // v1.0.36: WSS Noise WAJIB lewat proxy yang sama dengan
            // WebView bila proxy aktif (CONNECT tunnel lewat
            // penerus lokal) — kalau tidak, IP asli bocor ke
            // gateway Muse lewat jalur ini. Selector dinamis.
            .proxySelector(ProxyRuntime.proxySelector())
            .build()
    }

    override fun open(url: String, connectTimeoutMs: Long): NoiseSocket {
        val socket = OkHttpNoiseSocket()
        val request = Request.Builder().url(url).build()
        // R4: client per percobaan — connectTimeout mengikuti
        // timeout percobaan, bukan 12 dtk yang dikunci di atas.
        // newBuilder() berbagi connection pool/dispatcher dengan
        // client dasar, jadi tidak ada soket/pool baru yang bocor.
        val attemptClient = client.newBuilder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .build()
        attemptClient.newWebSocket(request, socket.listener)
        if (!socket.awaitOpen(connectTimeoutMs)) {
            socket.closeQuietly()
            // R4: teruskan exception ASLI dari onFailure (kelas +
            // pesan penyebab — DNS gagal / TCP timeout / TLS-SNI
            // gagal / penolakan HTTP upgrade bisa dibedakan di
            // jejak diagnostik), bukan pesan generik. Bila tidak
            // ada kegagalan yang tercatat, artinya murni timeout
            // menunggu onOpen — laporkan begitu.
            throw socket.openFailure()
                ?: IOException(
                    "Koneksi WebSocket Noise timeout setelah ${connectTimeoutMs} mdtk",
                )
        }
        return socket
    }
}

/** Implementasi [NoiseSocket] di atas satu `okhttp3.WebSocket`. */
class OkHttpNoiseSocket internal constructor() : NoiseSocket {

    private sealed class Item {
        data class Bytes(val data: ByteArray) : Item()
        data class Failure(val error: IOException) : Item()
        object Closed : Item()
    }

    private val queue = LinkedBlockingQueue<Item>()
    private val openLatch = CountDownLatch(1)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var openFailed: IOException? = null

    internal val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            this@OkHttpNoiseSocket.webSocket = webSocket
            openLatch.countDown()
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            queue.put(Item.Bytes(bytes.toByteArray()))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            // Pesan teks diabaikan (ikut ldjx7: hanya Binary diproses).
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            queue.put(Item.Closed)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            // R4: simpan penyebab ASLI (bukan wrapper generik) —
            // kelasnya membedakan DNS gagal (UnknownHostException),
            // TCP timeout (SocketTimeoutException), TLS gagal
            // (SSLHandshakeException), dan penolakan upgrade HTTP
            // (IOException "Expected HTTP 101 … 401/403"). Pesan
            // penyebab TIDAK berisi URL lengkap/token (OkHttp tidak
            // menyertakannya); lapisan pemanggil tetap meredaksi
            // pesan lewat DiagnosticRedaction sebelum ditampilkan.
            openFailed = (t as? IOException)
                ?: IOException("WebSocket Noise gagal", t)
            openLatch.countDown()
            queue.put(Item.Failure(openFailed!!))
        }
    }

    /**
     * Exception asli kegagalan open (R4) — null bila open gagal
     * murni karena timeout menunggu onOpen (tidak ada onFailure).
     */
    fun openFailure(): IOException? = openFailed

    /** Tunggu onOpen sampai [timeoutMs]; false = timeout/gagal. */
    fun awaitOpen(timeoutMs: Long): Boolean {
        val opened = openLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return opened && openFailed == null && webSocket != null
    }

    override fun sendBinary(bytes: ByteArray) {
        val ws = webSocket ?: throw IOException("WebSocket Noise belum terbuka")
        if (!ws.send(ByteString.of(*bytes))) {
            throw IOException("WebSocket Noise gagal mengirim frame")
        }
    }

    override fun nextBinary(timeoutMs: Long): ByteArray? {
        val item = queue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
        return when (item) {
            is Item.Bytes -> item.data
            is Item.Failure -> throw item.error
            Item.Closed -> throw IOException("WebSocket Noise ditutup server")
        }
    }

    override fun close() {
        closeQuietly()
    }

    internal fun closeQuietly() {
        try {
            webSocket?.close(1000, null)
        } catch (e: Exception) {
            // Diabaikan — penutupan best-effort.
        }
    }
}

/**
 * Penyangga baris JSON dari stream subscribe — port
 * `push_sub_bytes()` ldjx7: byte dipecah per `\n`; baris kosong
 * dibuang; bila sisa buffer tanpa newline ternyata satu JSON
 * utuh (diakhiri `}`), langsung diantrikan.
 */
class SubLineBuffer {
    private val buf = StringBuilder()
    private val queued = ArrayDeque<String>()

    /** Jumlah baris JSON subscribe yang pernah terbentuk (M5, diagnostik). */
    var totalQueuedLines: Int = 0
        private set

    fun push(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        buf.append(String(bytes, Charsets.UTF_8))
        while (true) {
            val pos = buf.indexOf('\n')
            if (pos < 0) break
            val line = buf.substring(0, pos + 1)
            buf.delete(0, pos + 1)
            val trimmed = line.trim()
            if (trimmed.isNotEmpty()) {
                queued.addLast(trimmed)
                totalQueuedLines++
            }
        }
        val tail = buf.toString().trim()
        if (tail.isNotEmpty() && tail.endsWith('}') && isJsonObject(tail)) {
            buf.clear()
            queued.addLast(tail)
            totalQueuedLines++
        }
    }

    fun poll(): String? = queued.removeFirstOrNull()

    fun queuedCount(): Int = queued.size

    private fun isJsonObject(s: String): Boolean = try {
        org.json.JSONObject(s)
        true
    } catch (e: Exception) {
        false
    }
}

/**
 * Saluran baca-tulis yang dipakai [MuseReplyStreamer]: event Noise
 * mentah + antrean baris JSON subscribe + cek approval.
 * [MuseNoiseConnection] adalah implementasi nyatanya; test memakai
 * palsu yang mengembalikan event skrip + memajukan jam palsu.
 */
interface NoiseReplyChannel {
    /** Baca satu event; null = timeout; IOException = putus/fatal. */
    @Throws(IOException::class)
    fun readNextEvent(timeoutMs: Long): StreamEvent?

    /** Dorong body/data event ke penyangga baris subscribe. */
    fun pushSubBytes(bytes: ByteArray)

    /** Ambil satu baris JSON subscribe yang sudah lengkap, bila ada. */
    fun pollQueuedLine(): String?

    /** Cek approval pending via Sentinel; null bila tidak ada/gagal. */
    fun fetchPendingApproval(ignoredIds: Set<String>): DirectApprovalRequest?
}

/** Hasil `unary_json`: status HTTP + body mentah sebagai teks. */
data class UnaryJsonResult(val status: Int, val bodyText: String)

/**
 * Satu hasil probe `GET /approvals` (M5, diagnostik langkah 5).
 * Hanya klasifikasi + status HTTP — TIDAK PERNAH berisi isi body,
 * alasan reset, atau secret. `outcome`: "2xx-pending",
 * "2xx-tanpa-pending", "non-2xx", "timeout", "reset", "error".
 */
data class ApprovalProbeTrace(val outcome: String, val status: Int? = null)

/**
 * Hitungan diagnostik streaming (M5, langkah 5) — hitungan saja,
 * tanpa isi pesan, tanpa secret/token/cookie/URL. Diambil lewat
 * [MuseNoiseConnection.snapshotDiagnostics] SEBELUM koneksi ditutup.
 *
 * - [rawWsFrames]: pesan biner WS yang diterima SETELAH handshake
 *   (satu chunk Noise = satu pesan WS; frame besar = beberapa chunk).
 * - [decryptOk]/[decryptFail]: hasil dekripsi Noise tiap pesan itu.
 * - Response/BodyChunk/Reset/gema: jenis frame ServiceFrame yang
 *   berhasil di-decode (gema = frame tanpa ketiganya, mis. gema
 *   AppRequest — dilewati, ikut ldjx7).
 * - [eventsByStream]: event yang dikembalikan ke streamer per
 *   stream id (1 = subscribe, 2 = chat, ≥3 = probe/unary).
 * - [subscribeAckStatus]: status Response pertama stream 1 (null
 *   bila tidak pernah tiba — ack subscribe tidak ditunggu di jalur
 *   biasa, jadi null di sini adalah temuan, bukan error).
 * - [streamFirstResponseStatus]/[streamFirstResponseStreamId]:
 *   status + stream id Response pertama di luar stream 1 — INI
 *   YANG HILANG di laporan live v1.0.7 (status Response stream 2
 *   dibuang streamer). Null bila tidak ada Response non-subscribe.
 * - [queuedLinesTotal]: baris JSON subscribe yang terbentuk.
 * - [approvalProbes]: hasil tiap probe `GET /approvals` selama
 *   streaming (sebelumnya kegagalan probe ditelan
 *   `fetchPendingApproval` yang mengembalikan null).
 */
data class NoiseStreamDiagnostics(
    val rawWsFrames: Int,
    val decryptOk: Int,
    val decryptFail: Int,
    val responseFrames: Int,
    val bodyChunkFrames: Int,
    val resetFrames: Int,
    val echoFrames: Int,
    val eventsByStream: Map<Long, Int>,
    val subscribeAckStatus: Long?,
    val streamFirstResponseStatus: Long?,
    val streamFirstResponseStreamId: Long?,
    val queuedLinesTotal: Int,
    val approvalProbes: List<ApprovalProbeTrace>,
) {
    /** Ringkasan satu baris untuk detail langkah 5 (sudah diredaksi). */
    fun summary(): String {
        val sub = eventsByStream[1L] ?: 0
        val chat = eventsByStream[2L] ?: 0
        val probe = eventsByStream.entries
            .filter { it.key >= 3L }.sumOf { it.value }
        val probes = if (approvalProbes.isEmpty()) {
            "tidak ada probe"
        } else {
            approvalProbes.groupBy { it.outcome + (it.status?.let { s -> " $s" } ?: "") }
                .entries.joinToString(", ") { (k, v) -> "$k ×${v.size}" }
        }
        return "rawWsFrames=$rawWsFrames · decrypt ok=$decryptOk/gagal=$decryptFail · " +
            "frame: Response=$responseFrames BodyChunk=$bodyChunkFrames Reset=$resetFrames gema=$echoFrames · " +
            "event: stream 1 (subscribe)=$sub, stream 2 (chat)=$chat, stream ≥3 (probe)=$probe · " +
            "subscribeAck=${subscribeAckStatus?.toString() ?: "tidak tiba"} · " +
            "status Response pertama stream ${streamFirstResponseStreamId?.toString() ?: "?"}=" +
            (streamFirstResponseStatus?.toString() ?: "tidak tiba") +
            " · baris subscribe=$queuedLinesTotal · probe /approvals: $probes"
    }
}

/**
 * Koneksi Noise: kirim AppRequest (chunk + enkripsi) dan baca event.
 * Dibuat SETELAH handshake selesai ([MuseNoiseClient] yang
 * melakukan handshake); [sendTransport]/[recvTransport] berasal
 * dari `NoiseHandshake.split()` — nonce mulai 0/0 di kedua arah.
 */
open class MuseNoiseConnection(
    protected val socket: NoiseSocket,
    private val sendTransport: StatelessTransport,
    private val recvTransport: StatelessTransport,
    protected val clock: MuseClock = SystemMuseClock,
) : NoiseReplyChannel {

    companion object {
        /** Stream subscribe selalu id 1 (ldjx7). */
        const val SUBSCRIBE_STREAM_ID = 1L

        /** Timeout `GET /approvals` (ldjx7: 8 detik). */
        const val APPROVALS_TIMEOUT_MS = 8_000L

        /** Timeout `POST /approvals/{id}/decide` (ldjx7: 15 detik). */
        const val DECIDE_TIMEOUT_MS = 15_000L

        private val secureRandom = SecureRandom()
    }

    private val assembler = ChunkAssembler()
    private val subLines = SubLineBuffer()

    /** Stream id berikutnya; mulai 2 (1 dipakai subscribe). */
    private var nextStreamId: Long = 2L

    /**
     * Jumlah frame yang dilewati diam-diam karena gagal decode
     * Protobuf (chunk / amplop / frame) — hitungan saja, tanpa isi.
     */
    var skippedDecodeCount: Int = 0
        private set

    // ---- Hitungan diagnostik M5 (lihat [NoiseStreamDiagnostics]) ----
    var rawWsFrames: Int = 0
        private set
    var decryptOk: Int = 0
        private set
    var decryptFail: Int = 0
        private set
    var responseFrames: Int = 0
        private set
    var bodyChunkFrames: Int = 0
        private set
    var resetFrames: Int = 0
        private set
    var echoFrames: Int = 0
        private set
    private val eventsByStreamCount = LinkedHashMap<Long, Int>()
    var subscribeAckStatus: Long? = null
        private set
    var streamFirstResponseStatus: Long? = null
        private set
    var streamFirstResponseStreamId: Long? = null
        private set
    private val approvalProbeTraces = mutableListOf<ApprovalProbeTrace>()

    /** Jumlah baris JSON subscribe yang pernah terbentuk. */
    val queuedLinesTotal: Int get() = subLines.totalQueuedLines

    /** Salinan hitungan diagnostik saat ini (hitung saja, tanpa isi). */
    fun snapshotDiagnostics(): NoiseStreamDiagnostics = NoiseStreamDiagnostics(
        rawWsFrames = rawWsFrames,
        decryptOk = decryptOk,
        decryptFail = decryptFail,
        responseFrames = responseFrames,
        bodyChunkFrames = bodyChunkFrames,
        resetFrames = resetFrames,
        echoFrames = echoFrames,
        eventsByStream = eventsByStreamCount.toMap(),
        subscribeAckStatus = subscribeAckStatus,
        streamFirstResponseStatus = streamFirstResponseStatus,
        streamFirstResponseStreamId = streamFirstResponseStreamId,
        queuedLinesTotal = queuedLinesTotal,
        approvalProbes = approvalProbeTraces.toList(),
    )

    /** Catat satu event yang dikembalikan ke streamer (M5). */
    private fun recordEvent(streamId: Long, kind: String, status: Long? = null) {
        eventsByStreamCount[streamId] = (eventsByStreamCount[streamId] ?: 0) + 1
        if (kind == "response") {
            if (streamId == SUBSCRIBE_STREAM_ID) {
                if (subscribeAckStatus == null) subscribeAckStatus = status
            } else if (streamFirstResponseStatus == null) {
                streamFirstResponseStatus = status
                streamFirstResponseStreamId = streamId
            }
        }
    }

    fun allocStreamId(): Long {
        val id = nextStreamId
        nextStreamId = nextStreamId.saturatingAdd(1)
        return id
    }

    /**
     * Kirim satu AppRequest: bangun amplop → potong chunk →
     * enkripsi tiap chunk (nonce naik 1 per chunk) → satu pesan
     * WS Binary per chunk. [chunkIdSupplier] bisa disuntik di test
     * supaya chunk_id deterministik.
     */
    @Throws(IOException::class, NoiseException::class)
    open fun sendRequest(
        streamId: Long,
        service: Int,
        verb: String,
        path: String,
        body: ByteArray,
        chunkIdSupplier: () -> Long = { secureRandom.nextLong() },
    ) {
        val appBytes = encodeAppRequest(
            AppRequest(
                verb = verb,
                path = path,
                headers = buildAppRequestHeaders(verb, body),
                body = body,
            ),
        )
        val frameBytes = encodeServiceFrame(
            ServiceFrame(streamId, appBytes, null, null, null),
        )
        val serviceReq = encodeServiceRequest(service, frameBytes)
        val chunkId = chunkIdSupplier()
        for (chunk in splitIntoChunks(serviceReq, chunkId)) {
            val plain = encodeNoiseChunk(chunk)
            val cipher = try {
                sendTransport.encrypt(plain)
            } catch (e: NoiseException) {
                throw IOException("Noise gagal mengenkripsi frame", e)
            }
            socket.sendBinary(cipher)
        }
    }

    /**
     * Baca satu event. Null = timeout. IOException = koneksi
     * putus / dekripsi gagal (fatal — pemanggil berhenti).
     * Frame yang gagal decode dilewati diam-diam (dihitung).
     */
    @Throws(IOException::class)
    override open fun readNextEvent(timeoutMs: Long): StreamEvent? {
        val deadline = clock.nowMillis() + timeoutMs
        while (true) {
            val remaining = deadline - clock.nowMillis()
            if (remaining <= 0) return null
            val raw = socket.nextBinary(remaining) ?: return null
            rawWsFrames++
            val plain = try {
                recvTransport.decrypt(raw)
            } catch (e: NoiseException) {
                decryptFail++
                throw IOException("Noise gagal mendekripsi frame", e)
            }
            decryptOk++
            val chunk = decodeNoiseChunk(plain)
            if (chunk == null) {
                skippedDecodeCount++
                continue
            }
            val whole = assembler.feed(chunk) ?: continue
            val frameBytes = decodeServiceRequest(whole)?.frameBytes
            if (frameBytes == null) {
                skippedDecodeCount++
                continue
            }
            val frame = decodeServiceFrame(frameBytes)
            if (frame == null) {
                skippedDecodeCount++
                continue
            }
            frame.response?.let {
                responseFrames++
                recordEvent(frame.streamId, "response", it.status)
                return StreamEvent.Response(frame.streamId, it.status, it.body, it.endBody)
            }
            frame.bodyChunk?.let {
                bodyChunkFrames++
                recordEvent(frame.streamId, "bodyChunk")
                return StreamEvent.BodyChunk(frame.streamId, it.data, it.endBody)
            }
            frame.reset?.let {
                resetFrames++
                recordEvent(frame.streamId, "reset")
                return StreamEvent.Reset(frame.streamId, it.code, it.reason)
            }
            // Frame tanpa Response/BodyChunk/Reset (mis. gema
            // AppRequest) — lewati, lanjut baca.
            echoFrames++
        }
    }

    override fun pushSubBytes(bytes: ByteArray) {
        subLines.push(bytes)
    }

    override fun pollQueuedLine(): String? = subLines.poll()

    /**
     * Tunggu ack subscribe (Response stream 1) sampai [timeoutMs].
     * Dipakai `resolveApprovalAndResume` (ikut ldjx7); jalur kirim
     * biasa TIDAK menunggu ack — langsung kirim /chat/stream.
     */
    fun awaitSubscribeAck(timeoutMs: Long) {
        val deadline = clock.nowMillis() + timeoutMs
        while (true) {
            val remaining = deadline - clock.nowMillis()
            if (remaining <= 0) return
            val ev = try {
                readNextEvent(remaining)
            } catch (e: IOException) {
                return
            } ?: return
            when (ev) {
                is StreamEvent.Response -> {
                    pushSubBytes(ev.body)
                    if (ev.streamId == SUBSCRIBE_STREAM_ID) return
                }
                is StreamEvent.BodyChunk -> pushSubBytes(ev.data)
                is StreamEvent.Reset -> {
                    if (ev.streamId == SUBSCRIBE_STREAM_ID) return
                }
            }
        }
    }

    /**
     * Request-response tunggal di atas Noise (`unary_json` ldjx7):
     * kirim dengan stream id baru, kumpulkan Response/BodyChunk
     * stream itu sampai `end_body`; body stream lain didorong ke
     * antrean baris subscribe. Timeout / Reset target → IOException.
     */
    @Throws(IOException::class)
    open fun unaryJson(
        service: Int,
        verb: String,
        path: String,
        body: ByteArray,
        timeoutMs: Long,
    ): UnaryJsonResult {
        val targetSid = allocStreamId()
        sendRequest(targetSid, service, verb, path, body)
        val deadline = clock.nowMillis() + timeoutMs
        var respStatus = 200
        val respBytes = ByteArrayOutputStream()
        while (true) {
            val now = clock.nowMillis()
            if (now >= deadline) throw IOException("Noise request $path timeout")
            val ev = readNextEvent(deadline - now)
                ?: throw IOException("Noise request $path timeout")
            when (ev) {
                is StreamEvent.Response -> {
                    if (ev.streamId == targetSid) {
                        respStatus = ev.status.toInt()
                        respBytes.write(ev.body)
                        if (ev.endBody) break
                    } else {
                        pushSubBytes(ev.body)
                    }
                }
                is StreamEvent.BodyChunk -> {
                    if (ev.streamId == targetSid) {
                        respBytes.write(ev.data)
                        if (ev.endBody) break
                    } else {
                        pushSubBytes(ev.data)
                    }
                }
                is StreamEvent.Reset -> {
                    if (ev.streamId == targetSid) {
                        throw IOException("Noise $path direset (${ev.code}): ${ev.reason}")
                    }
                }
            }
        }
        return UnaryJsonResult(respStatus, respBytes.toString(Charsets.UTF_8))
    }

    /**
     * `GET /approvals` (Sentinel): kembalikan approval pending
     * pertama yang id-nya tidak ada di [ignoredIds]; null bila
     * tidak ada / status bukan 2xx / jaringan gagal / body bukan
     * JSON. Kegagalan di sini TIDAK fatal — pemanggil lanjut
     * streaming seolah tidak ada approval.
     */
    override open fun fetchPendingApproval(ignoredIds: Set<String>): DirectApprovalRequest? {
        val result = try {
            unaryJson(SERVICE_SENTINEL, "GET", "/approvals", ByteArray(0), APPROVALS_TIMEOUT_MS)
        } catch (e: IOException) {
            // M5: kegagalan probe JANGAN ditelan diam-diam — catat
            // klasifikasinya (timeout / Reset / error jaringan) supaya
            // langkah 5 bisa menampilkan "probe gagal: timeout ×N".
            // Pesan exception TIDAK disimpan (bisa berisi path saja,
            // tapi klasifikasinya sudah cukup).
            val outcome = when {
                e.message?.contains("timeout", ignoreCase = true) == true -> "timeout"
                e.message?.contains("direset") == true -> "reset"
                else -> "error"
            }
            approvalProbeTraces += ApprovalProbeTrace(outcome)
            return null
        } catch (e: Exception) {
            approvalProbeTraces += ApprovalProbeTrace("error")
            return null
        }
        if (result.status !in 200..299) {
            approvalProbeTraces += ApprovalProbeTrace("non-2xx", result.status)
            return null
        }
        for (item in findPendingApprovalItems(result.bodyText)) {
            val status = try {
                item.optString("status", "pending")
            } catch (e: Exception) {
                "pending"
            }.lowercase().trim()
            if (status != "pending") continue
            val aid = try {
                item.optString("approval_id", "").trim()
            } catch (e: Exception) {
                ""
            }
            if (aid.isEmpty() || aid in ignoredIds) continue
            approvalProbeTraces += ApprovalProbeTrace("2xx-pending")
            return MuseApproval.buildRequest(item, aid)
        }
        approvalProbeTraces += ApprovalProbeTrace("2xx-tanpa-pending")
        return null
    }

    /**
     * `POST /approvals/{id}/decide` (Sentinel). 401/403 → NeedsAuth;
     * status lain di luar 2xx / jaringan gagal → FallbackWebView.
     * Keputusan [decision] dinormalisasi dulu (`allow` →
     * `allow_once`, dst. — lihat [MuseApproval.normalizeDecision]).
     */
    open fun decideApproval(
        approvalId: String,
        decision: String,
        expectedMessageRevision: Long? = null,
        allowAlwaysScope: String? = null,
    ): NativeOutcome<Unit> {
        val cleanId = approvalId.trim()
        if (!MuseApproval.isValidApprovalId(cleanId)) {
            return NativeOutcome.FallbackWebView("ID approval tidak valid")
        }
        val cleanDecision = MuseApproval.normalizeDecision(decision)
        val body = MuseApproval.buildDecideBody(
            cleanId, cleanDecision, expectedMessageRevision, allowAlwaysScope,
        )
        val result = try {
            unaryJson(
                SERVICE_SENTINEL, "POST", "/approvals/$cleanId/decide",
                body.toByteArray(Charsets.UTF_8), DECIDE_TIMEOUT_MS,
            )
        } catch (e: IOException) {
            return NativeOutcome.FallbackWebView("Pengiriman keputusan approval gagal (jaringan)")
        } catch (e: NoiseException) {
            return NativeOutcome.FallbackWebView("Pengiriman keputusan approval gagal")
        }
        if (result.status == 401 || result.status == 403) {
            return NativeOutcome.NeedsAuth("Sesi Muse kedaluwarsa (HTTP ${result.status})")
        }
        if (result.status !in 200..299) {
            return NativeOutcome.FallbackWebView(
                "Keputusan approval ditolak server (HTTP ${result.status})",
            )
        }
        return NativeOutcome.Ok(Unit)
    }

    fun closeQuietly() {
        try {
            socket.close()
        } catch (e: Exception) {
            // Diabaikan — penutupan best-effort.
        }
    }

    private fun Long.saturatingAdd(n: Long): Long {
        val r = this + n
        // Overflow Long hanya bila mendekati MAX — praktis tidak terjadi.
        return if (r < this) Long.MAX_VALUE else r
    }
}
