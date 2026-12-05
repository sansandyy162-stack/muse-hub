package com.masdien.musehub.core.native

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.SecureRandom

/**
 * X25519 (RFC 7748) lewat BouncyCastle — kunci 32 byte.
 *
 * Dipakai untuk ephemeral key, static key, dan semua operasi DH
 * handshake (ee, es, se). Tidak ada validasi kurva tambahan di sini:
 * X25519 dirancang aman terhadap titik orde kecil; kunci publik yang
 * diterima dari peer dipakai apa adanya, sesuai spesifikasi Noise.
 */
object X25519 {

    /** Pasangan kunci X25519 (keduanya 32 byte). */
    data class KeyPair(val privateKey: ByteArray, val publicKey: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is KeyPair) return false
            return privateKey.contentEquals(other.privateKey) &&
                publicKey.contentEquals(other.publicKey)
        }

        override fun hashCode(): Int {
            var result = privateKey.contentHashCode()
            result = 31 * result + publicKey.contentHashCode()
            return result
        }
    }

    /** Buat pasangan kunci acak baru. */
    fun generateKeyPair(random: SecureRandom = SecureRandom()): KeyPair {
        val generator = X25519KeyPairGenerator()
        generator.init(X25519KeyGenerationParameters(random))
        val pair = generator.generateKeyPair()
        val priv = (pair.private as X25519PrivateKeyParameters).encoded
        val pub = (pair.public as X25519PublicKeyParameters).encoded
        return KeyPair(priv, pub)
    }

    /** Turunkan kunci publik 32 byte dari kunci privat 32 byte. */
    fun publicKey(privateKey: ByteArray): ByteArray {
        require(privateKey.size == 32) { "kunci privat X25519 harus 32 byte" }
        return X25519PrivateKeyParameters(privateKey, 0).generatePublicKey().encoded
    }

    /** Diffie-Hellman: shared secret 32 byte dari kunci privat lokal dan kunci publik peer. */
    fun dh(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        require(privateKey.size == 32) { "kunci privat X25519 harus 32 byte" }
        require(publicKey.size == 32) { "kunci publik X25519 harus 32 byte" }
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(privateKey, 0))
        val shared = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(publicKey, 0), shared, 0)
        return shared
    }
}
