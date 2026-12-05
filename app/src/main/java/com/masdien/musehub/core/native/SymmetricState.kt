package com.masdien.musehub.core.native

import java.security.MessageDigest

/**
 * SymmetricState Noise (spesifikasi §5.2) untuk
 * Noise_XX_25519_AESGCM_SHA256.
 *
 * Memegang chaining key (ck), handshake hash (h), dan satu
 * [CipherState]. Semua transisi mengikuti spesifikasi:
 * - MixKey: ck, k = HKDF(ck, ikm, 2) — keluaran 64 byte dipotong
 *   menjadi ck baru (32 byte pertama) dan kunci cipher baru.
 * - MixHash: h = HASH(h || data).
 * - EncryptAndHash / DecryptAndHash: enkripsi/dekripsi dengan AD = h,
 *   lalu MixHash(ciphertext).
 * - Split: dua CipherState baru dari HKDF(ck, "", 2).
 *
 * MixKeyAndHash TIDAK ada di sini — pola XX tidak memakainya
 * (hanya pola ber-PSK yang memakai); ditambahkan bila nanti dibutuhkan.
 */
class SymmetricState(protocolName: String) {

    private val cipherState = CipherState()

    /** Chaining key — awalnya nama protokol di-padding nol (atau HASH-nya bila > 32 byte). */
    private var ck: ByteArray

    /** Handshake hash — awalnya sama dengan ck. */
    private var h: ByteArray

    init {
        // §5.2 InitializeSymmetric: bila nama protokol ≤ HASHLEN (32),
        // h = nama + byte nol sampai 32 byte — BUKAN HASH(nama). Hash
        // hanya dipakai bila nama LEBIH PANJANG dari HASHLEN.
        // "Noise_XX_25519_AESGCM_SHA256" = 29 byte → di-padding nol.
        // Versi lama di sini memakai SHA-256(nama): kedua sisi tetap
        // cocok satu sama lain (round-trip lolos) tapi semua byte mutlak
        // menyimpang dari spesifikasi → vektor resmi gagal.
        val nameBytes = protocolName.toByteArray(Charsets.UTF_8)
        val initial = if (nameBytes.size <= 32) {
            nameBytes + ByteArray(32 - nameBytes.size)
        } else {
            MessageDigest.getInstance("SHA-256").digest(nameBytes)
        }
        ck = initial.copyOf()
        h = initial.copyOf()
    }

    /** MixKey(ikm): ck, k = HKDF(ck, ikm, 2). */
    fun mixKey(inputKeyMaterial: ByteArray) {
        val output = HkdfSha256.derive(ck, inputKeyMaterial, 64)
        ck = output.copyOfRange(0, 32)
        val tempKey = output.copyOfRange(32, 64)
        cipherState.initializeKey(tempKey)
    }

    /** MixHash(data): h = HASH(h || data). */
    fun mixHash(data: ByteArray) {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(h)
        digest.update(data)
        h = digest.digest()
    }

    /** EncryptAndHash(plaintext): ciphertext dengan AD = h, lalu MixHash(ciphertext). */
    fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val ciphertext = cipherState.encryptWithAd(h, plaintext)
        mixHash(ciphertext)
        return ciphertext
    }

    /** DecryptAndHash(ciphertext): plaintext, lalu MixHash(ciphertext). */
    fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val plaintext = cipherState.decryptWithAd(h, ciphertext)
        mixHash(ciphertext)
        return plaintext
    }

    /**
     * Split(): dua CipherState transport dari HKDF(ck, "", 2).
     * Pertama = kunci initiator→responder, kedua = responder→initiator.
     */
    fun split(): Pair<CipherState, CipherState> {
        val output = HkdfSha256.derive(ck, ByteArray(0), 64)
        val first = CipherState().apply { initializeKey(output.copyOfRange(0, 32)) }
        val second = CipherState().apply { initializeKey(output.copyOfRange(32, 64)) }
        return first to second
    }

    /** Salinan handshake hash saat ini (h). */
    fun handshakeHash(): ByteArray = h.copyOf()

    /** Apakah CipherState sudah punya kunci (setelah MixKey pertama). */
    fun hasKey(): Boolean = cipherState.hasKey()
}
