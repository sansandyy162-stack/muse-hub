package com.masdien.musehub.core.native

import java.io.IOException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Klien chat Noise (M3) — port `connect_muse_noise()` +
 * `send_and_stream_reply()` + `resolve_approval_and_resume()`
 * ldjx7 (`protocol_muse.rs` ~baris 1422–1560, 2094–2160, 2162–2260).
 *
 * Alur `sendAndStreamReply`:
 * 1. Konek WS (2 percobaan) + handshake Noise XX (initiator,
 *    payload kosong) → [MuseNoiseConnection].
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
) {

    companion object {
        /** Stream subscribe selalu id 1 (ldjx7). */
        const val SUBSCRIBE_STREAM_ID = 1L

        /** Body /chat/subscribe. */
        const val SUBSCRIBE_BODY = """{"delta_stream": true}"""

        /** Jeda tunggu ack subscribe di jalur resume (ldjx7: 2 detik). */
        const val SUBSCRIBE_ACK_TIMEOUT_MS = 2_000L
    }

    /**
     * Kirim satu pesan teks dan terima balasannya.
     * [getCreds] dipanggil dengan `forceRefresh = false` di
     * percobaan ke-1 (kredensial cache) dan `true` di percobaan
     * ke-2 (kredensial baru) — produksi meneruskan
     * `MuseAuthClient::fetchGatewayCreds`.
     * [onProgress] menerima teks balasan sejauh ini saat streaming
     * (throttle ≥8 karakter / 40 ms, ikut ldjx7).
     */
    fun sendAndStreamReply(
        getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
        prompt: String,
        onProgress: ((String) -> Unit)? = null,
    ): NativeOutcome<String> {
        val conn = when (val c = connectNoise(getCreds)) {
            is NativeOutcome.Ok -> c.data
            is NativeOutcome.NeedsAuth -> return c
            is NativeOutcome.FallbackWebView -> return c
            is NativeOutcome.NeedsApproval ->
                return NativeOutcome.FallbackWebView("Kredensial gateway tidak terduga")
        }
        try {
            try {
                conn.sendRequest(
                    SUBSCRIBE_STREAM_ID, SERVICE_DAEMON, "POST", "/chat/subscribe",
                    SUBSCRIBE_BODY.toByteArray(Charsets.UTF_8),
                )
            } catch (e: Exception) {
                return NativeOutcome.FallbackWebView("chat.subscribe gagal dikirim")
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
                return NativeOutcome.FallbackWebView("chat.stream gagal dikirim")
            }
            val ignored = mutableSetOf<String>()
            val streamer = MuseReplyStreamer(
                channel = conn,
                clock = clock,
                approvalLookup = { ids -> conn.fetchPendingApproval(ids) },
                onProgress = onProgress,
            )
            return streamer.stream(ignored)
        } finally {
            conn.closeQuietly()
        }
    }

    /**
     * Overload praktis: kredensial sudah di tangan (dipakai test +
     * M4). Percobaan ke-2 memakai kredensial yang sama dengan
     * URL default — untuk kredensial benar-benar baru, pakai
     * overload [sendAndStreamReply] dengan supplier.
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
    ): NativeOutcome<String> {
        val cleanId = approvalId.trim()
        if (!MuseApproval.isValidApprovalId(cleanId)) {
            return NativeOutcome.FallbackWebView("ID approval tidak valid")
        }
        val conn = when (val c = connectNoise(getCreds)) {
            is NativeOutcome.Ok -> c.data
            is NativeOutcome.NeedsAuth -> return c
            is NativeOutcome.FallbackWebView -> return c
            is NativeOutcome.NeedsApproval ->
                return NativeOutcome.FallbackWebView("Kredensial gateway tidak terduga")
        }
        try {
            try {
                conn.sendRequest(
                    SUBSCRIBE_STREAM_ID, SERVICE_DAEMON, "POST", "/chat/subscribe",
                    SUBSCRIBE_BODY.toByteArray(Charsets.UTF_8),
                )
            } catch (e: Exception) {
                return NativeOutcome.FallbackWebView("chat.subscribe gagal dikirim")
            }
            conn.awaitSubscribeAck(SUBSCRIBE_ACK_TIMEOUT_MS)
            when (val decided = conn.decideApproval(
                cleanId, decision, expectedMessageRevision, allowAlwaysScope,
            )) {
                is NativeOutcome.Ok -> { /* lanjut streaming */ }
                is NativeOutcome.NeedsAuth -> return decided
                is NativeOutcome.FallbackWebView -> return decided
                is NativeOutcome.NeedsApproval ->
                    return NativeOutcome.FallbackWebView("Keputusan approval tidak terduga")
            }
            val ignored = mutableSetOf(cleanId)
            val streamer = MuseReplyStreamer(
                channel = conn,
                clock = clock,
                approvalLookup = { ids -> conn.fetchPendingApproval(ids) },
                onProgress = onProgress,
            )
            return streamer.stream(ignored)
        } finally {
            conn.closeQuietly()
        }
    }

    /**
     * Konek WS + handshake Noise (port `connect_muse_noise()`).
     * Dua percobaan WS: (1) gateway dari lease + kredensial cache,
     * (2) URL default + kredensial baru. Gagal WS → coba lagi;
     * gagal handshake / CVM → Fallback langsung (tidak dicoba lagi,
     * ikut ldjx7). NeedsAuth dari kredensial langsung diteruskan.
     */
    fun connectNoise(
        getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
    ): NativeOutcome<MuseNoiseConnection> {
        var lastError = "Koneksi WebSocket Noise gagal"
        for (attempt in 0..1) {
            val creds = when (val r = getCreds(attempt > 0)) {
                is NativeOutcome.Ok -> r.data
                is NativeOutcome.NeedsAuth -> return r
                is NativeOutcome.FallbackWebView -> return r
                is NativeOutcome.NeedsApproval ->
                    return NativeOutcome.FallbackWebView("Kredensial gateway tidak terduga")
            }
            val requestId = UUID.randomUUID().toString()
            // URL mengandung auth_token — jangan pernah di-log.
            val wsUrl = NoiseWsUrl.buildNoiseWsUrl(
                creds.gatewayUrl, creds, requestId, useDefault = attempt > 0,
            )
            val socket = try {
                socketFactory.open(wsUrl, NoiseWsUrl.CONNECT_TIMEOUT_MS)
            } catch (e: IOException) {
                lastError = "Koneksi WebSocket Noise gagal (percobaan ${attempt + 1})"
                continue
            }
            // Handshake — kegagalan di sini terminal (ikut ldjx7).
            // Soket ditutup bila handshake gagal (koneksi yang
            // berhasil menjadi milik MuseNoiseConnection).
            val handshakeResult: NativeOutcome<MuseNoiseConnection> = try {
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
                            NativeOutcome.Ok(MuseNoiseConnection(socket, send, recv, clock))
                        }
                    }
                }
            } catch (e: IOException) {
                NativeOutcome.FallbackWebView("Handshake Noise gagal (jaringan)")
            } catch (e: NoiseException) {
                NativeOutcome.FallbackWebView("Handshake Noise gagal")
            }
            if (handshakeResult !is NativeOutcome.Ok) {
                try {
                    socket.close()
                } catch (e: Exception) {
                    // Diabaikan — penutupan best-effort.
                }
            }
            return handshakeResult
        }
        return NativeOutcome.FallbackWebView(lastError)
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

    companion object {
        private val CONFIDENTIAL_BYTES = "confidential".toByteArray(Charsets.UTF_8)
    }
}
