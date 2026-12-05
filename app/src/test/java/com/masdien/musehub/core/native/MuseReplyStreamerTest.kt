package com.masdien.musehub.core.native

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test M3 — streamer: deadline, settle, idle-extension,
 * approval, dan timeout. Hermetic: channel palsu + jam palsu.
 * Semua nilai dummy.
 */
class MuseReplyStreamerTest {

    private class FakeClock(var now: Long = 1_000_000L) : MuseClock {
        override fun nowMillis(): Long = now
    }

    /**
     * Channel palsu: event skrip + baris subscribe yang didorong
     * lewat pushSubBytes (pakai SubLineBuffer asli). Tiap
     * readNextEvent memajukan jam palsu sebesar [advancePerReadMs]
     * — meniru soket nyata yang memblokir waktu nyata.
     */
    private class FakeReplyChannel(
        private val clock: FakeClock,
        private val events: ArrayDeque<StreamEvent?>,
        private val advancePerReadMs: Long = 0L,
    ) : NoiseReplyChannel {
        private val lines = SubLineBuffer()
        var approvalToReturn: DirectApprovalRequest? = null
        var approvalCalls = 0

        override fun readNextEvent(timeoutMs: Long): StreamEvent? {
            clock.now += advancePerReadMs
            return events.removeFirstOrNull()
        }

        override fun pushSubBytes(bytes: ByteArray) {
            lines.push(bytes)
        }

        override fun pollQueuedLine(): String? = lines.poll()

        override fun fetchPendingApproval(ignoredIds: Set<String>): DirectApprovalRequest? {
            approvalCalls++
            return approvalToReturn
        }
    }

    private fun chunkEvent(jsonLine: String): StreamEvent.BodyChunk =
        StreamEvent.BodyChunk(1L, (jsonLine + "\n").toByteArray(Charsets.UTF_8), false)

    private fun textAppend(text: String) =
        chunkEvent("""{"event":"delta.text_append","payload":{"text":"$text"}}""")

    private fun messageDone() =
        chunkEvent("""{"event":"delta.message_done","payload":{}}""")

    private fun agentStatus(code: String) =
        chunkEvent("""{"event":"agent.status","payload":{"activity_code":"$code"}}""")

    private fun streamer(
        channel: FakeReplyChannel,
        clock: FakeClock,
    ) = MuseReplyStreamer(
        channel = channel,
        clock = clock,
        approvalLookup = { ids -> channel.fetchPendingApproval(ids) },
    )

    @Test
    fun stream_happyPath_textAppendThenIdle() {
        val clock = FakeClock()
        val channel = FakeReplyChannel(
            clock,
            ArrayDeque(listOf(textAppend("Halo "), textAppend("dunia"), messageDone(), agentStatus("idle"))),
        )
        val result = streamer(channel, clock).stream()
        assertTrue("expected Ok, got $result", result is NativeOutcome.Ok)
        assertEquals("Halo dunia", (result as NativeOutcome.Ok).data)
    }

    @Test
    fun stream_settleDeadline_finishesAfter2s() {
        val clock = FakeClock()
        // Setelah message_done, baca timeout memajukan jam 3 dtk → settle lewat.
        val channel = FakeReplyChannel(
            clock,
            ArrayDeque(listOf<StreamEvent?>(textAppend("t"), messageDone(), null)),
            advancePerReadMs = 3_000L,
        )
        val result = streamer(channel, clock).stream()
        assertTrue("expected Ok, got $result", result is NativeOutcome.Ok)
        assertEquals("t", (result as NativeOutcome.Ok).data)
    }

    @Test
    fun stream_emptyReplyUntilIdleDeadline_fallback() {
        val clock = FakeClock()
        // Tiap baca null memajukan jam 100 dtk → idle deadline (90 dtk) lewat.
        val channel = FakeReplyChannel(
            clock,
            ArrayDeque(listOf<StreamEvent?>(null, null)),
            advancePerReadMs = 100_000L,
        )
        val result = streamer(channel, clock).stream()
        assertTrue("expected FallbackWebView, got $result", result is NativeOutcome.FallbackWebView)
    }

    @Test
    fun stream_idleExtendedByEvents_beyond90s() {
        val clock = FakeClock()
        // Event tiap 50 dtk (4x = 200 dtk) — tanpa perpanjangan idle,
        // streamer sudah berhenti di 90 dtk. Hard deadline 240 dtk
        // membatasi perpanjangan terakhir.
        val events = ArrayDeque<StreamEvent?>(
            listOf(textAppend("a"), textAppend("b"), textAppend("c"), textAppend("d"), null),
        )
        val channel = FakeReplyChannel(clock, events, advancePerReadMs = 50_000L)
        val result = streamer(channel, clock).stream()
        assertTrue("expected Ok, got $result", result is NativeOutcome.Ok)
        assertEquals("abcd", (result as NativeOutcome.Ok).data)
    }

    @Test
    fun stream_approvalSignal_returnsNeedsApproval_notFinished() {
        val clock = FakeClock()
        val approval = DirectApprovalRequest(
            approvalId = "appr-1",
            summary = "Izin test",
            options = listOf(DirectApprovalOption("Izinkan sekali", "allow_once", false)),
        )
        val channel = FakeReplyChannel(
            clock,
            ArrayDeque(listOf(textAppend("sebagian"), agentStatus("waiting_approval"))),
        )
        channel.approvalToReturn = approval
        val result = streamer(channel, clock).stream()
        assertTrue("expected NeedsApproval, got $result", result is NativeOutcome.NeedsApproval)
        val na = result as NativeOutcome.NeedsApproval
        assertEquals("sebagian", na.partialText)
        assertEquals("appr-1", na.approval.approvalId)
    }

    @Test
    fun stream_partialTextKept_whenDeadlineHits() {
        val clock = FakeClock()
        // Teks masuk, lalu diam sampai idle deadline → Ok dengan teks parsial.
        val channel = FakeReplyChannel(
            clock,
            ArrayDeque(listOf<StreamEvent?>(textAppend("parsial"), null)),
            advancePerReadMs = 100_000L,
        )
        val result = streamer(channel, clock).stream()
        assertTrue("expected Ok, got $result", result is NativeOutcome.Ok)
        assertEquals("parsial", (result as NativeOutcome.Ok).data)
    }

    @Test
    fun stream_channelThrows_fallsBackWhenEmpty() {
        val clock = FakeClock()
        val channel = object : NoiseReplyChannel {
            override fun readNextEvent(timeoutMs: Long): StreamEvent? {
                throw IOException("fake putus")
            }

            override fun pushSubBytes(bytes: ByteArray) {}
            override fun pollQueuedLine(): String? = null
            override fun fetchPendingApproval(ignoredIds: Set<String>): DirectApprovalRequest? = null
        }
        val result = MuseReplyStreamer(channel, clock).stream()
        assertTrue("expected FallbackWebView, got $result", result is NativeOutcome.FallbackWebView)
    }

    @Test
    fun stream_responseBody_pushedToSubLines() {
        val clock = FakeClock()
        val channel = FakeReplyChannel(
            clock,
            ArrayDeque(
                listOf(
                    StreamEvent.Response(1L, 200L, "ignored-line\n".toByteArray(), true),
                    textAppend("ok"),
                    messageDone(),
                    agentStatus("idle"),
                ),
            ),
        )
        val result = streamer(channel, clock).stream()
        assertTrue("expected Ok, got $result", result is NativeOutcome.Ok)
        assertEquals("ok", (result as NativeOutcome.Ok).data)
    }
}
