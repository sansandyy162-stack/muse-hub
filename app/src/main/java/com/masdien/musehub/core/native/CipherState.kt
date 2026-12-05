package com.masdien.musehub.core.native

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.nio.ByteBuffer

/**
 * CipherState Noise (spesifikasi §5.1) untuk AES-256-GCM.
 *
 * Satu CipherState memegang satu kunci dan satu counter nonce yang
 * naik 1 setiap kali enkripsi/dekripsi BERHASIL. Dekripsi yang gagal
 * (tag tidak cocok) TIDAK menaikkan counter — sesuai spesifikasi,
 * supaya pesan yang sama bisa dicoba lagi dengan state yang utuh.
 *
 * Nonce AESGCM (§10.4): 12 byte = 4 byte nol + 8 byte BIG-endian
 * counter. PERHATIAN: berbeda dengan ChaChaPoly (§10.3) yang memakai
 * little-endian — tertukar di sini membuat pesan nonce >= 1 gagal
 * (nonce 0 lolos karena kedua encoding identik untuk nol).
 */
class CipherState {

    private var key: ByteArray? = null
    private var nonce: Long = 0L

    /** True bila kunci sudah diset (setelah [initializeKey]). */
    fun hasKey(): Boolean = key != null

    /**
     * Set kunci baru dan reset counter nonce ke 0.
     * Dipanggil oleh [SymmetricState.mixKey] setiap kali kunci berganti.
     */
    fun initializeKey(newKey: ByteArray) {
        require(newKey.size == 32) { "kunci AES-256-GCM harus 32 byte" }
        key = newKey.copyOf()
        nonce = 0L
    }

    /**
     * ENCRYPT(k, n++, ad, plaintext) — bila belum ada kunci, plaintext
     * dikembalikan apa adanya (sesuai spesifikasi §5.1).
     */
    fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray {
        val k = key ?: return plaintext.copyOf()
        val out = aesGcmCrypt(k, nonceBytes(nonce), ad, plaintext, forEncryption = true)
        nonce = nonceChecked(nonce + 1)
        return out
    }

    /**
     * DECRYPT(k, n++, ad, ciphertext) — bila belum ada kunci, ciphertext
     * dikembalikan apa adanya. Tag tidak cocok → [NoiseException];
     * counter TIDAK naik.
     */
    fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray {
        val k = key ?: return ciphertext.copyOf()
        val out = aesGcmCrypt(k, nonceBytes(nonce), ad, ciphertext, forEncryption = false)
        nonce = nonceChecked(nonce + 1)
        return out
    }

    /**
     * Enkripsi stateless (transport): nonce diberikan eksplisit oleh
     * pemanggil, AD kosong. Dipakai [StatelessTransport].
     */
    fun encryptStateless(nonceValue: Long, plaintext: ByteArray): ByteArray {
        val k = key ?: return plaintext.copyOf()
        return aesGcmCrypt(k, nonceBytes(nonceValue), ByteArray(0), plaintext, forEncryption = true)
    }

    /**
     * Dekripsi stateless: nonce eksplisit, AD kosong.
     * Tag tidak cocok → [NoiseException], tanpa plaintext palsu.
     */
    fun decryptStateless(nonceValue: Long, ciphertext: ByteArray): ByteArray {
        val k = key ?: return ciphertext.copyOf()
        return aesGcmCrypt(k, nonceBytes(nonceValue), ByteArray(0), ciphertext, forEncryption = false)
    }

    /** Counter nonce saat ini (berguna untuk diagnostik; bukan secret). */
    fun currentNonce(): Long = nonce

    private fun nonceChecked(next: Long): Long {
        if (next < 0) throw NoiseException("Noise: nonce AESGCM habis")
        return next
    }

    companion object {
        /** 4 byte nol + 8 byte BIG-endian counter (§10.4). */
        fun nonceBytes(nonceValue: Long): ByteArray =
            ByteBuffer.allocate(12).putInt(0).putLong(nonceValue).array()

        private fun aesGcmCrypt(
            key: ByteArray,
            nonce12: ByteArray,
            aad: ByteArray,
            input: ByteArray,
            forEncryption: Boolean,
        ): ByteArray {
            // Ciphertext harus memuat minimal tag 16 byte; lebih pendek
            // dari itu langsung ditolak sebelum menyentuh BouncyCastle.
            if (!forEncryption && input.size < 16) {
                throw NoiseException("Noise: ciphertext terlalu pendek (${input.size} byte)")
            }
            val cipher = GCMBlockCipher(AESEngine())
            cipher.init(forEncryption, AEADParameters(KeyParameter(key), 128, nonce12, aad))
            val out = ByteArray(cipher.getOutputSize(input.size))
            val len = cipher.processBytes(input, 0, input.size, out, 0)
            val finalLen = try {
                cipher.doFinal(out, len)
            } catch (e: InvalidCipherTextException) {
                throw NoiseException("Noise: gagal verifikasi tag AEAD", e)
            }
            return out.copyOf(len + finalLen)
        }
    }
}
