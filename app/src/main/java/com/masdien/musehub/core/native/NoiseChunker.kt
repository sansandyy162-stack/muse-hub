package com.masdien.musehub.core.native

import java.io.ByteArrayOutputStream

/**
 * Framing Chunk Noise (M3) — port `encrypt_noise_request()` (chunking)
 * + perakitan di `read_next_event()` ldjx7 (`protocol_muse.rs`
 * ~baris 738–800, 924–948).
 *
 * - Plaintext per chunk = Chunk{1: chunk_id (u64 acak), 2: index,
 *   3: total, 4: bytes}; tiap chunk dienkripsi terpisah
 *   (send_nonce naik 1 per chunk) dan dikirim sebagai satu pesan
 *   WS Binary.
 * - Penerima mengumpulkan per chunk_id sampai jumlah == total,
 *   lalu menggabung berurutan (index 0..total-1).
 */

/** Maksimum plaintext per chunk: 65535 − 16 (tag AEAD) − margin. */
const val MAX_NOISE_CHUNK = 65_489

/**
 * Potong [payload] menjadi chunk-chunk [MAX_NOISE_CHUNK] byte
 * dengan [chunkId] yang sama. Selalu ≥ 1 chunk (payload kosong
 * pun menghasilkan satu chunk kosong, ikut ldjx7).
 */
fun splitIntoChunks(payload: ByteArray, chunkId: Long): List<NoiseChunk> {
    val total = ((payload.size + MAX_NOISE_CHUNK - 1) / MAX_NOISE_CHUNK).coerceAtLeast(1)
    val out = ArrayList<NoiseChunk>(total)
    for (i in 0 until total) {
        val start = i * MAX_NOISE_CHUNK
        val end = minOf((i + 1) * MAX_NOISE_CHUNK, payload.size)
        out.add(NoiseChunk(chunkId, i, total, payload.copyOfRange(start, end)))
    }
    return out
}

/**
 * Perakit chunk: tahan potongan per chunk_id sampai lengkap, lalu
 * kembalikan bytes gabungan. Tahan terhadap:
 * - chunk datang tidak berurutan (disimpan per index);
 * - chunk duplikat (index yang sudah ada diabaikan);
 * - `total <= 1` → langsung dikembalikan tanpa perakitan
 *   (ikut ldjx7).
 * Index di luar `[0, total)` diabaikan. Chunk dari pesan yang
 * tidak pernah lengkap tetap tertahan (pemanggil boleh [clear]).
 */
class ChunkAssembler {

    private val pending = HashMap<Long, MutableMap<Int, ByteArray>>()

    /** Umpan satu chunk; kembalikan pesan lengkap bila baru lengkap, else null. */
    fun feed(chunk: NoiseChunk): ByteArray? {
        val total = chunk.total.coerceAtLeast(1)
        if (total <= 1) return chunk.bytes.copyOf()
        if (chunk.index < 0 || chunk.index >= total) return null
        val entry = pending.getOrPut(chunk.chunkId) { HashMap() }
        if (entry.containsKey(chunk.index)) return null // duplikat — abaikan
        entry[chunk.index] = chunk.bytes.copyOf()
        if (entry.size < total) return null
        val out = ByteArrayOutputStream()
        for (i in 0 until total) {
            val part = entry[i] ?: return null
            out.write(part)
        }
        pending.remove(chunk.chunkId)
        return out.toByteArray()
    }

    /** Jumlah pesan multi-chunk yang sedang dirakit (belum lengkap). */
    fun pendingCount(): Int = pending.size

    fun clear() {
        pending.clear()
    }
}
