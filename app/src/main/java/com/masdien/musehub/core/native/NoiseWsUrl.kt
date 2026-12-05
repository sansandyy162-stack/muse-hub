package com.masdien.musehub.core.native

import java.net.URI
import java.net.URLEncoder

/**
 * Resolusi URL WebSocket Noise (M3) — port `resolve_noise_ws_url()` +
 * pembentukan query di `connect_muse_noise()` ldjx7
 * (`protocol_muse.rs` ~baris 57–95, 1439–1470).
 *
 * Aturan:
 * - gateway `https://<host>` → `wss://<host>/v1/noise` (path
 *   dipaksa ke `/v1/noise`, query lama dibuang).
 * - host HARUS `hatch.metaaivm.com` / `*.metaaivm.com` /
 *   `*.muse.ai` / `*.meta.ai` (case-insensitive); selain itu
 *   fallback ke [DEFAULT_NOISE_WS].
 * - Query: `vm_id`, `auth_token`, `notary_token` (opsional),
 *   `app_id=hatch-web`, `request_id=<UUID v4>`.
 *
 * **RAHASIA:** URL hasil mengandung `auth_token` sebagai query
 * parameter — JANGAN PERNAH di-log, ditampilkan, atau dimasukkan
 * ke pesan error. Fungsi ini murni (tanpa I/O) supaya bisa diuji
 * hermetic dengan token dummy.
 */
object NoiseWsUrl {

    /** Fallback ldjx7 (`DEFAULT_MUSE_NOISE_WS`). */
    const val DEFAULT_NOISE_WS = "wss://hatch.metaaivm.com/v1/noise"

    /** Timeout koneksi WS (ldjx7: 12 detik). */
    const val CONNECT_TIMEOUT_MS = 12_000L

    /** Timeout tunggu Msg2 handshake (ldjx7: 10 detik). */
    const val MSG2_TIMEOUT_MS = 10_000L

    /**
     * Gateway → URL dasar `wss://<host>/v1/noise` (tanpa query).
     * Host tidak valid / kosong / bukan URL → [DEFAULT_NOISE_WS].
     */
    fun resolveNoiseWsUrl(gatewayUrl: String): String {
        val trimmed = gatewayUrl.trim()
        if (trimmed.isNotEmpty()) {
            val normalized = when {
                trimmed.startsWith("wss://") || trimmed.startsWith("ws://") -> trimmed
                trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
                trimmed.startsWith("http://") -> "ws://" + trimmed.removePrefix("http://")
                trimmed.contains('.') -> "wss://$trimmed"
                else -> ""
            }
            if (normalized.isNotEmpty()) {
                try {
                    val uri = URI(normalized)
                    val host = uri.host?.lowercase()
                    if (host != null) {
                        val isPublicGateway = host == "hatch.metaaivm.com" ||
                            host.endsWith(".metaaivm.com") ||
                            host.endsWith(".muse.ai") ||
                            host.endsWith(".meta.ai")
                        if (isPublicGateway) {
                            val portPart = if (uri.port != -1) ":${uri.port}" else ""
                            return "wss://$host$portPart/v1/noise"
                        }
                    }
                } catch (e: Exception) {
                    // Bukan URI valid → jatuh ke default di bawah.
                }
            }
        }
        return DEFAULT_NOISE_WS
    }

    /**
     * URL WS lengkap dengan query auth. [useDefault] = true memakai
     * [DEFAULT_NOISE_WS] (percobaan ke-2 ldjx7). Nilai query
     * di-encode persen; `notary_token` hanya bila tidak null.
     */
    fun buildNoiseWsUrl(
        gatewayUrl: String,
        creds: MuseGatewayCreds,
        requestId: String,
        useDefault: Boolean = false,
    ): String {
        val base = if (useDefault) DEFAULT_NOISE_WS else resolveNoiseWsUrl(gatewayUrl)
        val q = StringBuilder()
        fun add(name: String, value: String) {
            if (q.isNotEmpty()) q.append('&')
            q.append(name).append('=').append(urlEncode(value))
        }
        add("vm_id", creds.vmId)
        add("auth_token", creds.authToken)
        creds.notaryToken?.let { add("notary_token", it) }
        add("app_id", "hatch-web")
        add("request_id", requestId)
        return "$base?$q"
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}
