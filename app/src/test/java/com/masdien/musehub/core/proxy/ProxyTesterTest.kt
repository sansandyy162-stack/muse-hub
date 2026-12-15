package com.masdien.musehub.core.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Unit test parse respons echo IP untuk tombol tes proxy (v1.0.36). */
class ProxyTesterTest {

    @Test
    fun `parse ipapi lengkap dengan lokasi`() {
        val parsed = ProxyTester.parseIpApi(
            """{"ip":"203.0.113.10","city":"Singapore","country_name":"Singapore"}""",
        )
        assertEquals("203.0.113.10" to "Singapore, Singapore", parsed)
    }

    @Test
    fun `parse ipapi tanpa lokasi`() {
        val parsed = ProxyTester.parseIpApi("""{"ip":"198.51.100.7"}""")
        assertEquals("198.51.100.7" to null, parsed)
    }

    @Test
    fun `parse ipapi tanpa ip null`() {
        assertNull(ProxyTester.parseIpApi("""{"city":"Singapore"}"""))
        assertNull(ProxyTester.parseIpApi("bukan json"))
        assertNull(ProxyTester.parseIpApi(""))
    }

    @Test
    fun `parse ipify`() {
        assertEquals("203.0.113.10", ProxyTester.parseIpify("""{"ip":"203.0.113.10"}"""))
        assertNull(ProxyTester.parseIpify("""{}"""))
        assertNull(ProxyTester.parseIpify("bukan json"))
    }
}
