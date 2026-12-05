package com.masdien.musehub.core.native

/**
 * Kegagalan di lapisan Noise: pesan rusak, tag AEAD tidak cocok,
 * nonce salah, urutan handshake salah, atau kunci tidak valid.
 *
 * Dekripsi yang gagal TIDAK PERNAH mengembalikan plaintext palsu —
 * pemanggil hanya menerima exception ini.
 */
class NoiseException(message: String, cause: Throwable? = null) : Exception(message, cause)
