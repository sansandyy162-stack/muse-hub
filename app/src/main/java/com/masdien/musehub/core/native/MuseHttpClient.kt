package com.masdien.musehub.core.native

import com.masdien.musehub.core.proxy.ProxyRuntime
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Abstraksi HTTP minimal untuk REST Muse (M2).
 *
 * Sengaja interface tipis (satu POST) supaya unit test bisa memakai
 * fake tanpa jaringan asli — tidak ada unit test yang boleh memanggil
 * jaringan. Implementasi nyata ([OkHttpMuseHttpClient]) memakai OkHttp.
 *
 * Catatan keamanan: [HttpRequest.headers] boleh berisi Cookie/token.
 * Implementasi dan pemanggil TIDAK BOLEH mencetak header/body ke log.
 */
data class HttpRequest(
    val url: String,
    val headers: Map<String, String>,
    /** Body JSON sebagai string (mis. "{}"). */
    val bodyJson: String,
)

data class HttpResponse(
    val status: Int,
    /** Body mentah; string kosong bila tidak ada body / gagal dibaca. */
    val body: String,
) {
    val isSuccess: Boolean get() = status in 200..299
    val isAuthExpired: Boolean get() = status == 401 || status == 403
}

interface MuseHttpClient {
    /** POST sinkron; lempar [IOException] bila jaringan gagal/timeout. */
    @Throws(IOException::class)
    fun post(request: HttpRequest): HttpResponse
}

/**
 * Header peniru browser untuk setiap request REST Muse — port
 * `muse_headers()` + `CHROME_UA` dari ldjx7 (`protocol_muse.rs` ~
 * baris 92, `protocol_client.rs` baris 7).
 *
 * Nilai dibekukan sama seperti referensi (Chrome 136, platform
 * "macOS") — sengaja TIDAK diubah ke "Android": endpoint ini privat
 * dan header di ldjx7 terbukti dipakai apa adanya. Bila live test
 * menunjukkan Meta menolak/mencurigai nilai ini, itu temuan M4,
 * bukan sesuatu yang ditebak dari sini.
 */
object MuseHeaders {
    const val ORIGIN = "https://muse.ai"
    const val REFERER = "https://muse.ai/"
    const val USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
    const val SEC_CH_UA =
        "\"Chromium\";v=\"136\", \"Google Chrome\";v=\"136\", \"Not.A/Brand\";v=\"99\""

    /** Bangun header lengkap untuk satu request; [cookieHeader] dari [CookieProvider]. */
    fun build(cookieHeader: String): Map<String, String> = linkedMapOf(
        "Cookie" to cookieHeader,
        "Origin" to ORIGIN,
        "Referer" to REFERER,
        "Accept" to "application/json",
        "sec-ch-ua" to SEC_CH_UA,
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"macOS\"",
        "sec-fetch-site" to "same-origin",
        "sec-fetch-mode" to "cors",
        "sec-fetch-dest" to "empty",
        "User-Agent" to USER_AGENT,
    )
}

/** Implementasi [MuseHttpClient] berbasis OkHttp (timeout 15 dtk, ikut ldjx7). */
class OkHttpMuseHttpClient(
    client: OkHttpClient? = null,
) : MuseHttpClient {

    private val client: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        // v1.0.36: REST native WAJIB lewat proxy yang sama dengan
        // WebView bila proxy aktif — kalau tidak, IP asli bocor ke
        // server Muse lewat jalur ini. Selector dinamis: dibaca
        // ulang tiap koneksi, ikut setting terbaru.
        .proxySelector(ProxyRuntime.proxySelector())
        .build()

    override fun post(request: HttpRequest): HttpResponse {
        val body = request.bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType())
        val reqBuilder = Request.Builder().url(request.url).post(body)
        for ((name, value) in request.headers) reqBuilder.header(name, value)
        client.newCall(reqBuilder.build()).execute().use { resp ->
            return HttpResponse(
                status = resp.code,
                body = resp.body?.string().orEmpty(),
            )
        }
    }
}
