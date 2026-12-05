package com.masdien.musehub.core.native

import org.json.JSONObject

/**
 * Parser event streaming Muse (M3) — port `process_muse_event_line()`
 * ldjx7 (`protocol_muse.rs` ~baris 1636–1930), versi TEKS SAJA.
 *
 * Byte dari stream subscribe dikumpulkan menjadi baris JSON
 * `{event, payload}` (oleh [SubLineBuffer]); tiap baris masuk ke
 * [processLine]. Hasilnya: null (lanjut), [MuseEventDecision.Finished]
 * (balasan lengkap), atau [MuseEventDecision.NeedsApproval] (server
 * minta izin — JANGAN auto-decide).
 *
 * Event yang ditangani:
 * - `delta.message_start` — reset state pesan.
 * - `delta.text_append` — `payload.text` ditambah ke balasan.
 * - `delta.message_done` — fallback teks dari
 *   `payload.transcript.messages[]` (role assistant) bila teks
 *   streaming kosong; set `settleDeadlineMs` +2 dtk bila tidak ada
 *   kerja tertunda.
 * - `agent.status` — `activity_code` idle/ready/done/... = selesai
 *   bila sudah ada message_done + teks; mengandung approv/
 *   permission/consent/confirm = cek approval.
 * - event lain: `tool.*` mereset settle; event bernama
 *   permission/approval/confirm/consent/authorize/egress atau
 *   payload membawa `approval_id` → cek approval.
 *
 * Yang SENGAJA tidak ada di M3 (teks saja, ikut brief): unduh media
 * balasan (`fetch_media_as_data_url`), lampiran link markdown dari
 * transcript, dan upload lampiran. Bila transcript mengandung
 * part media/link, hanya part `text` yang dipakai.
 */

/** Keputusan parser atas satu baris event. */
sealed class MuseEventDecision {
    /** Balasan lengkap. */
    data class Finished(val text: String) : MuseEventDecision()

    /** Server minta izin; [partialText] = balasan sejauh ini. */
    data class NeedsApproval(
        val partialText: String,
        val approval: DirectApprovalRequest,
    ) : MuseEventDecision()
}

/** `activity_code` yang berarti agen sudah diam (ikut ldjx7). */
internal fun museIsIdleActivity(code: String): Boolean = when (code) {
    "", "idle", "ready", "done", "completed", "finished", "stopped", "error", "failed" -> true
    else -> false
}

/** `activity_code` yang menandakan ada permintaan izin. */
internal fun museIsApprovalActivity(code: String): Boolean {
    val low = code.lowercase()
    return low.contains("approv") || low.contains("permission") ||
        low.contains("consent") || low.contains("confirm")
}

/**
 * Apakah `message_done` masih punya kerja tertunda (ikut ldjx7
 * `muse_message_done_has_pending_work`): stop_reason tool_use /
 * tool_calls / requires_action / approval, status waiting_approval
 * / pending_approval / in_progress / running, `actions` tidak
 * kosong, atau part terakhir assistant bertipe tool_use /
 * tool_call / approval / permission / egress_approval.
 */
internal fun museMessageDoneHasPendingWork(payload: JSONObject): Boolean {
    val stopReason = (payload.optNonBlankString("stop_reason")
        ?: payload.optNonBlankString("finish_reason"))
        ?.trim()?.lowercase().orEmpty()
    if (stopReason in setOf("tool_use", "tool_calls", "requires_action", "approval")) return true
    val status = payload.optNonBlankString("status")?.trim()?.lowercase().orEmpty()
    if (status in setOf("waiting_approval", "pending_approval", "in_progress", "running")) return true
    if ((payload.optJSONArray("actions")?.length() ?: 0) > 0) return true
    val messages = payload.optJSONObject("transcript")?.optJSONArray("messages")
    if (messages != null) {
        for (i in messages.length() - 1 downTo 0) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optNonBlankString("role") != "assistant") continue
            val parts = m.optJSONArray("content")
            if (parts != null) {
                for (j in 0 until parts.length()) {
                    val p = parts.optJSONObject(j) ?: continue
                    val type = p.optNonBlankString("type")?.trim()?.lowercase().orEmpty()
                    if (type in setOf("tool_use", "tool_call", "approval", "permission", "egress_approval")) {
                        return true
                    }
                }
            }
            break
        }
    }
    return false
}

/**
 * Teks dari pesan assistant TERAKHIR di transcript (iterasi mundur).
 * Hanya part `text`; hanya dipakai bila teks streaming kosong
 * ([includeText] = !curMsgHasText).
 */
internal fun extractAssistantTranscriptText(payload: JSONObject, includeText: Boolean): String {
    if (!includeText) return ""
    val out = StringBuilder()
    val messages = payload.optJSONObject("transcript")?.optJSONArray("messages")
        ?: return ""
    for (i in messages.length() - 1 downTo 0) {
        val m = messages.optJSONObject(i) ?: continue
        if (m.optNonBlankString("role") != "assistant") continue
        val parts = m.optJSONArray("content") ?: break
        for (j in 0 until parts.length()) {
            val p = parts.optJSONObject(j) ?: continue
            // Teks transcript dipakai mentah (tanpa trim).
            if (p.has("text")) out.append(p.optString("text", ""))
        }
        break
    }
    return out.toString()
}

internal fun JSONObject.optNonBlankString(name: String): String? {
    if (!has(name)) return null
    val v = optString(name, "").trim()
    return v.takeIf { it.isNotEmpty() }
}

/**
 * State machine streaming. [approvalLookup] dipanggil setiap kali
 * ada sinyal approval (dan oleh streamer saat settle/probe);
 * kembalikan approval pending atau null. [ignoredApprovalIds]
 * adalah id yang sudah di-decide (dipakai jalur resume).
 */
class MuseEventParser(
    private val clock: MuseClock,
    private val ignoredApprovalIds: Set<String> = emptySet(),
    private val approvalLookup: (Set<String>) -> DirectApprovalRequest? = { null },
    private val onProgress: ((String) -> Unit)? = null,
) {
    companion object {
        /** Settle setelah message_done (ldjx7: 2 detik). */
        const val SETTLE_MS = 2_000L
    }

    private val replyText = StringBuilder()

    /** Balasan yang terkumpul sejauh ini. */
    val reply: String get() = replyText.toString()

    var curMsgHasText: Boolean = false
        private set
    var needParagraphSep: Boolean = false
        private set
    var sawMessageDone: Boolean = false
        private set
    var lastActivityCode: String = ""
        private set

    /** Batas settle (jam [clock]); null = tidak ada settle aktif. */
    var settleDeadlineMs: Long? = null
        private set

    /** Waktu (jam [clock]) teks terakhir diterima; awal = saat parser dibuat. */
    var lastTextAtMs: Long = clock.nowMillis()
        private set

    private var lastEmitAtMs: Long = clock.nowMillis()
    private var lastEmitLen: Int = 0

    fun clearSettle() {
        settleDeadlineMs = null
    }

    /**
     * Proses satu baris JSON `{event, payload}`. Baris bukan JSON →
     * null (diabaikan). Keputusan selesai/approval dikembalikan
     * langsung; selain itu null.
     */
    fun processLine(line: String): MuseEventDecision? {
        val ev = try {
            JSONObject(line)
        } catch (e: Exception) {
            return null
        }
        val evName = ev.optNonBlankString("event").orEmpty()
        val payload = ev.optJSONObject("payload") ?: JSONObject()
        return when (evName) {
            "delta.message_start" -> {
                curMsgHasText = false
                settleDeadlineMs = null
                null
            }
            "delta.text_append" -> {
                if (payload.has("text")) {
                    // Teks streaming dipakai MENTAH (tanpa trim) —
                    // spasi di ujung delta ("Halo ") adalah isi.
                    val text = payload.optString("text", "")
                    if (needParagraphSep && replyText.trim().isNotEmpty() && text.isNotEmpty()) {
                        replyText.append("\n\n")
                        needParagraphSep = false
                    }
                    replyText.append(text)
                    if (text.isNotEmpty()) curMsgHasText = true
                    settleDeadlineMs = null
                    lastTextAtMs = clock.nowMillis()
                    maybeEmitProgress(force = false)
                }
                null
            }
            "delta.message_done" -> processMessageDone(payload)
            "agent.status" -> processAgentStatus(payload)
            else -> processOtherEvent(evName, payload)
        }
    }

    private fun processMessageDone(payload: JSONObject): MuseEventDecision? {
        val msgText = extractAssistantTranscriptText(payload, includeText = !curMsgHasText)
        var appended = false
        if (!curMsgHasText && msgText.trim().isNotEmpty() &&
            msgText.trim() != replyText.toString().trim()
        ) {
            if (replyText.trim().isNotEmpty()) replyText.append("\n\n")
            replyText.append(msgText)
            appended = true
        }
        if (appended) {
            lastTextAtMs = clock.nowMillis()
            maybeEmitProgress(force = true)
        }
        sawMessageDone = true
        curMsgHasText = false
        needParagraphSep = replyText.trim().isNotEmpty()

        approvalLookup(ignoredApprovalIds)?.let {
            return MuseEventDecision.NeedsApproval(replyText.toString(), it)
        }

        if (replyText.trim().isNotEmpty()) {
            val stillWorking = museMessageDoneHasPendingWork(payload) ||
                (lastActivityCode.isNotEmpty() &&
                    !museIsIdleActivity(lastActivityCode) &&
                    lastActivityCode != "waiting_for_subagents")
            settleDeadlineMs = if (stillWorking) {
                null
            } else {
                clock.nowMillis() + SETTLE_MS
            }
        }
        return null
    }

    private fun processAgentStatus(payload: JSONObject): MuseEventDecision? {
        val code = (payload.optNonBlankString("activity_code")
            ?: payload.optNonBlankString("status"))
            ?.trim()?.lowercase().orEmpty()
        lastActivityCode = code
        if (museIsApprovalActivity(code)) {
            approvalLookup(ignoredApprovalIds)?.let {
                return MuseEventDecision.NeedsApproval(replyText.toString(), it)
            }
        }
        if (museIsIdleActivity(code) && sawMessageDone && replyText.trim().isNotEmpty()) {
            approvalLookup(ignoredApprovalIds)?.let {
                return MuseEventDecision.NeedsApproval(replyText.toString(), it)
            }
            return MuseEventDecision.Finished(replyText.toString())
        }
        if (code.isNotEmpty() && code != "waiting_for_subagents") {
            settleDeadlineMs = null
        }
        return null
    }

    private fun processOtherEvent(evName: String, payload: JSONObject): MuseEventDecision? {
        val evLow = evName.lowercase()
        if (evLow.startsWith("tool.") || evLow.contains("tool_call") || evLow.contains("tool_use")) {
            settleDeadlineMs = null
        }
        val payloadHint = payload.optNonBlankString("approval_id")
            ?: payload.optNonBlankString("approvalId")
        val isTerminalApprovalEv = listOf(
            "resolved", "approved", "denied", "auto_allow",
            "dismissed", "expired", "cancelled", "completed",
        ).any { evLow.contains(it) }
        val payloadStatus = payload.optNonBlankString("status")?.trim()?.lowercase().orEmpty()
        val payloadIsTerminal = payloadStatus in setOf(
            "approved", "auto_allowed", "auto_allow", "denied", "resolved",
            "timed_out", "cancelled", "completed", "expired",
        )
        if (!isTerminalApprovalEv && !payloadIsTerminal &&
            (evLow.contains("permission") || evLow.contains("approval") ||
                evLow.contains("confirm") || evLow.contains("consent") ||
                evLow.contains("authorize") || evLow.contains("egress") ||
                payloadHint != null)
        ) {
            approvalLookup(ignoredApprovalIds)?.let {
                return MuseEventDecision.NeedsApproval(replyText.toString(), it)
            }
            val hint = payloadHint
            if (hint != null && hint !in ignoredApprovalIds &&
                (payloadStatus.isEmpty() || payloadStatus == "pending")
            ) {
                val approval = MuseApproval.buildRequest(payload, hint)
                return MuseEventDecision.NeedsApproval(replyText.toString(), approval)
            }
        }
        return null
    }

    /**
     * Emit progres ke UI seperti ldjx7: tiap ≥8 karakter baru atau
     * ≥40 ms sejak emit terakhir (atau paksa saat message_done).
     */
    private fun maybeEmitProgress(force: Boolean) {
        val progress = onProgress ?: return
        if (replyText.trim().isEmpty()) return
        val now = clock.nowMillis()
        if (force || replyText.length - lastEmitLen >= 8 || now - lastEmitAtMs >= 40) {
            progress(replyText.toString())
            lastEmitAtMs = now
            lastEmitLen = replyText.length
        }
    }
}
