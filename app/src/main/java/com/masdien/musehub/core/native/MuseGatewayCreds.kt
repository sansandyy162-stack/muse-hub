package com.masdien.musehub.core.native

import org.json.JSONObject

/**
 * Kredensial gateway Muse — port struct `MuseGatewayCreds` ldjx7
 * (`protocol_muse.rs`): hasil `fetch_gateway_creds()`.
 *
 * - [vmId]: id VM (bila respons lease tidak punya `vmId`, diisi `vmName`).
 * - [gatewayUrl]: `gatewayUrl` dari lease-vm.
 * - [authToken]: `token` dari /api/hatch/token — RAHASIA, jangan di-log.
 * - [notaryToken]: `notary_token`/`notaryToken`, boleh null bila server
 *   tidak memberikannya di /token maupun di /noise-notary-token.
 */
data class MuseGatewayCreds(
    val vmId: String,
    val gatewayUrl: String,
    val authToken: String,
    val notaryToken: String?,
)

/**
 * Parsing defensif respons REST gateway (org.json bawaan Android —
 * tanpa lib JSON baru). Semua fungsi murni (tanpa I/O) supaya bisa
 * diuji hermetic. Aturan toleransi mengikuti ldjx7:
 * - field hilang / tipe salah → null / dilewati, BUKAN crash;
 * - nama field camelCase dan snake_case sama-sama diterima bila
 *   ldjx7 memang menerima keduanya.
 */
object MuseGatewayParsing {

    /** Hasil parse satu percobaan lease-vm; null = tidak bisa dipakai. */
    data class LeaseResult(
        val vmId: String,
        val vmName: String,
        val gatewayUrl: String,
    )

    /**
     * Parse body lease-vm. Sukses hanya bila `status == "assigned"`,
     * `gatewayUrl` tidak kosong, dan `vmId` (atau fallback `vmName`)
     * tidak kosong — persis syarat ldjx7. Selain itu null (pemanggil
     * mencoba `vmType` berikutnya, lalu FallbackWebView).
     */
    fun parseLeaseVm(body: String): LeaseResult? {
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            return null
        }
        if (json.optString("status").orEmpty() != "assigned") return null
        val gatewayUrl = json.optString("gatewayUrl").orEmpty()
        if (gatewayUrl.isEmpty()) return null
        val vmName = json.optString("vmName").orEmpty()
        val vmId = json.optString("vmId").orEmpty().ifEmpty { vmName }
        if (vmId.isEmpty()) return null
        return LeaseResult(vmId = vmId, vmName = vmName.ifEmpty { vmId }, gatewayUrl = gatewayUrl)
    }

    /**
     * Parse body /api/hatch/token. `token` kosong/hilang → null
     * (pemanggil → FallbackWebView "tidak ada auth_token").
     * `notary_token`/`notaryToken` boleh tidak ada (null) — pemanggil
     * lalu mencoba endpoint cadangan /noise-notary-token.
     */
    data class TokenResult(val authToken: String, val notaryToken: String?)

    fun parseToken(body: String): TokenResult? {
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            return null
        }
        val authToken = json.optString("token").orEmpty()
        if (authToken.isEmpty()) return null
        val notary = json.optString("notary_token").orEmpty()
            .ifEmpty { json.optString("notaryToken").orEmpty() }
            .ifEmpty { null }
        return TokenResult(authToken = authToken, notaryToken = notary)
    }

    /**
     * Parse body /api/hatch/noise-notary-token. Menerima `notaryToken`
     * maupun `notary_token`; hilang/kosong → null (bukan error —
     * notary memang opsional bila /token sudah memberikannya).
     */
    fun parseNotaryToken(body: String): String? {
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            return null
        }
        return json.optString("notaryToken").orEmpty()
            .ifEmpty { json.optString("notary_token").orEmpty() }
            .ifEmpty { null }
    }

    /**
     * Parse body auth_check. `{"ok": true}` → true; JSON valid tapi
     * `ok != true` → false (sesi tidak login → NeedsAuth);
     * bukan JSON → null (pemanggil → FallbackWebView, ikut ldjx7).
     */
    fun parseAuthCheck(body: String): Boolean? {
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            return null
        }
        if (!json.has("ok")) return false
        return json.optBoolean("ok", false)
    }

    /** Deteksi CVM: notary_token diawali "delegation." → jalan buntu. */
    fun isConfidentialVm(notaryToken: String?): Boolean =
        notaryToken != null && notaryToken.startsWith("delegation.")
}
