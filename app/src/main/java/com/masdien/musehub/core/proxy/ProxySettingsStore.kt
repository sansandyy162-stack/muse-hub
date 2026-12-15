package com.masdien.musehub.core.proxy

import android.content.Context
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.masdien.musehub.core.store.AtomicJsonStore
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Penyimpanan setting proxy (v1.0.36) — file JSON di `filesDir`
 * lewat [AtomicJsonStore], pola yang sama dengan DashboardStore:
 * terlihat semua proses (utama + tiap `:acc_*`), dibaca segar dari
 * disk tiap kali. SharedPreferences TIDAK dipakai (di-cache per
 * proses, tidak bisa diandalkan lintas proses).
 *
 * Password TIDAK disimpan mentah: dienkripsi AES-GCM dengan kunci
 * AndroidKeyStore (alias [KEY_ALIAS], per-UID aplikasi — bisa
 * diakses semua proses aplikasi ini) dan disimpan sebagai
 * `base64(iv):base64(ciphertext)`. Password juga tidak pernah
 * dicatat ke log/diagnostik di mana pun.
 *
 * Sesudah simpan, broadcast [ACTION_PROXY_CHANGED] dikirim supaya
 * tab akun yang sedang terbuka bisa memasang ulang override /
 * memberi tahu user. Receiver-nya RECEIVER_NOT_EXPORTED.
 */
object ProxySettingsStore {

    const val ACTION_PROXY_CHANGED = "com.masdien.musehub.PROXY_CHANGED"

    private const val DIR = "proxy"
    private const val FILE_NAME = "settings.json"
    private const val KEY_ALIAS = "muse_hub_proxy_password"

    /** Baca setting tersimpan; default nonaktif bila belum ada/rusak. */
    fun load(context: Context): ProxySettings {
        val raw = AtomicJsonStore.read(AtomicJsonStore.file(context, DIR, FILE_NAME))
            ?: return ProxySettings.DISABLED
        val decoded = decode(raw) ?: return ProxySettings.DISABLED
        val password = if (decoded.passwordEnc.isEmpty()) {
            ""
        } else {
            decryptPassword(decoded.passwordEnc) ?: ""
        }
        return decoded.settings.copy(password = password)
    }

    /**
     * Simpan setting + broadcast perubahan. Return false bila tulis
     * file gagal. Password kosong disimpan sebagai string kosong
     * (tidak ada ciphertext).
     */
    fun save(context: Context, settings: ProxySettings): Boolean {
        val passwordEnc = if (settings.password.isEmpty()) {
            ""
        } else {
            encryptPassword(settings.password) ?: return false
        }
        val ok = AtomicJsonStore.writeAtomic(
            AtomicJsonStore.file(context, DIR, FILE_NAME),
            encode(settings, passwordEnc),
        )
        if (ok) {
            context.sendBroadcast(
                Intent(ACTION_PROXY_CHANGED).setPackage(context.packageName),
            )
        }
        return ok
    }

    // ------------------------------------------------------------------
    // Encode/decode JSON — fungsi murni (password sudah terenkripsi
    // saat masuk ke sini), bisa di-unit-test di JVM.
    // ------------------------------------------------------------------

    /** Hasil decode: setting tanpa password + ciphertext password. */
    class Decoded(val settings: ProxySettings, val passwordEnc: String)

    fun encode(settings: ProxySettings, passwordEnc: String): String =
        JSONObject().apply {
            put("enabled", settings.enabled)
            put("host", settings.host.trim())
            put("port", settings.port)
            put("username", settings.username)
            put("passwordEnc", passwordEnc)
        }.toString()

    fun decode(raw: String): Decoded? = try {
        val json = JSONObject(raw)
        Decoded(
            settings = ProxySettings(
                enabled = json.optBoolean("enabled", false),
                host = json.optString("host", ""),
                port = json.optInt("port", ProxySettings.DEFAULT_PORT),
                username = json.optString("username", ""),
                password = "",
            ),
            passwordEnc = json.optString("passwordEnc", ""),
        )
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------
    // Enkripsi password — AndroidKeyStore AES-GCM.
    // ------------------------------------------------------------------

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore",
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    /** Enkripsi → "base64(iv):base64(ciphertext)"; null bila gagal. */
    private fun encryptPassword(password: String): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    } catch (e: Exception) {
        null
    }

    /** Dekripsi; null bila kunci/ciphertext tidak bisa dipakai. */
    private fun decryptPassword(encoded: String): String? = try {
        val parts = encoded.split(":", limit = 2)
        if (parts.size != 2) {
            null
        } else {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(128, iv),
            )
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }
    } catch (e: Exception) {
        null
    }
}
