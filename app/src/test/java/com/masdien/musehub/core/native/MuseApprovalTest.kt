package com.masdien.musehub.core.native

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test M3 — approval: pemetaan opsi, pembangunan request
 * dari JSON, normalisasi keputusan, body decide, dan parsing
 * array `GET /approvals`. Hermetic, semua nilai dummy.
 */
class MuseApprovalTest {

    private fun approval(
        summary: String = "Test approval",
    ) = DirectApprovalRequest(
        approvalId = "appr-1",
        summary = summary,
        options = listOf(
            DirectApprovalOption("Izinkan sekali", "allow_once", false),
            DirectApprovalOption("Tolak", "deny", true),
        ),
    )

    @Test
    fun mapDecisionOption_knownValues() {
        assertEquals(DirectApprovalOption("Izinkan", "allow", false), MuseApproval.mapDecisionOption("allow"))
        assertEquals(
            DirectApprovalOption("Izinkan sekali", "allow_once", false),
            MuseApproval.mapDecisionOption("allow_once"),
        )
        assertEquals(
            DirectApprovalOption("Selalu izinkan", "allow_always", false),
            MuseApproval.mapDecisionOption("allow_always_scoped"),
        )
        assertEquals(DirectApprovalOption("Tolak", "deny", true), MuseApproval.mapDecisionOption("deny"))
        assertEquals(
            DirectApprovalOption("Selalu tolak", "deny_always", true),
            MuseApproval.mapDecisionOption("deny_always"),
        )
    }

    @Test
    fun mapDecisionOption_unknown_passthrough() {
        val opt = MuseApproval.mapDecisionOption("  custom_kind ")
        assertEquals("custom_kind", opt.decision)
        assertEquals("custom_kind", opt.label)
        assertFalse(opt.destructive)
        assertTrue(MuseApproval.mapDecisionOption("deny_custom").destructive)
    }

    @Test
    fun normalizeDecision() {
        assertEquals("allow_once", MuseApproval.normalizeDecision("allow"))
        assertEquals("allow_once", MuseApproval.normalizeDecision("  ALLOW "))
        assertEquals("allow_always", MuseApproval.normalizeDecision("allow_always_scoped"))
        assertEquals("deny", MuseApproval.normalizeDecision("deny"))
        assertEquals("deny_always", MuseApproval.normalizeDecision("deny_always"))
    }

    @Test
    fun isValidApprovalId() {
        assertTrue(MuseApproval.isValidApprovalId("appr-123_abc"))
        assertFalse(MuseApproval.isValidApprovalId(""))
        assertFalse(MuseApproval.isValidApprovalId("   "))
        assertFalse(MuseApproval.isValidApprovalId("a/b"))
        assertFalse(MuseApproval.isValidApprovalId("a?b"))
        assertFalse(MuseApproval.isValidApprovalId("a#b"))
        assertFalse(MuseApproval.isValidApprovalId("a\\b"))
        assertFalse(MuseApproval.isValidApprovalId("../x"))
    }

    @Test
    fun buildRequest_titleAndDescription() {
        val item = JSONObject(
            """{"display":{"title":"Akses file","summary":"Baca /tmp/x"},"approval_type":"file_read",
               |"decision_options":["allow_once","deny"]}""".trimMargin(),
        )
        val req = MuseApproval.buildRequest(item, "appr-9")
        assertEquals("appr-9", req.approvalId)
        assertEquals("muse", req.provider)
        assertEquals("Akses file: Baca /tmp/x", req.summary)
        assertEquals("file_read", req.displayHint)
        assertEquals(2, req.options.size)
        assertEquals("allow_once", req.options[0].decision)
        assertEquals("destination_domain", req.allowAlwaysScope)
    }

    @Test
    fun buildRequest_noOptions_defaultsToAllowOnceAndDeny() {
        val req = MuseApproval.buildRequest(JSONObject("""{"title":"Izin?"}"""), "appr-2")
        assertEquals("Izin?", req.summary)
        assertEquals(2, req.options.size)
        assertEquals("allow_once", req.options[0].decision)
        assertEquals("deny", req.options[1].decision)
    }

    @Test
    fun buildRequest_objectOptionsAndScope() {
        val item = JSONObject(
            """{"decision_options":[{"kind":"allow_always","label":{"scope":"entity"}},
               |{"kind":"deny"}],
               |"connector_slug":"drive","message_revision":12}""".trimMargin(),
        )
        val req = MuseApproval.buildRequest(item, "appr-3")
        assertEquals("entity", req.allowAlwaysScope)
        assertEquals(12L, req.messageRevision)
        assertEquals("allow_always", req.options[0].decision)
    }

    @Test
    fun buildRequest_emptyItem_fallbackSummary() {
        val req = MuseApproval.buildRequest(JSONObject("{}"), "appr-4")
        assertEquals("Muse meminta konfirmasi izin", req.summary)
        assertEquals(2, req.options.size)
    }

    @Test
    fun buildDecideBody_allowOnce_minimal() {
        val body = JSONObject(MuseApproval.buildDecideBody("appr-1", "allow_once"))
        assertEquals("appr-1", body.getString("approval_id"))
        assertEquals("allow_once", body.getString("decision"))
        assertEquals("ui", body.getString("notification_channel"))
        assertFalse(body.has("always_scope"))
        assertFalse(body.has("expected_message_revision"))
    }

    @Test
    fun buildDecideBody_allowAlways_addsScopes() {
        val body = JSONObject(MuseApproval.buildDecideBody("appr-1", "allow_always"))
        assertEquals("destination_domain", body.getString("always_scope"))
        assertEquals("destination_domain", body.getString("allow_always_scope"))
        val body2 = JSONObject(
            MuseApproval.buildDecideBody("appr-1", "deny_always", 42L, "entity"),
        )
        assertEquals("entity", body2.getString("always_scope"))
        assertFalse(body2.has("allow_always_scope"))
        assertEquals(42L, body2.getLong("expected_message_revision"))
    }

    @Test
    fun findPendingApprovalItems_shapes() {
        val pending = findPendingApprovalItems(
            """{"pending_approvals":[{"approval_id":"a1","status":"pending"}]}""",
        )
        assertEquals(1, pending.size)
        assertEquals("a1", pending[0].getString("approval_id"))

        val nested = findPendingApprovalItems(
            """{"data":{"approvals":[{"approval_id":"a2","status":"pending"}]}}""",
        )
        assertEquals(1, nested.size)
        assertEquals("a2", nested[0].getString("approval_id"))

        val topArray = findPendingApprovalItems(
            """[{"approval_id":"a3","status":"pending"}]""",
        )
        assertEquals(1, topArray.size)

        assertTrue(findPendingApprovalItems("""{"pending_approvals":[]}""").isEmpty())
        assertTrue(findPendingApprovalItems("bukan json").isEmpty())
        assertTrue(findPendingApprovalItems("{}").isEmpty())
    }

    @Test
    fun approvalOutcome_carriesPartialText() {
        val outcome: NativeOutcome<String> =
            NativeOutcome.NeedsApproval("teks sejauh ini", approval())
        assertTrue(outcome is NativeOutcome.NeedsApproval)
        val na = outcome as NativeOutcome.NeedsApproval
        assertEquals("teks sejauh ini", na.partialText)
        assertEquals("appr-1", na.approval.approvalId)
    }
}
