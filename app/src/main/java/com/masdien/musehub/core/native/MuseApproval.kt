package com.masdien.musehub.core.native

import org.json.JSONArray
import org.json.JSONObject

/**
 * Permintaan izin (approval) Muse (M3) — port `DirectApprovalRequest`
 * / `DirectApprovalOption` (`storage.rs`) + `build_muse_approval_request()`
 * / `map_muse_decision_option()` ldjx7 (`protocol_muse.rs` ~baris
 * 1195–1300), plus body decide dari `resolve_approval_and_resume()`
 * (~baris 2214–2250).
 *
 * Keputusan user TIDAK PERNAH diputuskan otomatis oleh kode ini:
 * `NeedsApproval` hanya membawa permintaan ke UI; keputusan
 * diteruskan apa adanya lewat `decideApproval()`.
 */
data class DirectApprovalOption(
    val label: String,
    /** Nilai kawat: allow_once / allow_always / deny / deny_always / ... */
    val decision: String,
    val destructive: Boolean,
)

data class DirectApprovalRequest(
    val provider: String = "muse",
    val approvalId: String,
    val conversationId: String? = null,
    val dispatchId: String? = null,
    val displayHint: String? = null,
    val messageRevision: Long? = null,
    val allowAlwaysScope: String? = null,
    val summary: String,
    val options: List<DirectApprovalOption>,
)

object MuseApproval {

    /** Keputusan yang dikenal di kawat (task M3). */
    const val DECISION_ALLOW_ONCE = "allow_once"
    const val DECISION_ALLOW_ALWAYS = "allow_always"
    const val DECISION_DENY = "deny"
    const val DECISION_DENY_ALWAYS = "deny_always"

    /**
     * Petakan satu opsi keputusan mentah ke label UI + nilai kawat.
     * Label diterjemahkan ke Bahasa Indonesia (ldjx7 memakai Mandarin).
     * `"allow"` dipertahankan apa adanya di sini; normalisasi ke
     * `allow_once` terjadi di [normalizeDecision] saat decide.
     */
    fun mapDecisionOption(raw: String): DirectApprovalOption {
        val clean = raw.trim().lowercase()
        return when (clean) {
            "allow" -> DirectApprovalOption("Izinkan", "allow", false)
            "allow_once" -> DirectApprovalOption("Izinkan sekali", "allow_once", false)
            "allow_session" -> DirectApprovalOption("Izinkan untuk tugas ini", "allow_session", false)
            "allow_always", "allow_always_scoped" ->
                DirectApprovalOption("Selalu izinkan", "allow_always", false)
            "deny" -> DirectApprovalOption("Tolak", "deny", true)
            "deny_always" -> DirectApprovalOption("Selalu tolak", "deny_always", true)
            else -> DirectApprovalOption(raw.trim(), clean, clean.contains("deny"))
        }
    }

    /**
     * Normalisasi keputusan sebelum decide (ikut ldjx7):
     * `"allow"` → `allow_once`, `"allow_always_scoped"` →
     * `allow_always`; selain itu lowercase apa adanya.
     */
    fun normalizeDecision(raw: String): String {
        return when (val clean = raw.trim().lowercase()) {
            "allow" -> DECISION_ALLOW_ONCE
            "allow_always_scoped" -> DECISION_ALLOW_ALWAYS
            else -> clean
        }
    }

    /** ID approval valid: tidak kosong, tanpa karakter pembentuk path/query. */
    fun isValidApprovalId(id: String): Boolean {
        val clean = id.trim()
        if (clean.isEmpty()) return false
        if (clean.contains('/') || clean.contains('?') || clean.contains('#') ||
            clean.contains('\\') || clean.contains("..")
        ) return false
        return true
    }

    /**
     * Bangun [DirectApprovalRequest] dari satu item JSON approval
     * (dari `GET /approvals` atau dari payload event yang membawa
     * `approval_id`). Toleran: field hilang → default, bukan crash.
     */
    fun buildRequest(item: JSONObject, approvalId: String): DirectApprovalRequest {
        val display = item.optJSONObject("display")
        val title = firstNonBlank(
            display?.optNonBlank("title"),
            display?.optNonBlank("heading"),
            display?.optNonBlank("label"),
            item.optNonBlank("title"),
        )
        val desc = firstNonBlank(
            display?.optNonBlank("summary"),
            display?.optNonBlank("description"),
            display?.optNonBlank("subtitle"),
            item.optNonBlank("summary"),
            item.optNonBlank("description"),
            item.optNonBlank("command"),
            item.optNonBlank("destination"),
            item.optNonBlank("connector_slug"),
        )
        val summary = when {
            title != null && desc != null && title != desc -> "$title: $desc"
            title != null -> title
            desc != null -> desc
            else -> "Muse meminta konfirmasi izin"
        }

        var resolvedScope: String? = null
        val options = ArrayList<DirectApprovalOption>()
        val rawOpts = item.optJSONArray("decision_options")
            ?: item.optJSONObject("server_presentation")?.optJSONArray("decision_options")
        if (rawOpts != null) {
            for (i in 0 until rawOpts.length()) {
                val opt = rawOpts.opt(i)
                if (resolvedScope == null && opt is JSONObject) {
                    resolvedScope = opt.optJSONObject("label")
                        ?.optNonBlank("scope")
                }
                val kind = when (opt) {
                    is String -> opt.trim().takeIf { it.isNotEmpty() }
                    is JSONObject -> opt.optNonBlank("kind")
                    else -> null
                }
                if (kind != null) options.add(mapDecisionOption(kind))
            }
        }
        if (options.isEmpty()) {
            options.add(mapDecisionOption("allow_once"))
            options.add(mapDecisionOption("deny"))
        }

        val allowAlwaysScope = resolvedScope
            ?: item.optNonBlank("always_scope")
            ?: item.optNonBlank("allow_always_scope")
            ?: run {
                val spaceGrant = item.optBoolean("space_reader_grant_eligible", false)
                val hasConnector = item.optNonBlank("connector_slug") != null
                if (spaceGrant || hasConnector) "entity" else "destination_domain"
            }

        val messageRevision = item.optLongOrNull("message_revision")
            ?: item.optLongOrNull("expected_message_revision")

        return DirectApprovalRequest(
            provider = "muse",
            approvalId = approvalId,
            displayHint = item.optNonBlank("approval_type"),
            messageRevision = messageRevision,
            allowAlwaysScope = allowAlwaysScope,
            summary = summary,
            options = options,
        )
    }

    /**
     * Body `POST /approvals/{id}/decide` (layanan Sentinel):
     * `approval_id`, `decision`, `notification_channel: "ui"`;
     * bila decision `allow_always`/`deny_always` tambah
     * `always_scope` (default `destination_domain`) dan — hanya
     * untuk `allow_always` — `allow_always_scope`; bila ada
     * `expectedMessageRevision` tambah field itu.
     */
    fun buildDecideBody(
        approvalId: String,
        decision: String,
        expectedMessageRevision: Long? = null,
        allowAlwaysScope: String? = null,
    ): String {
        val json = JSONObject()
        json.put("approval_id", approvalId)
        json.put("decision", decision)
        json.put("notification_channel", "ui")
        if (decision == DECISION_ALLOW_ALWAYS || decision == DECISION_DENY_ALWAYS) {
            val scope = allowAlwaysScope?.trim().takeIf { !it.isNullOrEmpty() }
                ?: "destination_domain"
            json.put("always_scope", scope)
            if (decision == DECISION_ALLOW_ALWAYS) {
                json.put("allow_always_scope", scope)
            }
        }
        if (expectedMessageRevision != null) {
            json.put("expected_message_revision", expectedMessageRevision)
        }
        return json.toString()
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }

    private fun JSONObject.optNonBlank(name: String): String? {
        if (!has(name)) return null
        val v = optString(name, "").trim()
        return v.takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.optLongOrNull(name: String): Long? {
        if (!has(name)) return null
        return try {
            optLong(name)
        } catch (e: Exception) {
            null
        }
    }
}

/** Ambil array approval dari body `GET /approvals` (berbagai bentuk ldjx7). */
internal fun findPendingApprovalItems(bodyText: String): List<JSONObject> {
    val arr: JSONArray? = try {
        JSONObject(bodyText).let { obj ->
            obj.optJSONArray("pending_approvals")
                ?: obj.optJSONArray("pending")
                ?: obj.optJSONArray("approvals")
                ?: obj.optJSONArray("items")
                ?: obj.optJSONObject("data")?.let { data ->
                    data.optJSONArray("pending_approvals")
                        ?: data.optJSONArray("pending")
                        ?: data.optJSONArray("approvals")
                }
        }
    } catch (e: Exception) {
        try {
            JSONArray(bodyText)
        } catch (e2: Exception) {
            null
        }
    }
    if (arr == null) return emptyList()
    val out = ArrayList<JSONObject>()
    for (i in 0 until arr.length()) {
        (arr.opt(i) as? JSONObject)?.let { out.add(it) }
    }
    return out
}
