package com.masdien.musehub.core.vpn

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit test model VPN Psiphon (v1.0.37). */
class VpnModelsTest {

    private fun completeSettings() = VpnSettings(
        region = "US",
        propagationChannelId = "ABC123",
        sponsorId = "DEF456",
        remoteServerListUrlsJson = "[\"https://contoh.invalid/server_list\"]",
        remoteServerListSignaturePublicKey = "kunci-contoh",
    )

    @Test
    fun `config kosong tidak lengkap`() {
        assertFalse(VpnSettings().isConfigComplete)
        assertTrue(VpnSettings().validationErrors().isNotEmpty())
    }

    @Test
    fun `config lengkap valid dan region US ada`() {
        assertTrue(completeSettings().isConfigComplete)
        assertEquals("United States (Amerika)", VpnSettings.regionLabel("US"))
    }

    @Test
    fun `server list urls harus JSON array`() {
        val bad = completeSettings().copy(remoteServerListUrlsJson = "bukan-json")
        assertFalse(bad.isConfigComplete)
        val empty = completeSettings().copy(remoteServerListUrlsJson = "[]")
        assertFalse(empty.isConfigComplete)
    }

    @Test
    fun `config json memuat region dan port lokal dinamis`() {
        val json = JSONObject(completeSettings().toPsiphonConfigJson("37"))
        assertEquals("US", json.getString("EgressRegion"))
        assertEquals(0, json.getInt("LocalHttpProxyPort"))
        assertEquals("37", json.getString("ClientVersion"))
        assertEquals(1, json.getJSONArray("RemoteServerListURLs").length())
    }

    @Test
    fun `vpn dan proxy saling eksklusif, vpn menang`() {
        assertEquals(EffectiveRoute.DIRECT, resolveRoute(false, false))
        assertEquals(EffectiveRoute.USER_PROXY, resolveRoute(false, true))
        assertEquals(EffectiveRoute.PSIPHON_VPN, resolveRoute(true, false))
        assertEquals(EffectiveRoute.PSIPHON_VPN, resolveRoute(true, true))
    }

    @Test
    fun `encode decode settings dan state bolak-balik`() {
        val settings = completeSettings().copy(embeddedServerEntries = "entri")
        assertEquals(settings, VpnStateStore.decodeSettings(VpnStateStore.encodeSettings(settings)))
        val state = VpnState(
            desiredOn = true,
            status = VpnStatus.CONNECTED,
            localHttpPort = 12345,
            connectedRegion = "US",
            updatedAtMs = 99L,
        )
        assertEquals(state, VpnStateStore.decodeState(VpnStateStore.encodeState(state)))
    }

    @Test
    fun `toString tidak membocorkan config`() {
        val text = completeSettings().toString()
        assertFalse(text.contains("ABC123"))
        assertFalse(text.contains("kunci-contoh"))
    }
}
