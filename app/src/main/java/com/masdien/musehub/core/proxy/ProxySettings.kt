package com.masdien.musehub.core.proxy

/**
 * Setting proxy global Muse Hub (v1.0.36) — SATU proxy untuk semua
 * akun, tujuan user: GANTI LOKASI IP (bukan misahin IP antar akun).
 * Proxy-nya milik user sendiri (server sendiri, lihat
 * `docs/proxy-server-setup.md`); aplikasi TIDAK menyediakan proxy dan
 * TIDAK PERNAH meng-hardcode alamat/kredensial apa pun.
 *
 * Default [enabled] = false → perilaku aplikasi persis seperti
 * sebelum fitur ini ada (koneksi langsung, tanpa proxy).
 *
 * File ini logika murni (tanpa Android) supaya validasi + redaksi
 * bisa di-unit-test di JVM. Penyimpanan ada di [ProxySettingsStore],
 * runtime per proses di [ProxyRuntime], penerus lokal di
 * [LocalProxyForwarder].
 */
data class ProxySettings(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = DEFAULT_PORT,
    val username: String = "",
    val password: String = "",
) {
    /** True bila kredensial auth diisi (username tidak kosong). */
    val hasAuth: Boolean get() = username.isNotEmpty()

    /**
     * True bila proxy aktif DAN konfigurasi valid — satu-satunya
     * keadaan di mana lalu lintas boleh diarahkan ke proxy.
     * Aktif tapi tidak valid = TIDAK usable; pemanggil wajib
     * memperlakukannya sebagai error terlihat, BUKAN diam-diam
     * koneksi langsung (IP asli bocor tanpa user tahu).
     */
    val isUsable: Boolean get() = enabled && validationErrors().isEmpty()

    /**
     * Daftar kesalahan validasi (kosong = valid). Hanya relevan
     * saat [enabled]; saat nonaktif, isi field apa pun diterima
     * (user boleh menyimpan draf konfigurasi tanpa mengaktifkan).
     */
    fun validationErrors(): List<String> {
        if (!enabled) return emptyList()
        val errors = mutableListOf<String>()
        val h = host.trim()
        when {
            h.isEmpty() -> errors += "Host proxy kosong."
            h.contains("://") -> errors +=
                "Host jangan pakai skema (tulis alamatnya saja, mis. 203.0.113.10 atau proxy.contoh.com)."
            h.any { it.isWhitespace() } -> errors += "Host tidak boleh mengandung spasi."
            h.contains('/') || h.contains('@') || h.contains(':') -> errors +=
                "Host tidak valid — tulis host/IP saja, port di kolom port."
        }
        if (port !in 1..65535) {
            errors += "Port harus antara 1–65535."
        }
        if (username.isEmpty() && password.isNotEmpty()) {
            errors += "Password diisi tapi username kosong."
        }
        return errors
    }

    /**
     * Sidik jari konfigurasi untuk deteksi perubahan (restart
     * penerus lokal / pasang ulang override WebView). SENGAJA tidak
     * memuat password mentah — hanya penanda ada/tidaknya auth dan
     * panjangnya, cukup untuk membedakan "berubah" vs "sama" tanpa
     * menyebar kredensial ke perbandingan/log. Konsekuensi: ganti
     * password dengan password lain yang panjangnya sama tidak
     * terdeteksi sebagai perubahan — diterima, karena simpan setting
     * selalu memicu pasang ulang eksplisit dari UI/broadcast.
     */
    fun fingerprint(): String =
        "$enabled|${host.trim().lowercase()}|$port|$username|${if (hasAuth) password.length else 0}"

    /**
     * Ringkasan aman untuk log/diagnostik: host:port + ada auth
     * atau tidak. Password TIDAK PERNAH ikut, username juga tidak
     * (kredensial user, bukan bahan log).
     */
    fun redactedSummary(): String =
        if (!enabled) {
            "proxy nonaktif"
        } else {
            "proxy ${host.trim()}:$port (auth: ${if (hasAuth) "ya" else "tidak"})"
        }

    // toString bawaan data class akan mencetak password — timpa
    // supaya tidak ada jalur log/diagnostik yang membocorkannya.
    override fun toString(): String = "ProxySettings(${redactedSummary()})"

    companion object {
        /** Port bawaan tinyproxy — hanya nilai awal kolom port di UI. */
        const val DEFAULT_PORT = 8888

        val DISABLED = ProxySettings()
    }
}
