package com.masdien.musehub.core.native


/**
 * Handshake Noise_XX_25519_AESGCM_SHA256 (spesifikasi §7.5, pola XX).
 *
 * ```
 * XX:
 *   -> e
 *   <- e, ee, s, es
 *   -> s, se
 * ```
 *
 * Token dibaca dari sudut pandang initiator: "es" = ephemeral
 * initiator × static responder, "se" = static initiator × ephemeral
 * responder.
 *
 * Prologue dan payload handshake kosong untuk kasus Muse (sama seperti
 * `snow` di ldjx7: `write_message(&[])` dengan prologue kosong).
 * Kunci static/ephemeral bisa disuntik (untuk test deterministik) atau
 * dibuat acak bila tidak diberikan.
 *
 * Alur pakai:
 * ```
 * val init = NoiseHandshake.createInitiator()
 * val resp = NoiseHandshake.createResponder()
 * val m1 = init.writeMessage(ByteArray(0))
 * resp.readMessage(m1)
 * val m2 = resp.writeMessage(ByteArray(0))
 * init.readMessage(m2)
 * val m3 = init.writeMessage(ByteArray(0))
 * resp.readMessage(m3)
 * val (send, receive) = init.split() // dari sudut pandang init
 * ```
 *
 * [writeMessage]/[readMessage] menolak urutan yang salah dengan
 * [NoiseException] — state machine ini yang menjaga handshake tidak
 * bisa dipakai setengah-setengah. Setelah [split], objek handshake
 * tidak dipakai lagi.
 *
 * BUKAN bagian M1: framing Chunk dan codec Protobuf (itu M3).
 */
class NoiseHandshake private constructor(
    private val initiator: Boolean,
    prologue: ByteArray,
    staticPrivateKey: ByteArray?,
    ephemeralPrivateKey: ByteArray?,
) {

    companion object {
        /** Nama protokol lengkap — juga dipakai sebagai HASH awal ck/h. */
        const val PROTOCOL_NAME = "Noise_XX_25519_AESGCM_SHA256"

        /** Buat sisi initiator. Kunci boleh disuntik (test) atau acak. */
        fun createInitiator(
            prologue: ByteArray = ByteArray(0),
            staticPrivateKey: ByteArray? = null,
            ephemeralPrivateKey: ByteArray? = null,
        ): NoiseHandshake = NoiseHandshake(true, prologue, staticPrivateKey, ephemeralPrivateKey)

        /** Buat sisi responder. Kunci boleh disuntik (test) atau acak. */
        fun createResponder(
            prologue: ByteArray = ByteArray(0),
            staticPrivateKey: ByteArray? = null,
            ephemeralPrivateKey: ByteArray? = null,
        ): NoiseHandshake = NoiseHandshake(false, prologue, staticPrivateKey, ephemeralPrivateKey)
    }

    private val symmetricState = SymmetricState(PROTOCOL_NAME)

    // Kunci lokal (static + ephemeral). Dibuat acak bila tidak disuntik.
    private val staticKeyPair: X25519.KeyPair =
        staticPrivateKey?.let { X25519.KeyPair(it.copyOf(), X25519.publicKey(it)) }
            ?: X25519.generateKeyPair()
    private val ephemeralKeyPair: X25519.KeyPair =
        ephemeralPrivateKey?.let { X25519.KeyPair(it.copyOf(), X25519.publicKey(it)) }
            ?: X25519.generateKeyPair()

    // Kunci peer yang dipelajari selama handshake (null sebelum diterima).
    private var remoteEphemeralPublicKey: ByteArray? = null
    private var remoteStaticPublicKey: ByteArray? = null

    /** Langkah handshake saat ini: 0, 1, 2; 3 = selesai. */
    private var step = 0

    /** Handshake hash (h) setelah handshake selesai; error bila belum selesai. */
    val handshakeHash: ByteArray
        get() {
            check(step == 3) { "handshake belum selesai (step=$step)" }
            return symmetricState.handshakeHash()
        }

    /** Kunci publik static peer — null bila belum diterima (baru ada setelah msg2/msg3). */
    val remoteStaticPublicKeyOrNull: ByteArray?
        get() = remoteStaticPublicKey?.copyOf()

    /** Kunci publik static lokal (bukan secret; berguna untuk log/diagnostik). */
    fun localStaticPublicKey(): ByteArray = staticKeyPair.publicKey.copyOf()

    init {
        symmetricState.mixHash(prologue)
    }

    /**
     * Tulis pesan handshake berikutnya (payload boleh kosong).
     * Initiator: msg1 (step 0), msg3 (step 2). Responder: msg2 (step 1).
     */
    fun writeMessage(payload: ByteArray): ByteArray = when {
        initiator && step == 0 -> {
            // -> e
            symmetricState.mixHash(ephemeralKeyPair.publicKey)
            val out = ephemeralKeyPair.publicKey +
                symmetricState.encryptAndHash(payload)
            step = 1
            out
        }
        !initiator && step == 1 -> {
            // <- e, ee, s, es
            symmetricState.mixHash(ephemeralKeyPair.publicKey)
            val ee = X25519.dh(ephemeralKeyPair.privateKey, remoteEphemeralPublicKey!!)
            symmetricState.mixKey(ee)
            val encryptedStatic = symmetricState.encryptAndHash(staticKeyPair.publicKey)
            // Token "es" dari sisi responder: DH(kunci STATIK responder,
            // kunci EPHEMERAL initiator) — nilainya sama dengan yang
            // dihitung initiator sebagai DH(e_init, s_resp).
            val es = X25519.dh(staticKeyPair.privateKey, remoteEphemeralPublicKey!!)
            symmetricState.mixKey(es)
            val out = ephemeralKeyPair.publicKey +
                encryptedStatic +
                symmetricState.encryptAndHash(payload)
            step = 2
            out
        }
        initiator && step == 2 -> {
            // -> s, se
            val encryptedStatic = symmetricState.encryptAndHash(staticKeyPair.publicKey)
            // Token "se": DH(kunci STATIK initiator, kunci EPHEMERAL responder).
            val se = X25519.dh(staticKeyPair.privateKey, remoteEphemeralPublicKey!!)
            symmetricState.mixKey(se)
            val out = encryptedStatic +
                symmetricState.encryptAndHash(payload)
            step = 3
            out
        }
        else -> throw NoiseException(
            "Noise: writeMessage di luar urutan (initiator=$initiator, step=$step)",
        )
    }

    /**
     * Baca pesan handshake berikutnya, kembalikan payload-nya.
     * Responder: msg1 (step 0), msg3 (step 2). Initiator: msg2 (step 1).
     */
    fun readMessage(message: ByteArray): ByteArray = when {
        !initiator && step == 0 -> {
            // -> e
            require(message.size >= 32) { "msg1 terlalu pendek: ${message.size} byte" }
            remoteEphemeralPublicKey = message.copyOfRange(0, 32)
            symmetricState.mixHash(remoteEphemeralPublicKey!!)
            val payload = symmetricState.decryptAndHash(message.copyOfRange(32, message.size))
            step = 1
            payload
        }
        initiator && step == 1 -> {
            // <- e, ee, s, es
            require(message.size >= 80) { "msg2 terlalu pendek: ${message.size} byte" }
            remoteEphemeralPublicKey = message.copyOfRange(0, 32)
            symmetricState.mixHash(remoteEphemeralPublicKey!!)
            val ee = X25519.dh(ephemeralKeyPair.privateKey, remoteEphemeralPublicKey!!)
            symmetricState.mixKey(ee)
            remoteStaticPublicKey = symmetricState.decryptAndHash(
                message.copyOfRange(32, 80),
            )
            // Token "es": DH(kunci EPHEMERAL initiator, kunci STATIK responder).
            val es = X25519.dh(ephemeralKeyPair.privateKey, remoteStaticPublicKey!!)
            symmetricState.mixKey(es)
            val payload = symmetricState.decryptAndHash(message.copyOfRange(80, message.size))
            step = 2
            payload
        }
        !initiator && step == 2 -> {
            // -> s, se
            require(message.size >= 48) { "msg3 terlalu pendek: ${message.size} byte" }
            remoteStaticPublicKey = symmetricState.decryptAndHash(
                message.copyOfRange(0, 48),
            )
            // Token "se" dari sisi responder: DH(kunci EPHEMERAL responder,
            // kunci STATIK initiator).
            val se = X25519.dh(ephemeralKeyPair.privateKey, remoteStaticPublicKey!!)
            symmetricState.mixKey(se)
            val payload = symmetricState.decryptAndHash(message.copyOfRange(48, message.size))
            step = 3
            payload
        }
        else -> throw NoiseException(
            "Noise: readMessage di luar urutan (initiator=$initiator, step=$step)",
        )
    }

    /**
     * Selesaikan handshake: kembalikan (send, receive) dari sudut
     * pandang pihak ini. Initiator: kirim = c1, terima = c2.
     * Responder: kirim = c2, terima = c1.
     */
    fun split(): Pair<StatelessTransport, StatelessTransport> {
        check(step == 3) { "split hanya bisa setelah handshake selesai (step=$step)" }
        val (c1, c2) = symmetricState.split()
        return if (initiator) {
            StatelessTransport(c1) to StatelessTransport(c2)
        } else {
            StatelessTransport(c2) to StatelessTransport(c1)
        }
    }
}
