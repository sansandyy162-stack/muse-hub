package com.masdien.musehub.core.native

/**
 * Transport stateless Noise (spesifikasi §5.3 + §10):
 * setelah handshake selesai, tiap pesan dienkripsi dengan kunci
 * transport dan nonce yang dikelola MANUAL oleh pemanggil.
 *
 * Aturan nonce (dipakai juga di ldjx7): send dan receive mulai dari 0
 * dan naik 1 per pesan. [encrypt]/[decrypt] menghitung nonce sendiri;
 * [encryptWithNonce]/[decryptWithNonce] menerima nonce eksplisit
 * (berguna untuk interop test dan untuk framing M3 nanti).
 *
 * Dekripsi yang gagal (tag tidak cocok / nonce salah) melempar
 * [NoiseException] dan TIDAK menaikkan counter receive — pesan yang
 * sama boleh dicoba lagi, dan pesan berikutnya tetap bisa dibaca.
 */
class StatelessTransport internal constructor(
    private val cipherState: CipherState,
) {

    private var sendNonce: Long = 0L
    private var receiveNonce: Long = 0L

    /** Enkripsi satu pesan transport dengan nonce kirim berikutnya (mulai 0). */
    fun encrypt(plaintext: ByteArray): ByteArray {
        val out = cipherState.encryptStateless(sendNonce, plaintext)
        sendNonce = checkedNext(sendNonce)
        return out
    }

    /** Dekripsi satu pesan transport dengan nonce terima berikutnya (mulai 0). */
    fun decrypt(ciphertext: ByteArray): ByteArray {
        val out = cipherState.decryptStateless(receiveNonce, ciphertext)
        receiveNonce = checkedNext(receiveNonce)
        return out
    }

    /** Enkripsi dengan nonce eksplisit (counter internal tidak berubah). */
    fun encryptWithNonce(nonce: Long, plaintext: ByteArray): ByteArray =
        cipherState.encryptStateless(nonce, plaintext)

    /** Dekripsi dengan nonce eksplisit (counter internal tidak berubah). */
    fun decryptWithNonce(nonce: Long, ciphertext: ByteArray): ByteArray =
        cipherState.decryptStateless(nonce, ciphertext)

    /** Nonce kirim berikutnya. */
    fun nextSendNonce(): Long = sendNonce

    /** Nonce terima berikutnya. */
    fun nextReceiveNonce(): Long = receiveNonce

    private fun checkedNext(nonce: Long): Long {
        val next = nonce + 1
        if (next < 0) throw NoiseException("Noise: nonce transport habis")
        return next
    }
}
