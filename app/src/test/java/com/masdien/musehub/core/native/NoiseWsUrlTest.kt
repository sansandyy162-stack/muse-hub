package com.masdien.musehub.core.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test M3 — resolusi URL WebSocket Noise.
 * Hermetic. Semua token DUMMY — assert hanya memakai nilai dummy,
 * tidak ada secret apa pun.
 */
class NoiseWsUrlTest {

    private fun dummyCreds(
        gatewayUrl: String = "https://gw1.metaaivm.com",
        authToken: String = "dummy-auth-token",
        notaryToken: String? = "dummy-notary",
    ) = MuseGatewayCreds(
        vmId = "vm-123",
        gatewayUrl = gatewayUrl,
        authToken = authToken,
        notaryToken = notaryToken,
    )

    @Test
    fun resolve_gatewayHttps_forcesWssAndNoisePath() {
        assertEquals(
            "wss://us-east.metaaivm.com/v1/noise",
            NoiseWsUrl.resolveNoiseWsUrl("https://us-east.metaaivm.com"),
        )
    }

    @Test
    fun resolve_gatewayWithPathAndQuery_pathForcedQueryDropped() {
        assertEquals(
            "wss://gw1.metaaivm.com/v1/noise",
            NoiseWsUrl.resolveNoiseWsUrl("https://gw1.metaaivm.com/sesuatu?x=1"),
        )
    }

    @Test
    fun resolve_gatewayWithPort_kept() {
        assertEquals(
            "wss://gw2.metaaivm.com:8443/v1/noise",
            NoiseWsUrl.resolveNoiseWsUrl("gw2.metaaivm.com:8443"),
        )
    }

    @Test
    fun resolve_gatewayAlreadyNoisePath_unchanged() {
        assertEquals(
            "wss://gw1.metaaivm.com/v1/noise",
            NoiseWsUrl.resolveNoiseWsUrl("https://gw1.metaaivm.com/v1/noise"),
        )
    }

    @Test
    fun resolve_uppercaseHost_lowercased() {
        assertEquals(
            "wss://gw1.metaaivm.com/v1/noise",
            NoiseWsUrl.resolveNoiseWsUrl("https://GW1.METAAIVM.COM"),
        )
    }

    @Test
    fun resolve_museAiAndMetaAiHosts_accepted() {
        assertEquals(
            "wss://hatch.muse.ai/v1/noise",
            NoiseWsUrl.resolveNoiseWsUrl("https://hatch.muse.ai"),
        )
        assertEquals(
            "wss://x.meta.ai/v1/noise",
            NoiseWsUrl.resolveNoiseWsUrl("https://x.meta.ai"),
        )
    }

    @Test
    fun resolve_invalidHosts_fallBackToDefault() {
        val def = NoiseWsUrl.DEFAULT_NOISE_WS
        assertEquals(def, NoiseWsUrl.resolveNoiseWsUrl("vm-123.internal"))
        assertEquals(def, NoiseWsUrl.resolveNoiseWsUrl("10.0.0.5:8080"))
        assertEquals(def, NoiseWsUrl.resolveNoiseWsUrl(""))
        assertEquals(def, NoiseWsUrl.resolveNoiseWsUrl("   "))
        assertEquals(def, NoiseWsUrl.resolveNoiseWsUrl("https://evil.example.com"))
        assertEquals(def, NoiseWsUrl.resolveNoiseWsUrl("not-a-host"))
    }

    @Test
    fun build_containsAllQueryParams_withDummyToken() {
        val url = NoiseWsUrl.buildNoiseWsUrl(
            "https://gw1.metaaivm.com",
            dummyCreds(),
            requestId = "11111111-2222-4333-8444-555555555555",
        )
        assertEquals(
            "wss://gw1.metaaivm.com/v1/noise" +
                "?vm_id=vm-123&auth_token=dummy-auth-token&notary_token=dummy-notary" +
                "&app_id=hatch-web&request_id=11111111-2222-4333-8444-555555555555",
            url,
        )
    }

    @Test
    fun build_withoutNotary_omitsNotaryParam() {
        val url = NoiseWsUrl.buildNoiseWsUrl(
            "https://gw1.metaaivm.com",
            dummyCreds(notaryToken = null),
            requestId = "11111111-2222-4333-8444-555555555555",
        )
        assertTrue(!url.contains("notary_token"))
        assertTrue(url.contains("app_id=hatch-web"))
    }

    @Test
    fun build_useDefault_ignoresGateway() {
        val url = NoiseWsUrl.buildNoiseWsUrl(
            "https://evil.example.com",
            dummyCreds(),
            requestId = "11111111-2222-4333-8444-555555555555",
            useDefault = true,
        )
        assertTrue(url.startsWith(NoiseWsUrl.DEFAULT_NOISE_WS + "?"))
        assertTrue(url.contains("vm_id=vm-123"))
    }

    @Test
    fun build_queryValues_percentEncoded() {
        val creds = dummyCreds(authToken = "tok en/sp?cial&x=1")
        val url = NoiseWsUrl.buildNoiseWsUrl("https://gw1.metaaivm.com", creds, "r-1")
        assertTrue(url.contains("auth_token=tok%20en%2Fsp%3Fcial%26x%3D1"))
    }
}
