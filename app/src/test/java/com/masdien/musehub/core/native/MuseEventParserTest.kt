package com.masdien.musehub.core.native

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test M3 — parser event streaming (teks saja).
 * Hermetic: jam palsu + lookup approval stub. Semua nilai dummy.
 */
class MuseEventParserTest {

    private class FakeClock(var now: Long = 1_000_000L) : MuseClock {
        override fun nowMillis(): Long = now
    }

    private val approval = DirectApprovalRequest(
        approvalId = "appr-1",
        summary = "Izin test",
        options = listOf(DirectApprovalOption("Izinkan sekali", "allow_once", false)),
    )

    private fun parser(
        clock: FakeClock = FakeClock(),
        lookup: (Set<String>) -> DirectApprovalRequest? = { null },
        ignored: Set<String> = emptySet(),
    ) = MuseEventParser(clock, ignored, lookup)

    private fun line(event: String, payload: String): String =
        """{"event":"$event","payload":$payload}"""

    @Test
    fun textAppend_accumulatesPreservingSpaces() {
        val p = parser()
        assertNull(p.processLine(line("delta.message_start", "{}")))
        assertNull(p.processLine(line("delta.text_append", """{"text":"Halo "}""")))
        assertNull(p.processLine(line("delta.text_append", """{"text":"dunia"}""")))
        assertEquals("Halo dunia", p.reply)
        assertTrue(p.curMsgHasText)
    }

    @Test
    fun invalidLine_ignored() {
        val p = parser()
        assertNull(p.processLine("bukan json"))
        assertNull(p.processLine(""))
        assertNull(p.processLine("""{"foo":1}"""))
        assertEquals("", p.reply)
    }

    @Test
    fun messageDone_transcriptFallback_whenStreamingEmpty() {
        val p = parser()
        p.processLine(line("delta.message_start", "{}"))
        p.processLine(
            line(
                "delta.message_done",
                """{"transcript":{"messages":[
                  |{"role":"user","content":[{"type":"text","text":"hai"}]},
                  |{"role":"assistant","content":[{"type":"text","text":"Jawaban lengkap"}]}
                  |]}}""".trimMargin(),
            ),
        )
        assertEquals("Jawaban lengkap", p.reply)
        assertTrue(p.sawMessageDone)
        assertNotNull(p.settleDeadlineMs)
        assertEquals(1_000_000L + 2_000L, p.settleDeadlineMs)
    }

    @Test
    fun messageDone_transcriptIgnored_whenStreamingHasText() {
        val p = parser()
        p.processLine(line("delta.message_start", "{}"))
        p.processLine(line("delta.text_append", """{"text":"Streaming"}"""))
        p.processLine(
            line(
                "delta.message_done",
                """{"transcript":{"messages":[
                  |{"role":"assistant","content":[{"type":"text","text":"Streaming"}]}
                  |]}}""".trimMargin(),
            ),
        )
        // Teks transcript SAMA dengan streaming → tidak digandakan.
        assertEquals("Streaming", p.reply)
    }

    @Test
    fun messageDone_pendingWork_noSettle() {
        val p = parser()
        p.processLine(line("delta.text_append", """{"text":"x"}"""))
        p.processLine(line("delta.message_done", """{"stop_reason":"tool_use"}"""))
        assertTrue(p.sawMessageDone)
        assertNull(p.settleDeadlineMs)
    }

    @Test
    fun agentStatus_idleWithoutMessageDone_notFinished() {
        val p = parser()
        p.processLine(line("delta.text_append", """{"text":"x"}"""))
        assertNull(p.processLine(line("agent.status", """{"activity_code":"idle"}""")))
        assertEquals("idle", p.lastActivityCode)
    }

    @Test
    fun agentStatus_idleAfterMessageDone_finished() {
        val p = parser()
        p.processLine(line("delta.text_append", """{"text":"Selesai"}"""))
        p.processLine(line("delta.message_done", "{}"))
        val d = p.processLine(line("agent.status", """{"activity_code":"idle"}"""))
        assertTrue(d is MuseEventDecision.Finished)
        assertEquals("Selesai", (d as MuseEventDecision.Finished).text)
    }

    @Test
    fun agentStatus_readyAndDone_alsoFinish() {
        for (code in listOf("ready", "done", "completed")) {
            val p = parser()
            p.processLine(line("delta.text_append", """{"text":"t"}"""))
            p.processLine(line("delta.message_done", "{}"))
            val d = p.processLine(line("agent.status", """{"activity_code":"$code"}"""))
            assertTrue("code=$code", d is MuseEventDecision.Finished)
        }
    }

    @Test
    fun agentStatus_nonIdle_clearsSettle() {
        val p = parser()
        p.processLine(line("delta.text_append", """{"text":"t"}"""))
        p.processLine(line("delta.message_done", "{}"))
        assertNotNull(p.settleDeadlineMs)
        assertNull(p.processLine(line("agent.status", """{"activity_code":"thinking"}""")))
        assertNull(p.settleDeadlineMs)
    }

    @Test
    fun agentStatus_approvalSignal_returnsNeedsApproval() {
        val p = parser(lookup = { approval })
        p.processLine(line("delta.text_append", """{"text":"sebagian "}"""))
        val d = p.processLine(line("agent.status", """{"activity_code":"waiting_approval"}"""))
        assertTrue(d is MuseEventDecision.NeedsApproval)
        val na = d as MuseEventDecision.NeedsApproval
        assertEquals("sebagian ", na.partialText)
        assertEquals("appr-1", na.approval.approvalId)
    }

    @Test
    fun agentStatus_approvalSignal_noPendingApproval_continues() {
        val p = parser(lookup = { null })
        p.processLine(line("delta.text_append", """{"text":"t"}"""))
        p.processLine(line("delta.message_done", "{}"))
        // waiting_approval bukan idle → tidak selesai, tidak crash.
        assertNull(p.processLine(line("agent.status", """{"activity_code":"waiting_approval"}""")))
    }

    @Test
    fun messageDone_approvalLookupHit_returnsNeedsApproval() {
        val p = parser(lookup = { approval })
        p.processLine(line("delta.text_append", """{"text":"t"}"""))
        val d = p.processLine(line("delta.message_done", "{}"))
        assertTrue(d is MuseEventDecision.NeedsApproval)
    }

    @Test
    fun otherEvent_payloadApprovalId_buildsRequest() {
        val p = parser()
        p.processLine(line("delta.text_append", """{"text":"t"}"""))
        val d = p.processLine(
            line(
                "delta.permission_request",
                """{"approval_id":"appr-77","title":"Buka file","status":"pending"}""",
            ),
        )
        assertTrue(d is MuseEventDecision.NeedsApproval)
        val na = d as MuseEventDecision.NeedsApproval
        assertEquals("appr-77", na.approval.approvalId)
        assertEquals("Buka file", na.approval.summary)
    }

    @Test
    fun otherEvent_terminalApprovalEvent_ignored() {
        val p = parser()
        val d = p.processLine(
            line("delta.approval_resolved", """{"approval_id":"appr-77","status":"approved"}"""),
        )
        assertNull(d)
    }

    @Test
    fun otherEvent_toolEvent_clearsSettle() {
        val p = parser()
        p.processLine(line("delta.text_append", """{"text":"t"}"""))
        p.processLine(line("delta.message_done", "{}"))
        assertNotNull(p.settleDeadlineMs)
        assertNull(p.processLine(line("tool.start", "{}")))
        assertNull(p.settleDeadlineMs)
    }

    @Test
    fun messageStart_resetsState() {
        val p = parser()
        p.processLine(line("delta.text_append", """{"text":"a"}"""))
        p.processLine(line("delta.message_done", "{}"))
        assertNotNull(p.settleDeadlineMs)
        assertNull(p.processLine(line("delta.message_start", "{}")))
        assertNull(p.settleDeadlineMs)
        assertFalse(p.curMsgHasText)
    }

    @Test
    fun hasPendingWork_cases() {
        assertTrue(museMessageDoneHasPendingWork(JSONObject("""{"status":"in_progress"}""")))
        assertTrue(
            museMessageDoneHasPendingWork(
                JSONObject("""{"transcript":{"messages":[{"role":"assistant","content":[{"type":"tool_use"}]}]}}"""),
            ),
        )
        assertFalse(museMessageDoneHasPendingWork(JSONObject("""{"status":"done"}""")))
        assertFalse(museMessageDoneHasPendingWork(JSONObject("{}")))
    }

    @Test
    fun isIdleAndApprovalActivity() {
        assertTrue(museIsIdleActivity("idle"))
        assertTrue(museIsIdleActivity(""))
        assertTrue(museIsIdleActivity("done"))
        assertFalse(museIsIdleActivity("thinking"))
        assertTrue(museIsApprovalActivity("waiting_approval"))
        assertTrue(museIsApprovalActivity("needs_consent"))
        assertFalse(museIsApprovalActivity("idle"))
    }
}
