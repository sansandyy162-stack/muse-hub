package com.masdien.musehub.core

import com.masdien.musehub.core.ExternalLinkRouter.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Routing link WebView akun (v1.0.34) — link skema non-http(s) harus
 * diteruskan ke aplikasi yang tepat, bukan dimuat di WebView
 * (ERR_UNKNOWN_URL_SCHEME, laporan user 12 Des 2026).
 *
 * Yang diuji di sini: keputusan routing murni. Peluncuran intent /
 * toast di WebView sungguhan TIDAK bisa dibuktikan dari VM — itu
 * wajib diuji user di HP nyata.
 */
class ExternalLinkRouterTest {

    @Test
    fun httpHttpsStayInWebView() {
        assertEquals(Route.LoadInWebView, ExternalLinkRouter.route("https://muse.ai"))
        assertEquals(Route.LoadInWebView, ExternalLinkRouter.route("http://example.com/a?b=1"))
        assertEquals(Route.LoadInWebView, ExternalLinkRouter.route("HTTPS://MUSE.AI/chat"))
    }

    @Test
    fun whatsappLinkGoesExternal() {
        val url = "whatsapp://hatch-link/?token=bAKbfC5aRG9-_AAQLEwBxeB6KdqK6A_DqJwKFqVloVs"
        val route = ExternalLinkRouter.route(url)
        assertTrue(route is Route.OpenExternal)
        assertEquals(url, (route as Route.OpenExternal).url)
    }

    @Test
    fun telMailtoSmsGoExternal() {
        assertTrue(ExternalLinkRouter.route("tel:+628123456789") is Route.OpenExternal)
        assertTrue(ExternalLinkRouter.route("mailto:a@b.com?subject=Hi") is Route.OpenExternal)
        assertTrue(ExternalLinkRouter.route("sms:+628123456789") is Route.OpenExternal)
        // Skema huruf besar dinormalisasi — tetap eksternal.
        assertTrue(ExternalLinkRouter.route("WHATSAPP://send?text=hi") is Route.OpenExternal)
    }

    @Test
    fun intentUrlWithHttpFallback() {
        val url = "intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;" +
            "S.browser_fallback_url=https%3A%2F%2Fexample.com%2Ffallback;end"
        val route = ExternalLinkRouter.route(url)
        assertTrue(route is Route.OpenIntent)
        route as Route.OpenIntent
        assertEquals(url, route.url)
        assertEquals("https://example.com/fallback", route.fallbackUrl)
    }

    @Test
    fun intentUrlWithoutFallback() {
        val url = "intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;end"
        val route = ExternalLinkRouter.route(url)
        assertTrue(route is Route.OpenIntent)
        assertNull((route as Route.OpenIntent).fallbackUrl)
    }

    @Test
    fun intentUrlWithNonHttpFallbackIsIgnored() {
        val url = "intent://x/#Intent;scheme=x;S.browser_fallback_url=whatsapp://send;end"
        val route = ExternalLinkRouter.route(url)
        assertTrue(route is Route.OpenIntent)
        assertNull((route as Route.OpenIntent).fallbackUrl)
    }

    @Test
    fun emptyOrRelativeUrlsStayInWebView() {
        assertEquals(Route.LoadInWebView, ExternalLinkRouter.route(null))
        assertEquals(Route.LoadInWebView, ExternalLinkRouter.route(""))
        assertEquals(Route.LoadInWebView, ExternalLinkRouter.route("   "))
        assertEquals(Route.LoadInWebView, ExternalLinkRouter.route("/settings"))
        assertEquals(Route.LoadInWebView, ExternalLinkRouter.route("muse.ai"))
        assertEquals(Route.LoadInWebView, ExternalLinkRouter.route("about:blank"))
        assertEquals(Route.LoadInWebView, ExternalLinkRouter.route("blob:https://muse.ai/abc"))
    }

    @Test
    fun javascriptSchemeIsNotLoadedInWebView() {
        // javascript: tidak pernah dimuat di WebView lewat routing ini.
        assertTrue(ExternalLinkRouter.route("javascript:alert(1)") is Route.OpenExternal)
    }

    @Test
    fun schemeOfExposesSchemeOnlyNeverFullUrl() {
        // Negatif: URL lengkap berisi token TIDAK PERNAH bocor —
        // satu-satunya yang boleh dicatat adalah skema (+ host).
        val url = "whatsapp://hatch-link/?token=CONTOH-TOKEN-BUKAN-ASLI"
        assertEquals("whatsapp", ExternalLinkRouter.schemeOf(url))
        assertEquals("tel", ExternalLinkRouter.schemeOf("tel:+628123456789"))
        assertEquals("", ExternalLinkRouter.schemeOf("/settings"))
        assertEquals("", ExternalLinkRouter.schemeOf(""))
    }

    // --- v1.0.35 (bug 4): routing subframe (iframe) ---

    @Test
    fun subframeCustomSchemeIsIntercepted() {
        // Deep-link via iframe tersembunyi (pola umum pemicu skema
        // kustom) harus jadi intent, bukan dimuat di iframe.
        assertTrue(
            ExternalLinkRouter.shouldInterceptSubframe(
                "whatsapp://hatch-link/?token=CONTOH-TOKEN-BUKAN-ASLI",
            ),
        )
        assertTrue(ExternalLinkRouter.shouldInterceptSubframe("tel:+628123456789"))
        assertTrue(ExternalLinkRouter.shouldInterceptSubframe("intent://x/#Intent;scheme=x;end"))
        assertTrue(ExternalLinkRouter.shouldInterceptSubframe("javascript:alert(1)"))
    }

    @Test
    fun subframeHttpStaysInFrame() {
        // http(s)/about:/blob: di iframe tetap dimuat seperti biasa.
        assertFalse(ExternalLinkRouter.shouldInterceptSubframe("https://muse.ai/chat"))
        assertFalse(ExternalLinkRouter.shouldInterceptSubframe("http://example.com/x"))
        assertFalse(ExternalLinkRouter.shouldInterceptSubframe("about:blank"))
        assertFalse(ExternalLinkRouter.shouldInterceptSubframe("blob:https://muse.ai/abc"))
        assertFalse(ExternalLinkRouter.shouldInterceptSubframe("/settings"))
        assertFalse(ExternalLinkRouter.shouldInterceptSubframe(null))
    }
}
