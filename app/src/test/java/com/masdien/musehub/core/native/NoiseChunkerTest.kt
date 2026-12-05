package com.masdien.musehub.core.native

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit test M3 — framing Chunk: split + rakit ulang.
 * Hermetic, tanpa jaringan.
 */
class NoiseChunkerTest {

    private fun bytes(size: Int, seed: Int = 0): ByteArray =
        ByteArray(size) { ((it + seed) % 251).toByte() }

    @Test
    fun split_singleChunk_smallPayload() {
        val payload = bytes(100)
        val chunks = splitIntoChunks(payload, 42L)
        assertEquals(1, chunks.size)
        assertEquals(NoiseChunk(42L, 0, 1, payload), chunks[0])
    }

    @Test
    fun split_emptyPayload_oneEmptyChunk() {
        val chunks = splitIntoChunks(ByteArray(0), 7L)
        assertEquals(1, chunks.size)
        assertEquals(0, chunks[0].bytes.size)
        assertEquals(1, chunks[0].total)
    }

    @Test
    fun split_exactBoundary() {
        val chunks = splitIntoChunks(bytes(MAX_NOISE_CHUNK), 1L)
        assertEquals(1, chunks.size)
        val chunks2 = splitIntoChunks(bytes(MAX_NOISE_CHUNK + 1), 1L)
        assertEquals(2, chunks2.size)
        assertEquals(MAX_NOISE_CHUNK, chunks2[0].bytes.size)
        assertEquals(1, chunks2[1].bytes.size)
    }

    @Test
    fun assemble_multiChunk_inOrder() {
        val payload = bytes(150_000, 3)
        val chunks = splitIntoChunks(payload, 99L)
        assertEquals(3, chunks.size)
        val asm = ChunkAssembler()
        assertNull(asm.feed(chunks[0]))
        assertNull(asm.feed(chunks[1]))
        assertArrayEquals(payload, asm.feed(chunks[2]))
        assertEquals(0, asm.pendingCount())
    }

    @Test
    fun assemble_outOfOrder() {
        val payload = bytes(150_000, 5)
        val chunks = splitIntoChunks(payload, 100L)
        val asm = ChunkAssembler()
        assertNull(asm.feed(chunks[2]))
        assertNull(asm.feed(chunks[0]))
        assertArrayEquals(payload, asm.feed(chunks[1]))
    }

    @Test
    fun assemble_duplicateChunk_ignored() {
        val payload = bytes(150_000, 7)
        val chunks = splitIntoChunks(payload, 101L)
        val asm = ChunkAssembler()
        assertNull(asm.feed(chunks[0]))
        assertNull(asm.feed(chunks[0])) // duplikat — diabaikan
        assertNull(asm.feed(chunks[1]))
        assertArrayEquals(payload, asm.feed(chunks[2]))
        // Duplikat setelah lengkap tidak merusak apa pun.
        assertNull(asm.feed(chunks[2]))
    }

    @Test
    fun assemble_singleChunkTotal1_immediate() {
        val asm = ChunkAssembler()
        assertArrayEquals(
            "halo".toByteArray(),
            asm.feed(NoiseChunk(5L, 0, 1, "halo".toByteArray())),
        )
    }

    @Test
    fun assemble_indexOutOfRange_ignored() {
        val asm = ChunkAssembler()
        assertNull(asm.feed(NoiseChunk(6L, 9, 2, "x".toByteArray())))
        assertNull(asm.feed(NoiseChunk(6L, 0, 2, "a".toByteArray())))
        assertArrayEquals("ab".toByteArray(), asm.feed(NoiseChunk(6L, 1, 2, "b".toByteArray())))
    }

    @Test
    fun assemble_twoInterleavedMessages() {
        val p1 = bytes(140_000, 11)
        val p2 = bytes(140_000, 13)
        val c1 = splitIntoChunks(p1, 201L)
        val c2 = splitIntoChunks(p2, 202L)
        val asm = ChunkAssembler()
        assertNull(asm.feed(c1[0]))
        assertNull(asm.feed(c2[0]))
        assertNull(asm.feed(c1[1]))
        assertNull(asm.feed(c2[1]))
        assertArrayEquals(p2, asm.feed(c2[2]))
        assertArrayEquals(p1, asm.feed(c1[2]))
        assertEquals(0, asm.pendingCount())
    }

    @Test
    fun chunk_encodeDecode_roundTrip() {
        val chunk = NoiseChunk(-123L, 2, 3, bytes(500))
        assertEquals(chunk, decodeNoiseChunk(encodeNoiseChunk(chunk)))
    }
}
