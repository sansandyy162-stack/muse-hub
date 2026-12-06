package com.masdien.musehub.core.relay

import com.masdien.musehub.core.native.HttpRequest
import com.masdien.musehub.core.native.HttpResponse
import com.masdien.musehub.core.native.MuseAuthClient
import com.masdien.musehub.core.native.MuseClock
import com.masdien.musehub.core.native.MuseGatewayCreds
import com.masdien.musehub.core.native.MuseHttpClient
import com.masdien.musehub.core.native.NativeOutcome
import com.masdien.musehub.core.native.NoiseReplyClient
import com.masdien.musehub.core.native.StreamReplyResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.0.15 — retry giliran [NativeRelayMemberSender] saat
 * koneksi WS gagal (kasus live Elio, 6 Des 13:41 WIB: "Koneksi
 * WebSocket Noise gagal (percobaan 2)" di siaran paralel, padahal
 * Myong + Dhy berhasil). Murni JVM: HTTP + Noise dipalsukan, tanpa
 * jaringan / tanpa Context Android (context null — cookieReader
 * disuntik).
 */
class NativeRelayMemberSenderTest {

    /** Fake HTTP: selalu sukses untuk semua langkah gateway. */
    private class FakeHttp : MuseHttpClient {
        override fun post(request: HttpRequest): HttpResponse = when {
            request.url.endsWith("/api/hatch/vm/wake") -> HttpResponse(200, "{}")
            request.url.endsWith("/api/hatch/lease-vm") ->
                HttpResponse(
                    200,
                    """{"status":"assigned","gatewayUrl":"https://gw1.metaaivm.com","vmId":"vm-123","vmName":"vm-name-1"}""",
                )
            request.url.endsWith("/api/hatch/token") ->
                HttpResponse(200, """{"token":"dummy-auth-token","notaryToken":"dummy-notary"}""")
            request.url.endsWith("/api/hatch/noise-notary-token") ->
                HttpResponse(200, """{"notaryToken":"dummy-notary"}""")
            else -> throw java.io.IOException("fake: no stub for ${request.url}")
        }
    }

    /** Fake klien Noise: antrean hasil sendAndStreamReplyDetailed. */
    private class FakeNoise(
        private val scripted: ArrayDeque<StreamReplyResult>,
    ) : NoiseReplyClient {
        var calls = 0
            private set

        override fun sendAndStreamReplyDetailed(
            getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
            prompt: String,
            onProgress: ((String) -> Unit)?,
        ): StreamReplyResult {
            calls++
            // Kredensial tetap diambil (seperti produksi) supaya retry
            // dengan forceRefresh ikut teruji jalurnya.
            getCreds(false)
            return scripted.removeFirstOrNull()
                ?: error("fake noise: script habis")
        }

        override fun resolveApprovalAndResumeDetailed(
            getCreds: (forceRefresh: Boolean) -> NativeOutcome<MuseGatewayCreds>,
            approvalId: String,
            decision: String,
            expectedMessageRevision: Long?,
            allowAlwaysScope: String?,
            onProgress: ((String) -> Unit)?,
        ): StreamReplyResult = error("fake noise: resume tidak dipakai di test ini")
    }

    private fun wsFailResult(message: String) = StreamReplyResult(
        outcome = NativeOutcome.FallbackWebView(message),
        attemptIndex = -1,
        usedDefaultUrl = false,
        gatewayHost = null,
        skippedDecodeCount = 0,
        finishNote = null,
    )

    private fun okResult(text: String) = StreamReplyResult(
        outcome = NativeOutcome.Ok(text),
        attemptIndex = 0,
        usedDefaultUrl = true,
        gatewayHost = null,
        skippedDecodeCount = 0,
        finishNote = "message_done",
    )

    private fun makeSender(noise: FakeNoise): NativeRelayMemberSender {
        val auth = MuseAuthClient(FakeHttp(), object : MuseClock {
            override fun nowMillis(): Long = 1_000_000L
        })
        return NativeRelayMemberSender(
            context = null,
            authClient = auth,
            noiseClient = noise,
            cookieReader = { "session=dummy-cookie" },
            retryDelayMs = 0,
            sleeper = {},
        )
    }

    @Test
    fun `retry sekali saat koneksi WS gagal lalu berhasil`() {
        val noise = FakeNoise(
            ArrayDeque(
                listOf(
                    wsFailResult(
                        "Koneksi WebSocket Noise gagal " +
                            "(2 percobaan: SocketTimeoutException)",
                    ),
                    okResult("balasan Elio"),
                ),
            ),
        )
        val sender = makeSender(noise)

        val result = sender.sendTurn("acc_myon", "halo Elio")

        assertTrue(result is RelayTurnResult.Replied)
        assertEquals("balasan Elio", (result as RelayTurnResult.Replied).text)
        assertEquals(2, noise.calls)
    }

    @Test
    fun `gagal WS dua kali berturut-turut jadi Failed tanpa retry ketiga`() {
        val noise = FakeNoise(
            ArrayDeque(
                listOf(
                    wsFailResult("Koneksi WebSocket Noise gagal (2 percobaan: IOException)"),
                    wsFailResult("Koneksi WebSocket Noise gagal (2 percobaan: IOException)"),
                ),
            ),
        )
        val sender = makeSender(noise)

        val result = sender.sendTurn("acc_myon", "halo Elio")

        assertTrue(result is RelayTurnResult.Failed)
        assertTrue((result as RelayTurnResult.Failed).reason.contains("Koneksi WebSocket Noise gagal"))
        assertEquals(2, noise.calls)
    }

    @Test
    fun `NeedsAuth tidak di-retry`() {
        val noise = FakeNoise(
            ArrayDeque(
                listOf(
                    StreamReplyResult(
                        outcome = NativeOutcome.NeedsAuth("Sesi Muse kedaluwarsa"),
                        attemptIndex = -1,
                        usedDefaultUrl = false,
                        gatewayHost = null,
                        skippedDecodeCount = 0,
                        finishNote = null,
                    ),
                ),
            ),
        )
        val sender = makeSender(noise)

        val result = sender.sendTurn("acc_myon", "halo Elio")

        assertTrue(result is RelayTurnResult.Failed)
        assertTrue((result as RelayTurnResult.Failed).reason.contains("kedaluwarsa"))
        assertEquals(1, noise.calls)
    }

    @Test
    fun `isWsConnectFailure hanya benar untuk pesan gagal koneksi WS`() {
        assertTrue(
            NativeRelayMemberSender.isWsConnectFailure(
                "Koneksi WebSocket Noise gagal (2 percobaan: SocketTimeoutException)",
            ),
        )
        assertFalse(NativeRelayMemberSender.isWsConnectFailure("chat.subscribe gagal dikirim"))
        assertFalse(NativeRelayMemberSender.isWsConnectFailure("Sesi Muse kedaluwarsa"))
        assertFalse(NativeRelayMemberSender.isWsConnectFailure(""))
    }
}
