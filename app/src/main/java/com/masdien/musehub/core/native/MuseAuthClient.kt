package com.masdien.musehub.core.native

import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Jam yang bisa disuntik — supaya test cache bisa memajukan waktu
 * tanpa menunggu 240 detik sungguhan.
 */
interface MuseClock {
    fun nowMillis(): Long
}

/**
 * Pengamat sub-langkah `fetchGatewayCreds` untuk diagnostik M4.
 * Semua durasi dalam milidetik (jam [MuseClock] klien).
 * Dipakai [NativeDiagnosticRunner] untuk menampilkan vmType mana yang
 * berhasil + durasi wake/lease/token/notary — M2 sendiri tidak
 * butuh ini (hasilnya tetap satu [NativeOutcome]).
 * Default null = tidak ada pengamatan.
 */
interface MuseAuthListener {
    /** Wake selesai — `succeeded` false bila request gagal/timeout. */
    fun onWake(durationMs: Long, succeeded: Boolean)

    /** Satu percobaan lease-vm selesai — `assigned` true bila `assigned`. */
    fun onLeaseAttempt(vmType: String, durationMs: Long, assigned: Boolean)

    /** Token selesai — `hasNotary` true bila /token memberi notary. */
    fun onToken(durationMs: Long, hasNotary: Boolean)

    /** Notary cadangan selesai — `found` true bila notary ditemukan. */
    fun onNotaryFallback(durationMs: Long, found: Boolean)
}

/** Jam sistem nyata (produksi). */
object SystemMuseClock : MuseClock {
    override fun nowMillis(): Long = System.currentTimeMillis()
}

/**
 * Auth flow REST Muse (M2) — port `auth_check()` + `fetch_gateway_creds()`
 * + `get_cached_or_fetch_creds()` dari ldjx7 (`protocol_muse.rs`).
 *
 * Urutan `fetchGatewayCreds` (persis ldjx7 §3):
 * 1. `POST /api/hatch/vm/wake` `{"retry_count": 0}` — fire-and-forget,
 *    hasilnya diabaikan (termasuk bila gagal).
 * 2. `POST /api/hatch/lease-vm` `{"vmType": "standard"}` lalu
 *    `{"vmType": "hatch_vm"}` — berhenti di yang pertama `assigned`.
 * 3. `POST /api/hatch/token` `{"vmAddress": gatewayUrl, "vmName": vmName}`.
 * 4. Cadangan (hanya bila /token tidak memberi notary):
 *    `POST /api/hatch/noise-notary-token` `{"vmName": vmName}`.
 * 5. Bila notary diawali `delegation.` → CVM → [NativeOutcome.FallbackWebView].
 *
 * Aturan hasil: 401/403 di langkah mana pun → NeedsAuth; gagal sewa
 * VM / token kosong / error jaringan / body bukan JSON → FallbackWebView.
 *
 * Cache: kredensial di-cache [CREDS_CACHE_TTL_MS] (240 dtk, ikut
 * ldjx7); kunci = SHA-256 hex dari (cookie + "|" + proxyUrl).
 * **Proxy TIDAK dipakai di M2** — tidak ada konfigurasi proxy per
 * akun di Muse Hub saat ini, jadi bagian proxy kunci selalu string
 * kosong. Bila proxy per akun ditambahkan nanti, kunci harus memakai
 * URL proxy itu (seperti ldjx7) supaya dua akun berproxy beda tidak
 * saling memakai cache.
 *
 * TIDAK ADA log berisi cookie/token di file ini. [MuseHttpClient]
 * dipanggil sinkron — pemanggil WAJIB menjalankannya di luar main
 * thread (mis. `Dispatchers.IO`).
 */
class MuseAuthClient(
    private val http: MuseHttpClient,
    private val clock: MuseClock = SystemMuseClock,
) {

    companion object {
        const val MUSE_ORIGIN = "https://muse.ai"

        /** TTL cache kredensial gateway: 240 detik (ldjx7 `CREDS_CACHE_TTL`). */
        const val CREDS_CACHE_TTL_MS = 240_000L

        /** Prefix notary yang menandai Confidential VM (jalan buntu). */
        const val CVM_NOTARY_PREFIX = "delegation."

        private val VM_TYPES = listOf("standard", "hatch_vm")
    }

    private data class CachedCreds(val creds: MuseGatewayCreds, val expiresAtMs: Long)

    // Cache per kunci cookie (satu akun = satu kunci).
    //
    // v1.0.15 — HARUS ConcurrentHashMap: sejak round paralel v1.0.13,
    // SATU instance MuseAuthClient dipakai BERSAMA oleh semua thread
    // giliran (satu NativeRelayMemberSender per engine, satu thread
    // per anggota). HashMap biasa yang dibaca/ditulis 3 thread
    // bersamaan bisa rusak internal / melempar
    // ConcurrentModificationException — kandidat penyebab crash live
    // saat siaran paralel (banner CrashLog, room "Muse Hub", 6 Des
    // 13:41 WIB). ConcurrentHashMap membuat get/put/remove aman;
    // check-then-fetch tetap racy tapi tidak berbahaya (paling buruk
    // dua thread fetch kredensial yang sama, hasilnya identik).
    private val cache = ConcurrentHashMap<String, CachedCreds>()

    /**
     * Pengamat sub-langkah (M4, diagnostik saja). Ditulis/dibersihkan
     * oleh [NativeDiagnosticRunner] selama satu kali jalan tes,
     * di thread yang sama — bukan untuk dipakai dari dua thread
     * sekaligus. Nilai listener tidak pernah berisi secret.
     */
    var listener: MuseAuthListener? = null

    /**
     * Apakah kredensial untuk cookie ini masih ada di cache 240 dtk
     * (M4: tampilkan "dari cache" vs fetch baru). Tidak menyentuh
     * jaringan; false bila tidak ada entri / sudah kedaluwarsa.
     */
    fun isCredsCached(cookieHeader: String): Boolean {
        val cached = cache[cacheKey(cookieHeader)] ?: return false
        return clock.nowMillis() < cached.expiresAtMs
    }

    /** Kunci cache = SHA-256 hex (cookie + "|" + proxyUrl). Proxy kosong di M2. */
    fun cacheKey(cookieHeader: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(cookieHeader.toByteArray(Charsets.UTF_8))
        digest.update("|".toByteArray(Charsets.UTF_8))
        digest.update(ByteArray(0)) // proxy URL — tidak dipakai di M2
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun post(url: String, cookieHeader: String, bodyJson: String): HttpResponse =
        http.post(HttpRequest(url, MuseHeaders.build(cookieHeader), bodyJson))

    /**
     * `POST /api/auth/check`, body `{}`.
     * Cookie kosong → NeedsAuth (tanpa request). `{"ok": true}` → Ok(true);
     * JSON valid tapi `ok != true` → NeedsAuth; bukan JSON → FallbackWebView.
     */
    fun authCheck(cookieHeader: String): NativeOutcome<Boolean> {
        if (cookieHeader.isBlank()) {
            return NativeOutcome.NeedsAuth("Cookie sesi Muse kosong — login ulang di WebView")
        }
        val resp = try {
            post("$MUSE_ORIGIN/api/auth/check", cookieHeader, "{}")
        } catch (e: IOException) {
            return NativeOutcome.FallbackWebView("Permintaan auth_check gagal (jaringan)")
        }
        if (resp.isAuthExpired) {
            return NativeOutcome.NeedsAuth("Sesi Muse kedaluwarsa (HTTP ${resp.status})")
        }
        return when (val ok = MuseGatewayParsing.parseAuthCheck(resp.body)) {
            true -> NativeOutcome.Ok(true)
            false -> NativeOutcome.NeedsAuth("Sesi Muse tidak login (ok != true)")
            null -> NativeOutcome.FallbackWebView("Respons auth_check bukan JSON")
        }
    }

    /**
     * Gateway creds lengkap (wake → lease-vm → token → notary cadangan),
     * dengan cache 240 detik. [forceRefresh] melewati cache.
     * Cookie kosong → NeedsAuth (tanpa request).
     */
    fun fetchGatewayCreds(
        cookieHeader: String,
        forceRefresh: Boolean = false,
    ): NativeOutcome<MuseGatewayCreds> {
        if (cookieHeader.isBlank()) {
            return NativeOutcome.NeedsAuth("Cookie sesi Muse kosong — login ulang di WebView")
        }
        val key = cacheKey(cookieHeader)
        if (!forceRefresh) {
            val cached = cache[key]
            if (cached != null) {
                if (clock.nowMillis() < cached.expiresAtMs) {
                    return NativeOutcome.Ok(cached.creds)
                }
                cache.remove(key)
            }
        }
        val result = fetchGatewayCredsUncached(cookieHeader)
        if (result is NativeOutcome.Ok) {
            cache[key] = CachedCreds(result.data, clock.nowMillis() + CREDS_CACHE_TTL_MS)
            // Batas ukuran: buang SATU entri sembarang bila kebablasan
            // (bukan clear() menyeluruh — di bawah konkurensi, clear()
            // sambil thread lain membaca bisa membuang entri yang baru
            // saja ditulis; dan dengan ≤10 akun batas ini praktis
            // tidak pernah tercapai).
            if (cache.size > 64) {
                cache.keys.firstOrNull()?.let { cache.remove(it) }
            }
        }
        return result
    }

    private fun fetchGatewayCredsUncached(cookieHeader: String): NativeOutcome<MuseGatewayCreds> {
        // 1. Wake — fire-and-forget: segala hasil (termasuk gagal) diabaikan.
        val wakeStart = clock.nowMillis()
        var wakeOk = false
        try {
            post("$MUSE_ORIGIN/api/hatch/vm/wake", cookieHeader, "{\"retry_count\": 0}")
            wakeOk = true
        } catch (e: IOException) {
            // Diabaikan, ikut ldjx7.
        }
        listener?.onWake(clock.nowMillis() - wakeStart, wakeOk)

        // 2. Lease VM — coba "standard" lalu "hatch_vm".
        var leased: MuseGatewayParsing.LeaseResult? = null
        for (vmType in VM_TYPES) {
            val leaseStart = clock.nowMillis()
            val resp = try {
                post("$MUSE_ORIGIN/api/hatch/lease-vm", cookieHeader, "{\"vmType\": \"$vmType\"}")
            } catch (e: IOException) {
                listener?.onLeaseAttempt(vmType, clock.nowMillis() - leaseStart, false)
                return NativeOutcome.FallbackWebView("Permintaan lease-vm gagal (jaringan)")
            }
            if (resp.isAuthExpired) {
                listener?.onLeaseAttempt(vmType, clock.nowMillis() - leaseStart, false)
                return NativeOutcome.NeedsAuth("Sesi Muse kedaluwarsa (HTTP ${resp.status})")
            }
            if (!resp.isSuccess) {
                listener?.onLeaseAttempt(vmType, clock.nowMillis() - leaseStart, false)
                continue
            }
            val parsed = MuseGatewayParsing.parseLeaseVm(resp.body)
            listener?.onLeaseAttempt(vmType, clock.nowMillis() - leaseStart, parsed != null)
            if (parsed != null) {
                leased = parsed
                break
            }
        }
        val (vmId, vmName, gatewayUrl) = leased
            ?: return NativeOutcome.FallbackWebView("VM Muse tidak ter-assign — beralih ke WebView")

        // 3. Token.
        val tokenStart = clock.nowMillis()
        val tokResp = try {
            val body = JSONObjectBuilder()
                .put("vmAddress", gatewayUrl)
                .put("vmName", vmName)
                .build()
            post("$MUSE_ORIGIN/api/hatch/token", cookieHeader, body)
        } catch (e: IOException) {
            listener?.onToken(clock.nowMillis() - tokenStart, false)
            return NativeOutcome.FallbackWebView("Permintaan token gateway gagal (jaringan)")
        }
        if (tokResp.isAuthExpired) {
            listener?.onToken(clock.nowMillis() - tokenStart, false)
            return NativeOutcome.NeedsAuth("Sesi Muse kedaluwarsa (HTTP ${tokResp.status})")
        }
        val token = MuseGatewayParsing.parseToken(tokResp.body)
        listener?.onToken(clock.nowMillis() - tokenStart, token?.notaryToken != null)
        if (token == null) {
            return NativeOutcome.FallbackWebView("Token gateway kosong / respons bukan JSON")
        }

        // 4. Notary cadangan — hanya bila /token tidak memberikannya.
        //    Kegagalan di sini diabaikan (ldjx7): notary boleh tetap null.
        var notaryToken = token.notaryToken
        if (notaryToken == null) {
            val notaryStart = clock.nowMillis()
            try {
                val nrResp = post(
                    "$MUSE_ORIGIN/api/hatch/noise-notary-token",
                    cookieHeader,
                    JSONObjectBuilder().put("vmName", vmName).build(),
                )
                if (!nrResp.isAuthExpired) {
                    notaryToken = MuseGatewayParsing.parseNotaryToken(nrResp.body)
                    listener?.onNotaryFallback(clock.nowMillis() - notaryStart, notaryToken != null)
                } else {
                    listener?.onNotaryFallback(clock.nowMillis() - notaryStart, false)
                    return NativeOutcome.NeedsAuth("Sesi Muse kedaluwarsa (HTTP ${nrResp.status})")
                }
            } catch (e: IOException) {
                listener?.onNotaryFallback(clock.nowMillis() - notaryStart, false)
                // Diabaikan — notary opsional.
            }
        }

        // 5. CVM = jalan buntu.
        if (MuseGatewayParsing.isConfidentialVm(notaryToken)) {
            return NativeOutcome.FallbackWebView(
                "Confidential VM (CVM) butuh pembuktian WebView — beralih ke WebView",
            )
        }

        return NativeOutcome.Ok(
            MuseGatewayCreds(
                vmId = vmId,
                gatewayUrl = gatewayUrl,
                authToken = token.authToken,
                notaryToken = notaryToken,
            ),
        )
    }
}

/**
 * Pembangun JSON kecil di atas org.json — menghindari string JSON
 * rakitan manual untuk body yang berisi nilai dinamis (gatewayUrl /
 * vmName bisa berisi karakter yang perlu di-escape).
 */
internal class JSONObjectBuilder {
    private val json = org.json.JSONObject()

    fun put(name: String, value: String): JSONObjectBuilder {
        json.put(name, value)
        return this
    }

    fun build(): String = json.toString()
}
