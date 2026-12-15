package com.masdien.musehub.core.proxy

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * Tes IP keluar (v1.0.36) — tombol "Tes IP keluar" di Setting.
 *
 * Tes memakai jalur yang SAMA PERSIS dengan aplikasi: bila proxy
 * aktif di form, request dikirim lewat [LocalProxyForwarder]
 * sementara dengan konfigurasi form itu (jadi yang dites adalah
 * yang akan dipakai, termasuk autentikasinya). Bila proxy nonaktif,
 * request langsung dan hasilnya dilabeli jelas sebagai tanpa proxy
 * — berguna untuk membandingkan IP sebelum/sesudah.
 *
 * Endpoint echo IP: ipapi.co (IP + kota + negara), cadangan
 * api.ipify.org (IP saja). Panggil dari thread latar — fungsi ini
 * sinkron dan melakukan jaringan.
 */
object ProxyTester {

    sealed class Result {
        /** [location] mis. "Singapore, Singapore"; null bila endpoint tidak memberi. */
        data class Success(
            val ip: String,
            val location: String?,
            val viaProxy: Boolean,
        ) : Result()

        data class Failure(val reason: String) : Result()
    }

    private const val TIMEOUT_MS = 15_000
    private const val USER_AGENT = "MuseHub/1.0.36 (proxy test)"

    /**
     * Jalankan tes untuk [settings] (nilai form Setting, belum
     * tentu tersimpan). Sinkron — panggil dari thread latar.
     */
    fun test(settings: ProxySettings): Result {
        if (!settings.enabled) {
            return fetchIpEcho(proxy = null, viaProxy = false)
        }
        val errors = settings.validationErrors()
        if (errors.isNotEmpty()) {
            return Result.Failure(errors.joinToString(" "))
        }
        val forwarder = LocalProxyForwarder(settings)
        return try {
            val port = forwarder.start()
            val proxy = Proxy(
                Proxy.Type.HTTP,
                InetSocketAddress("127.0.0.1", port),
            )
            fetchIpEcho(proxy = proxy, viaProxy = true)
        } catch (e: IOException) {
            Result.Failure("Penerus proxy lokal gagal jalan: ${e.message}")
        } finally {
            forwarder.stop()
        }
    }

    private fun fetchIpEcho(proxy: Proxy?, viaProxy: Boolean): Result {
        // Utama: ipapi.co (ada lokasi). Cadangan: ipify (IP saja).
        val primary = fetchJson("https://ipapi.co/json/", proxy)
        if (primary != null) {
            parseIpApi(primary)?.let { (ip, location) ->
                return Result.Success(ip, location, viaProxy)
            }
        }
        val fallback = fetchJson("https://api.ipify.org?format=json", proxy)
        if (fallback != null) {
            parseIpify(fallback)?.let { ip ->
                return Result.Success(ip, null, viaProxy)
            }
        }
        return Result.Failure(
            if (viaProxy) {
                "Tes lewat proxy gagal — proxy tidak terjangkau, " +
                    "menolak autentikasi, atau tidak bisa keluar ke internet. " +
                    "Periksa server proxy dan host/port/username/password."
            } else {
                "Tes tanpa proxy gagal — periksa koneksi internet."
            },
        )
    }

    /** GET JSON; null untuk segala kegagalan (termasuk HTTP non-2xx). */
    private fun fetchJson(url: String, proxy: Proxy?): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (if (proxy != null) {
                URL(url).openConnection(proxy)
            } else {
                URL(url).openConnection()
            } as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader().use { it.readText() }
        } catch (e: IOException) {
            null
        } finally {
            try {
                connection?.disconnect()
            } catch (e: Exception) {
                // Abaikan.
            }
        }
    }

    // ------------------------------------------------------------------
    // Parse respons — fungsi murni, bisa di-unit-test.
    // ------------------------------------------------------------------

    /** Parse ipapi.co → (ip, "Kota, Negara"?) ; null bila tidak ada IP. */
    fun parseIpApi(json: String): Pair<String, String?>? = try {
        val obj = JSONObject(json)
        val ip = obj.optString("ip", "").trim()
        if (ip.isEmpty()) {
            null
        } else {
            val city = obj.optString("city", "").trim()
            val country = obj.optString("country_name", "").trim()
            val location = listOf(city, country)
                .filter { it.isNotEmpty() }
                .joinToString(", ")
                .ifEmpty { null }
            ip to location
        }
    } catch (e: Exception) {
        null
    }

    /** Parse api.ipify.org → ip; null bila tidak ada. */
    fun parseIpify(json: String): String? = try {
        JSONObject(json).optString("ip", "").trim().ifEmpty { null }
    } catch (e: Exception) {
        null
    }
}
