package com.masdien.musehub.core.native

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters

/**
 * HKDF-SHA256 (RFC 5869) dengan info kosong, seperti dipakai Noise.
 *
 * Noise memakai HKDF dengan salt = chaining key lama, IKM = materi kunci
 * baru, info = kosong, dan keluaran 64 byte yang dipotong menjadi
 * (chaining key baru, kunci cipher baru) — lihat [SymmetricState.mixKey].
 */
object HkdfSha256 {

    /**
     * Turunkan [outputLength] byte dari [inputKeyMaterial] dengan [salt].
     * Salt kosong (bukan null) diizinkan — Noise memakainya saat
     * inisialisasi (chaining key awal = HASH(protocol_name)).
     */
    fun derive(salt: ByteArray, inputKeyMaterial: ByteArray, outputLength: Int): ByteArray {
        require(outputLength > 0) { "panjang keluaran HKDF harus > 0" }
        val generator = HKDFBytesGenerator(SHA256Digest())
        generator.init(HKDFParameters(inputKeyMaterial, salt, ByteArray(0)))
        val out = ByteArray(outputLength)
        generator.generateBytes(out, 0, outputLength)
        return out
    }
}
