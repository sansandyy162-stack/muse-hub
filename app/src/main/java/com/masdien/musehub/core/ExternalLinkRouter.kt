package com.masdien.musehub.core

/**
 * Routing link di WebView akun (v1.0.34, laporan user 12 Des 2026:
 * link whatsapp://hatch-link gagal ERR_UNKNOWN_URL_SCHEME — padahal
 * WhatsApp TERPASANG di HP itu — karena WebView mencoba memuat URL
 * skema kustom di dalam dirinya sendiri, dan WebView Android secara
 * default tidak mengenal skema selain http(s)).
 *
 * Keputusan MURNI (tanpa Context / framework Android) supaya bisa
 * di-unit-test di JVM:
 * - http/https (dan URL tanpa skema / kosong) -> muat di WebView.
 * - intent:// -> lempar intent hasil parseUri; bila tidak bisa
 *   di-resolve dan ada fallback URL http(s), muat fallback di WebView.
 * - skema lain (whatsapp://, tel:, mailto:, sms:, ...) -> lempar
 *   Intent.ACTION_VIEW ke sistem.
 *
 * KEAMANAN LOG: fungsi-fungsi di sini TIDAK PERNAH mencatat URL
 * lengkap — token di query (mis. whatsapp://hatch-link/?token=...)
 * bisa bocor ke log bila URL dicatat utuh. Pemanggil hanya boleh
 * mencatat skema (lihat [schemeOf]).
 */
object ExternalLinkRouter {

    sealed interface Route {
        /** Muat di dalam WebView seperti biasa. */
        data object LoadInWebView : Route

        /** Lempar Intent.ACTION_VIEW dengan Uri ini ke sistem. */
        data class OpenExternal(val url: String) : Route

        /** Lempar intent hasil parseUri URL ini; bila tidak bisa
         * di-resolve dan [fallbackUrl] tidak null, muat fallback
         * (http(s)) di WebView. */
        data class OpenIntent(val url: String, val fallbackUrl: String?) : Route

        /** URL tidak bisa dipahami — jangan lakukan apa pun. */
        data object Ignore : Route
    }

    fun route(rawUrl: String?): Route {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty()) return Route.LoadInWebView
        return when (val scheme = schemeOf(url)) {
            "http", "https" -> Route.LoadInWebView
            // about:/blob: dipakai halaman itu sendiri (iframe /
            // dokumen kosong) — biarkan WebView yang menangani.
            "about", "blob" -> Route.LoadInWebView
            "intent" -> Route.OpenIntent(url, intentFallbackUrl(url))
            "" -> Route.LoadInWebView
            else -> Route.OpenExternal(url)
        }
    }

    /**
     * v1.0.35 (bug 4): true bila navigasi SUBFRAME (iframe) URL ini
     * harus dicegat — skema non-http(s) di iframe (mis. iframe
     * tersembunyi pemicu deep-link `whatsapp://hatch-link`) tidak
     * boleh dimuat WebView; lempar intent ke aplikasi yang tepat.
     * http(s) / about: / blob: / tanpa skema tetap dimuat di iframe
     * seperti biasa.
     */
    fun shouldInterceptSubframe(url: String?): Boolean = route(url) != Route.LoadInWebView

    /** Skema huruf-kecil, atau "" bila tidak ada skema yang valid. */
    fun schemeOf(url: String): String {        val colon = url.indexOf(':')
        if (colon <= 0) return ""
        val raw = url.substring(0, colon)
        if (!raw.first().isLetter()) return ""
        if (!raw.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return ""
        return raw.lowercase()
    }

    /**
     * Ambil S.browser_fallback_url dari URI
     * intent://...#Intent;...;S.browser_fallback_url=<url>;...;end.
     * Hanya http(s) yang diterima; nilai persen-encode di-decode bila
     * mengandung '%'. Mengembalikan null bila tidak ada / tidak valid.
     */
    fun intentFallbackUrl(url: String): String? {
        val marker = "#Intent;"
        val start = url.indexOf(marker)
        if (start < 0) return null
        val tail = url.substring(start + marker.length)
        val key = "S.browser_fallback_url="
        val k = tail.indexOf(key)
        if (k < 0) return null
        val raw = tail.substring(k + key.length).substringBefore(';')
        if (raw.isEmpty()) return null
        val decoded = if ('%' in raw) {
            runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrNull() ?: raw
        } else {
            raw
        }
        val lower = decoded.lowercase()
        return if (lower.startsWith("http://") || lower.startsWith("https://")) decoded else null
    }
}
