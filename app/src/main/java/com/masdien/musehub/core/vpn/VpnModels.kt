package com.masdien.musehub.core.vpn

import org.json.JSONArray
import org.json.JSONObject

/**
 * Model VPN Psiphon (v1.0.37) — logika murni, bisa di-unit-test.
 *
 * Psiphon TIDAK menyediakan config publik: PropagationChannelId,
 * SponsorId, RemoteServerListURLs, dan
 * RemoteServerListSignaturePublicKey diberikan Psiphon Inc. ke tiap
 * integrator (hubungi sponsor@psiphon.ca). Aplikasi TIDAK mengarang
 * dan TIDAK meng-hardcode nilai-nilai itu — user mengisinya di
 * Setting > VPN (Psiphon). Tanpa config lengkap, VPN menolak
 * menyambung dengan error terlihat (bukan diam-diam koneksi langsung).
 */
enum class VpnStatus { OFF, CONNECTING, CONNECTED, ERROR }

data class VpnSettings(
    val region: String = "US",
    val propagationChannelId: String = "",
    val sponsorId: String = "",
    /** JSON array string, mis. `["https://.../server_list"]`. */
    val remoteServerListUrlsJson: String = "",
    val remoteServerListSignaturePublicKey: String = "",
    /** Opsional: embedded server entries dari Psiphon Inc. */
    val embeddedServerEntries: String = "",
) {
    fun validationErrors(): List<String> {
        val errors = mutableListOf<String>()
        if (region !in REGIONS.keys) errors += "Negara tidak dikenal: $region."
        if (propagationChannelId.isBlank()) {
            errors += "Propagation Channel ID kosong (dari Psiphon Inc.)."
        } else if (propagationChannelId.any { it.isWhitespace() }) {
            errors += "Propagation Channel ID tidak boleh mengandung spasi."
        }
        if (sponsorId.isBlank()) {
            errors += "Sponsor ID kosong (dari Psiphon Inc.)."
        } else if (sponsorId.any { it.isWhitespace() }) {
            errors += "Sponsor ID tidak boleh mengandung spasi."
        }
        val urls = remoteServerListUrlsJson.trim()
        if (urls.isEmpty()) {
            errors += "Remote Server List URLs kosong (dari Psiphon Inc.)."
        } else {
            val parsed = try {
                JSONArray(urls)
            } catch (e: Exception) {
                null
            }
            if (parsed == null || parsed.length() == 0) {
                errors += "Remote Server List URLs harus JSON array berisi URL, " +
                    "mis. [\"https://contoh/server_list\"]."
            }
        }
        if (remoteServerListSignaturePublicKey.isBlank()) {
            errors += "Remote Server List Signature Public Key kosong (dari Psiphon Inc.)."
        }
        return errors
    }

    val isConfigComplete: Boolean get() = validationErrors().isEmpty()

    /** JSON config untuk PsiphonTunnel.getPsiphonConfig(). */
    fun toPsiphonConfigJson(clientVersion: String): String {
        val urls = try {
            JSONArray(remoteServerListUrlsJson.trim())
        } catch (e: Exception) {
            JSONArray()
        }
        return JSONObject().apply {
            put("ClientVersion", clientVersion)
            put("PropagationChannelId", propagationChannelId.trim())
            put("SponsorId", sponsorId.trim())
            put("RemoteServerListURLs", urls)
            put(
                "RemoteServerListSignaturePublicKey",
                remoteServerListSignaturePublicKey.trim(),
            )
            put("LocalHttpProxyPort", 0)
            put("LocalSocksProxyPort", 0)
            put("EgressRegion", region)
            put("EstablishTunnelTimeoutSeconds", 0)
            put("ConnectionWorkerPoolSize", 10)
            put("TunnelPoolSize", 1)
        }.toString()
    }

    // Jangan bocorkan config Psiphon ke log lewat toString.
    override fun toString(): String =
        "VpnSettings(region=$region, configLengkap=$isConfigComplete)"

    companion object {
        /** Region egress Psiphon yang ditawarkan di UI (kode ISO). */
        val REGIONS: Map<String, String> = linkedMapOf(
            "US" to "United States (Amerika)",
            "CA" to "Canada",
            "GB" to "United Kingdom",
            "DE" to "Germany",
            "NL" to "Netherlands",
            "FR" to "France",
            "CH" to "Switzerland",
            "SE" to "Sweden",
            "NO" to "Norway",
            "PL" to "Poland",
            "RO" to "Romania",
            "JP" to "Japan",
            "SG" to "Singapore",
            "HK" to "Hong Kong",
            "IN" to "India",
            "AU" to "Australia",
            "BR" to "Brazil",
        )

        fun regionLabel(code: String): String = REGIONS[code] ?: code
    }
}

/** Keadaan VPN yang terlihat semua proses (file bersama). */
data class VpnState(
    /** User menyalakan VPN — rute WAJIB lewat tunnel / diblokir. */
    val desiredOn: Boolean = false,
    val status: VpnStatus = VpnStatus.OFF,
    /** Port proxy HTTP lokal Psiphon; 0 = belum listening. */
    val localHttpPort: Int = 0,
    val connectedRegion: String = "",
    val error: String = "",
    val updatedAtMs: Long = 0L,
) {
    companion object {
        val OFF = VpnState()
    }
}

/** Rute jaringan efektif: VPN dan proxy user saling eksklusif. */
enum class EffectiveRoute { DIRECT, USER_PROXY, PSIPHON_VPN }

fun resolveRoute(vpnDesiredOn: Boolean, userProxyEnabled: Boolean): EffectiveRoute = when {
    // VPN menang: menyalakan VPN mematikan proxy user di UI, dan
    // runtime tidak pernah menjalankan keduanya bersamaan.
    vpnDesiredOn -> EffectiveRoute.PSIPHON_VPN
    userProxyEnabled -> EffectiveRoute.USER_PROXY
    else -> EffectiveRoute.DIRECT
}
