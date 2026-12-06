package com.masdien.musehub.core.native

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test M2 — auth flow REST Muse (auth_check + fetch_gateway_creds).
 *
 * Hermetic: TIDAK ADA jaringan asli. Semua HTTP lewat [FakeHttpClient]
 * yang merekam request (untuk assert header) dan menghitung panggilan
 * (untuk bukti cache). Semua nilai cookie/token di file ini DUMMY,
 * bukan secret apa pun.
 */
class MuseAuthClientTest {

    companion object {
        private const val COOKIE = "session=dummy-cookie-value; other=dummy2"
        private const val AUTH_CHECK = "https://muse.ai/api/auth/check"
        private const val WAKE = "https://muse.ai/api/hatch/vm/wake"
        private const val LEASE = "https://muse.ai/api/hatch/lease-vm"
        private const val TOKEN = "https://muse.ai/api/hatch/token"
        private const val NOTARY = "https://muse.ai/api/hatch/noise-notary-token"
    }

    /** Fake HTTP: antrian respons per URL + pencatat request + penghitung panggilan. */
    private class FakeHttpClient : MuseHttpClient {
        val requests = mutableListOf<HttpRequest>()
        private val responses = mutableMapOf<String, ArrayDeque<HttpResponse>>()
        private val errors = mutableMapOf<String, IOException>()
        var totalCalls = 0

        fun respond(url: String, vararg r: HttpResponse) {
            responses.getOrPut(url) { ArrayDeque() }.addAll(r.toList())
        }

        fun fail(url: String, e: IOException = IOException("fake timeout")) {
            errors[url] = e
        }

        fun callsTo(url: String): Int = requests.count { it.url == url }

        override fun post(request: HttpRequest): HttpResponse {
            totalCalls++
            requests.add(request)
            errors[request.url]?.let { throw it }
            val queue = responses[request.url]
                ?: throw IOException("fake: no response stubbed for ${request.url}")
            return queue.removeFirstOrNull()
                ?: throw IOException("fake: response queue empty for ${request.url}")
        }
    }

    /** Jam palsu — bisa dimajukan untuk menguji TTL cache. */
    private class FakeClock(var now: Long = 1_000_000L) : MuseClock {
        override fun nowMillis(): Long = now
    }

    private fun ok(body: String) = HttpResponse(200, body)
    private fun status(code: Int, body: String = "") = HttpResponse(code, body)

    /** Stub jalur gateway lengkap yang sukses (lease standard + token tanpa notary). */
    private fun stubGatewaySuccess(
        fake: FakeHttpClient,
        leaseBody: String = """{"status":"assigned","gatewayUrl":"https://gw1.metaaivm.com","vmId":"vm-123","vmName":"vm-name-1"}""",
        tokenBody: String = """{"token":"dummy-auth-token"}""",
        notaryBody: String = """{"notaryToken":"dummy-notary"}""",
    ) {
        fake.respond(WAKE, ok("{}"))
        fake.respond(LEASE, ok(leaseBody))
        fake.respond(TOKEN, ok(tokenBody))
        fake.respond(NOTARY, ok(notaryBody))
    }

    private fun assertOutcomeOk(
        outcome: NativeOutcome<MuseGatewayCreds>,
        vmId: String = "vm-123",
        gatewayUrl: String = "https://gw1.metaaivm.com",
        authToken: String = "dummy-auth-token",
    ): MuseGatewayCreds {
        assertTrue("expected Ok, got $outcome", outcome is NativeOutcome.Ok)
        val creds = (outcome as NativeOutcome.Ok).data
        assertEquals(vmId, creds.vmId)
        assertEquals(gatewayUrl, creds.gatewayUrl)
        assertEquals(authToken, creds.authToken)
        return creds
    }

    private fun assertNeedsAuth(outcome: NativeOutcome<*>) {
        assertTrue("expected NeedsAuth, got $outcome", outcome is NativeOutcome.NeedsAuth)
    }

    private fun assertFallback(outcome: NativeOutcome<*>) {
        assertTrue("expected FallbackWebView, got $outcome", outcome is NativeOutcome.FallbackWebView)
    }

    // ---- Parsing lease-vm ---------------------------------------------------

    @Test
    fun leaseParse_successAssigned() {
        val lease = MuseGatewayParsing.parseLeaseVm(
            """{"status":"assigned","gatewayUrl":"https://gw1.metaaivm.com","vmId":"vm-123","vmName":"vm-name-1"}""",
        )!!
        assertEquals("vm-123", lease.vmId)
        assertEquals("vm-name-1", lease.vmName)
        assertEquals("https://gw1.metaaivm.com", lease.gatewayUrl)
    }

    @Test
    fun leaseParse_vmIdMissing_fallsBackToVmName() {
        val lease = MuseGatewayParsing.parseLeaseVm(
            """{"status":"assigned","gatewayUrl":"https://gw1.metaaivm.com","vmName":"vm-name-1"}""",
        )!!
        assertEquals("vm-name-1", lease.vmId)
        assertEquals("vm-name-1", lease.vmName)
    }

    @Test
    fun leaseParse_variantsRejected() {
        // status bukan assigned
        assertNull(MuseGatewayParsing.parseLeaseVm("""{"status":"pending","gatewayUrl":"https://g","vmId":"v","vmName":"n"}"""))
        // gatewayUrl hilang
        assertNull(MuseGatewayParsing.parseLeaseVm("""{"status":"assigned","vmId":"v","vmName":"n"}"""))
        // vmId dan vmName sama-sama hilang
        assertNull(MuseGatewayParsing.parseLeaseVm("""{"status":"assigned","gatewayUrl":"https://g"}"""))
        // bukan JSON
        assertNull(MuseGatewayParsing.parseLeaseVm("bukan json"))
        // JSON kosong
        assertNull(MuseGatewayParsing.parseLeaseVm("{}"))
    }

    // ---- Parsing token ------------------------------------------------------

    @Test
    fun tokenParse_withAndWithoutNotary() {
        val with = MuseGatewayParsing.parseToken(
            """{"token":"tok-1","notary_token":"not-1"}""",
        )!!
        assertEquals("tok-1", with.authToken)
        assertEquals("not-1", with.notaryToken)

        val without = MuseGatewayParsing.parseToken("""{"token":"tok-2"}""")!!
        assertEquals("tok-2", without.authToken)
        assertNull(without.notaryToken)

        // token kosong -> null
        assertNull(MuseGatewayParsing.parseToken("""{"token":""}"""))
        assertNull(MuseGatewayParsing.parseToken("""{"notary_token":"x"}"""))
        assertNull(MuseGatewayParsing.parseToken("bukan json"))
    }

    @Test
    fun notaryParse_acceptsBothFieldNames() {
        assertEquals("n1", MuseGatewayParsing.parseNotaryToken("""{"notaryToken":"n1"}"""))
        assertEquals("n2", MuseGatewayParsing.parseNotaryToken("""{"notary_token":"n2"}"""))
        assertNull(MuseGatewayParsing.parseNotaryToken("""{}"""))
        assertNull(MuseGatewayParsing.parseNotaryToken("bukan json"))
    }

    // ---- Deteksi CVM ---------------------------------------------------------

    @Test
    fun cvmDetection_delegationPrefix() {
        assertTrue(MuseGatewayParsing.isConfidentialVm("delegation.abc123"))
        assertTrue(!MuseGatewayParsing.isConfidentialVm("plain-notary-token"))
        assertTrue(!MuseGatewayParsing.isConfidentialVm(null))
        assertTrue(!MuseGatewayParsing.isConfidentialVm(""))
    }

    @Test
    fun fetchGatewayCreds_cvmNotary_fallsBackToWebView() {
        val fake = FakeHttpClient()
        stubGatewaySuccess(fake, tokenBody = """{"token":"tok-1","notary_token":"delegation.xyz"}""")
        val client = MuseAuthClient(fake)
        assertFallback(client.fetchGatewayCreds(COOKIE))
        // Token sudah didapat tapi CVM menolak lanjut — lease+token tetap terpanggil.
        assertEquals(1, fake.callsTo(LEASE))
        assertEquals(1, fake.callsTo(TOKEN))
        // Notary cadangan TIDAK dipanggil karena /token sudah memberi notary.
        assertEquals(0, fake.callsTo(NOTARY))
    }

    // ---- Alur gateway lengkap ------------------------------------------------

    @Test
    fun fetchGatewayCreds_fullFlow_successWithNotaryFallback() {
        val fake = FakeHttpClient()
        stubGatewaySuccess(fake)
        val client = MuseAuthClient(fake)
        val creds = assertOutcomeOk(client.fetchGatewayCreds(COOKIE))
        assertEquals("dummy-notary", creds.notaryToken)
        // Urutan persis: wake -> lease -> token -> notary.
        assertEquals(listOf(WAKE, LEASE, TOKEN, NOTARY), fake.requests.map { it.url })
        // Body wake fire-and-forget.
        assertEquals("{\"retry_count\": 0}", fake.requests[0].bodyJson)
        // Body token memakai gatewayUrl + vmName dari lease.
        assertTrue(fake.requests[2].bodyJson.contains("https://gw1.metaaivm.com"))
        assertTrue(fake.requests[2].bodyJson.contains("vm-name-1"))
    }

    @Test
    fun fetchGatewayCreds_wakeFailure_isIgnored() {
        val fake = FakeHttpClient()
        fake.fail(WAKE)
        fake.respond(LEASE, ok("""{"status":"assigned","gatewayUrl":"https://g","vmId":"v","vmName":"n"}"""))
        fake.respond(TOKEN, ok("""{"token":"t","notaryToken":"nt"}"""))
        val client = MuseAuthClient(fake)
        assertOutcomeOk(client.fetchGatewayCreds(COOKIE), vmId = "v", gatewayUrl = "https://g", authToken = "t")
    }

    @Test
    fun fetchGatewayCreds_leaseStandardFails_triesHatchVm() {
        val fake = FakeHttpClient()
        fake.respond(WAKE, ok("{}"))
        fake.respond(
            LEASE,
            ok("""{"status":"pending"}"""),
            ok("""{"status":"assigned","gatewayUrl":"https://g2","vmId":"v2","vmName":"n2"}"""),
        )
        fake.respond(TOKEN, ok("""{"token":"t2","notaryToken":"nt2"}"""))
        val client = MuseAuthClient(fake)
        val creds = assertOutcomeOk(client.fetchGatewayCreds(COOKIE), vmId = "v2", gatewayUrl = "https://g2", authToken = "t2")
        assertEquals("nt2", creds.notaryToken)
        assertEquals(2, fake.callsTo(LEASE))
        assertEquals("{\"vmType\": \"standard\"}", fake.requests[1].bodyJson)
        assertEquals("{\"vmType\": \"hatch_vm\"}", fake.requests[2].bodyJson)
    }

    @Test
    fun fetchGatewayCreds_leaseNeverAssigned_fallsBack() {
        val fake = FakeHttpClient()
        fake.respond(WAKE, ok("{}"))
        fake.respond(LEASE, ok("""{"status":"pending"}"""), ok("""{"status":"queued"}"""))
        val client = MuseAuthClient(fake)
        assertFallback(client.fetchGatewayCreds(COOKIE))
        assertEquals(0, fake.callsTo(TOKEN))
    }

    @Test
    fun fetchGatewayCreds_emptyToken_fallsBack() {
        val fake = FakeHttpClient()
        stubGatewaySuccess(fake, tokenBody = """{"token":""}""")
        val client = MuseAuthClient(fake)
        assertFallback(client.fetchGatewayCreds(COOKIE))
    }

    @Test
    fun fetchGatewayCreds_tokenNotJson_fallsBack() {
        val fake = FakeHttpClient()
        stubGatewaySuccess(fake, tokenBody = "<html>bukan json</html>")
        val client = MuseAuthClient(fake)
        assertFallback(client.fetchGatewayCreds(COOKIE))
    }

    @Test
    fun fetchGatewayCreds_notaryFallbackFailure_isIgnored() {
        val fake = FakeHttpClient()
        stubGatewaySuccess(fake, tokenBody = """{"token":"tok-1"}""")
        fake.fail(NOTARY)
        val client = MuseAuthClient(fake)
        val creds = assertOutcomeOk(client.fetchGatewayCreds(COOKIE), authToken = "tok-1")
        assertNull(creds.notaryToken)
    }

    // ---- Pemetaan error ------------------------------------------------------

    @Test
    fun errorMapping_401And403_becomeNeedsAuth() {
        for (code in listOf(401, 403)) {
            // auth_check
            val f1 = FakeHttpClient()
            f1.respond(AUTH_CHECK, status(code))
            assertNeedsAuth(MuseAuthClient(f1).authCheck(COOKIE))

            // lease-vm
            val f2 = FakeHttpClient()
            f2.respond(WAKE, ok("{}"))
            f2.respond(LEASE, status(code))
            assertNeedsAuth(MuseAuthClient(f2).fetchGatewayCreds(COOKIE))

            // token
            val f3 = FakeHttpClient()
            f3.respond(WAKE, ok("{}"))
            f3.respond(LEASE, ok("""{"status":"assigned","gatewayUrl":"https://g","vmId":"v","vmName":"n"}"""))
            f3.respond(TOKEN, status(code))
            assertNeedsAuth(MuseAuthClient(f3).fetchGatewayCreds(COOKIE))
        }
    }

    @Test
    fun errorMapping_500AndTimeout_becomeFallback() {
        // 500 di lease (kedua vmType) -> fallback
        val f1 = FakeHttpClient()
        f1.respond(WAKE, ok("{}"))
        f1.respond(LEASE, status(500), status(500))
        assertFallback(MuseAuthClient(f1).fetchGatewayCreds(COOKIE))

        // Timeout (IOException) di lease -> fallback, bukan crash
        val f2 = FakeHttpClient()
        f2.respond(WAKE, ok("{}"))
        f2.fail(LEASE)
        assertFallback(MuseAuthClient(f2).fetchGatewayCreds(COOKIE))

        // Timeout di auth_check -> fallback
        val f3 = FakeHttpClient()
        f3.fail(AUTH_CHECK)
        assertFallback(MuseAuthClient(f3).authCheck(COOKIE))

        // 500 di auth_check (bukan 401/403) + body bukan JSON -> fallback
        val f4 = FakeHttpClient()
        f4.respond(AUTH_CHECK, status(500, "Internal Server Error"))
        assertFallback(MuseAuthClient(f4).authCheck(COOKIE))
    }

    @Test
    fun errorMapping_emptyCookie_needsAuthWithoutRequest() {
        val fake = FakeHttpClient()
        val client = MuseAuthClient(fake)
        assertNeedsAuth(client.authCheck(""))
        assertNeedsAuth(client.fetchGatewayCreds("   "))
        assertEquals(0, fake.totalCalls)
    }

    // ---- Auth check ----------------------------------------------------------

    @Test
    fun authCheck_okTrue_isOk() {
        val fake = FakeHttpClient()
        fake.respond(AUTH_CHECK, ok("""{"ok": true}"""))
        val outcome = MuseAuthClient(fake).authCheck(COOKIE)
        assertTrue(outcome is NativeOutcome.Ok && (outcome as NativeOutcome.Ok).data)
        assertEquals("{}", fake.requests.single().bodyJson)
    }

    @Test
    fun authCheck_okFalse_isNeedsAuth() {
        val fake = FakeHttpClient()
        fake.respond(AUTH_CHECK, ok("""{"ok": false}"""))
        assertNeedsAuth(MuseAuthClient(fake).authCheck(COOKIE))
    }

    @Test
    fun authCheck_nonJson_isFallback() {
        val fake = FakeHttpClient()
        fake.respond(AUTH_CHECK, ok("<html>login page</html>"))
        assertFallback(MuseAuthClient(fake).authCheck(COOKIE))
    }

    // ---- Header --------------------------------------------------------------

    @Test
    fun headers_cookieOriginRefererSent() {
        val fake = FakeHttpClient()
        fake.respond(AUTH_CHECK, ok("""{"ok": true}"""))
        MuseAuthClient(fake).authCheck(COOKIE)
        val headers = fake.requests.single().headers
        assertEquals(COOKIE, headers["Cookie"])
        assertEquals("https://muse.ai", headers["Origin"])
        assertEquals("https://muse.ai/", headers["Referer"])
        assertEquals("application/json", headers["Accept"])
        assertTrue(headers["sec-ch-ua"]!!.contains("Chromium"))
        assertTrue(headers["User-Agent"]!!.contains("Chrome/136"))
    }

    @Test
    fun headers_sentOnEveryGatewayStep() {
        val fake = FakeHttpClient()
        stubGatewaySuccess(fake)
        MuseAuthClient(fake).fetchGatewayCreds(COOKIE)
        assertTrue(fake.requests.isNotEmpty())
        for (req in fake.requests) {
            assertEquals(COOKIE, req.headers["Cookie"])
            assertEquals("https://muse.ai", req.headers["Origin"])
        }
    }

    // ---- Cache 240 detik ------------------------------------------------------

    @Test
    fun cache_withinTtl_reusesWithoutNewHttp() {
        val fake = FakeHttpClient()
        val clock = FakeClock()
        stubGatewaySuccess(fake)
        val client = MuseAuthClient(fake, clock)

        assertOutcomeOk(client.fetchGatewayCreds(COOKIE))
        val callsAfterFirst = fake.totalCalls
        assertTrue(callsAfterFirst > 0)

        // Panggilan kedua dalam TTL: tanpa HTTP baru sama sekali.
        assertOutcomeOk(client.fetchGatewayCreds(COOKIE))
        assertEquals(callsAfterFirst, fake.totalCalls)
    }

    @Test
    fun cache_afterTtl_refetches() {
        val fake = FakeHttpClient()
        val clock = FakeClock()
        stubGatewaySuccess(fake)
        // Stub putaran kedua (cache habis -> fetch ulang penuh).
        fake.respond(WAKE, ok("{}"))
        fake.respond(LEASE, ok("""{"status":"assigned","gatewayUrl":"https://gw1.metaaivm.com","vmId":"vm-123","vmName":"vm-name-1"}"""))
        fake.respond(TOKEN, ok("""{"token":"dummy-auth-token"}"""))
        fake.respond(NOTARY, ok("""{"notaryToken":"dummy-notary"}"""))
        val client = MuseAuthClient(fake, clock)

        assertOutcomeOk(client.fetchGatewayCreds(COOKIE))
        val callsAfterFirst = fake.totalCalls

        // 239 detik kemudian: masih cache.
        clock.now += 239_000L
        assertOutcomeOk(client.fetchGatewayCreds(COOKIE))
        assertEquals(callsAfterFirst, fake.totalCalls)

        // 241 detik setelah fetch pertama: fetch ulang.
        clock.now += 2_000L
        assertOutcomeOk(client.fetchGatewayCreds(COOKIE))
        assertTrue(fake.totalCalls > callsAfterFirst)
    }

    @Test
    fun cache_keyDependsOnCookie() {
        val fake = FakeHttpClient()
        stubGatewaySuccess(fake)
        val client = MuseAuthClient(fake)
        assertEquals(
            MuseAuthClient(fake).cacheKey(COOKIE),
            MuseAuthClient(fake).cacheKey(COOKIE),
        )
        assertNotEquals(
            client.cacheKey(COOKIE),
            client.cacheKey("session=cookie-lain"),
        )
        // Kunci adalah SHA-256 hex (64 karakter), bukan cookie itu sendiri.
        assertEquals(64, client.cacheKey(COOKIE).length)
        assertTrue(!client.cacheKey(COOKIE).contains("dummy-cookie"))
    }

    @Test
    fun cache_failuresAreNotCached() {
        val fake = FakeHttpClient()
        fake.respond(WAKE, ok("{}"))
        fake.respond(LEASE, status(500), status(500))
        val client = MuseAuthClient(fake, FakeClock())
        assertFallback(client.fetchGatewayCreds(COOKIE))
        val callsAfterFail = fake.totalCalls
        // Gagal -> tidak di-cache -> panggilan berikut mencoba lagi.
        fake.respond(WAKE, ok("{}"))
        fake.respond(LEASE, status(500), status(500))
        assertFallback(client.fetchGatewayCreds(COOKIE))
        assertTrue(fake.totalCalls > callsAfterFail)
    }

    @Test
    fun cache_forceRefresh_bypassesCache() {
        val fake = FakeHttpClient()
        stubGatewaySuccess(fake)
        fake.respond(WAKE, ok("{}"))
        fake.respond(LEASE, ok("""{"status":"assigned","gatewayUrl":"https://gw1.metaaivm.com","vmId":"vm-123","vmName":"vm-name-1"}"""))
        fake.respond(TOKEN, ok("""{"token":"dummy-auth-token"}"""))
        fake.respond(NOTARY, ok("""{"notaryToken":"dummy-notary"}"""))
        val client = MuseAuthClient(fake, FakeClock())
        assertOutcomeOk(client.fetchGatewayCreds(COOKIE))
        val callsAfterFirst = fake.totalCalls
        assertOutcomeOk(client.fetchGatewayCreds(COOKIE, forceRefresh = true))
        assertTrue(fake.totalCalls > callsAfterFirst)
    }

    @Test
    fun cache_concurrentAccessFromParallelTurns_isSafe() {
        // v1.0.15: sejak round paralel v1.0.13, SATU MuseAuthClient
        // dipakai BERSAMA oleh semua thread giliran (satu
        // NativeRelayMemberSender per engine). Cache HashMap biasa
        // yang dibaca/ditulis 3 thread bersamaan bisa rusak internal
        // / melempar ConcurrentModificationException — kandidat
        // penyebab crash live saat siaran paralel (6 Des 13:41 WIB).
        // 10 thread x cookie berbeda, masing-masing 3x fetch — semua
        // harus Ok, tanpa exception apa pun.
        val stubByUrl = mapOf(
            WAKE to ok("{}"),
            LEASE to ok("""{"status":"assigned","gatewayUrl":"https://gw1.metaaivm.com","vmId":"vm-123","vmName":"vm-name-1"}"""),
            TOKEN to ok("""{"token":"dummy-auth-token"}"""),
            NOTARY to ok("""{"notaryToken":"dummy-notary"}"""),
        )
        val http = object : MuseHttpClient {
            override fun post(request: HttpRequest): HttpResponse =
                stubByUrl[request.url]
                    ?: throw IOException("fake: no stub for ${request.url}")
        }
        val client = MuseAuthClient(http, FakeClock())
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val threads = (0 until 10).map { i ->
            Thread {
                try {
                    repeat(3) {
                        val outcome = client.fetchGatewayCreds("session=cookie-$i")
                        assertOutcomeOk(outcome)
                    }
                } catch (e: Throwable) {
                    errors += e
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(30_000) }
        assertTrue("tidak ada thread yang masih jalan", threads.none { it.isAlive })
        assertTrue("tidak ada exception di thread mana pun: $errors", errors.isEmpty())
    }
}
