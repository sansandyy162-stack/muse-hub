package com.masdien.musehub.core.native

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test M3 — codec Protobuf tulisan tangan.
 * Hermetic, tanpa jaringan. Semua nilai dummy.
 */
class MuseProtobufTest {

    // ---- Primitif PbWriter / pbDecode --------------------------------------

    @Test
    fun varint_roundTrip_smallAndLarge() {
        for (v in listOf(0L, 1L, 42L, 127L, 128L, 300L, 65_489L, Long.MAX_VALUE, -1L)) {
            val encoded = PbWriter().uint(1, v).finish()
            val fields = pbDecode(encoded)!!
            assertEquals(1, fields.size)
            assertEquals(v, pbGet(fields, 1)!!.int)
        }
    }

    @Test
    fun decode_rejectsTruncatedVarintAndBytesAndFieldZero() {
        assertNull(pbDecode(byteArrayOf(0x80.toByte()))) // varint terpotong
        assertNull(pbDecode(byteArrayOf(0x0A, 0x05, 0x61, 0x62))) // bytes terpotong
        assertNull(pbDecode(byteArrayOf(0x00))) // field 0
        assertNull(pbDecode(byteArrayOf(0x0B))) // wire type 3 tidak didukung
    }

    @Test
    fun decode_skipsWire1AndWire5() {
        // field 1 varint=7, field 2 fixed64 (8 byte), field 3 fixed32 (4 byte)
        val bytes = PbWriter().uint(1, 7).finish() +
            byteArrayOf(0x11, 1, 2, 3, 4, 5, 6, 7, 8) +
            byteArrayOf(0x1D, 9, 10, 11, 12)
        val fields = pbDecode(bytes)!!
        assertEquals(1, fields.size)
        assertEquals(7L, pbGet(fields, 1)!!.int)
    }

    @Test
    fun bool_encodesAsVarint01() {
        val encoded = PbWriter().bool(5, true).bool(6, false).finish()
        val fields = pbDecode(encoded)!!
        assertEquals(1L, pbGet(fields, 5)!!.int)
        assertEquals(0L, pbGet(fields, 6)!!.int)
    }

    // ---- AppRequest ----------------------------------------------------------

    @Test
    fun appRequest_roundTrip_postWithBody() {
        val req = AppRequest(
            verb = "POST",
            path = "/chat/stream",
            headers = buildAppRequestHeaders("POST", "{}".toByteArray(Charsets.UTF_8)),
            body = "{}".toByteArray(Charsets.UTF_8),
        )
        val decoded = decodeAppRequest(encodeAppRequest(req))!!
        assertEquals(req, decoded)
        assertEquals(
            listOf(PbHeader("Accept-Encoding", "identity"), PbHeader("content-type", "application/json")),
            decoded.headers,
        )
        assertTrue(decoded.stream)
    }

    @Test
    fun appRequest_headers_getWithoutBody_hasNoContentType() {
        val headers = buildAppRequestHeaders("GET", ByteArray(0))
        assertEquals(listOf(PbHeader("Accept-Encoding", "identity")), headers)
    }

    @Test
    fun appRequest_headers_getWithBody_hasContentType() {
        val headers = buildAppRequestHeaders("GET", "x".toByteArray())
        assertEquals(2, headers.size)
        assertEquals("content-type", headers[1].name)
    }

    @Test
    fun appRequest_headers_postEmptyBody_hasContentType() {
        // Aturan ldjx7: verb != GET → content-type walau body kosong.
        val headers = buildAppRequestHeaders("POST", ByteArray(0))
        assertEquals(2, headers.size)
    }

    @Test
    fun appRequest_emptyBody_omittedOnWire() {
        val encoded = encodeAppRequest(
            AppRequest("GET", "/approvals", buildAppRequestHeaders("GET", ByteArray(0)), ByteArray(0)),
        )
        val fields = pbDecode(encoded)!!
        assertNull(pbGet(fields, 4)) // body tidak ditulis
        assertNotNull(pbGet(fields, 5)) // stream selalu ditulis
        val decoded = decodeAppRequest(encoded)!!
        assertEquals(0, decoded.body.size)
        assertTrue(decoded.stream)
    }

    @Test
    fun appRequest_streamFalse_roundTrips() {
        val req = AppRequest("POST", "/x", emptyList(), ByteArray(0), stream = false)
        assertFalse(decodeAppRequest(encodeAppRequest(req))!!.stream)
    }

    @Test
    fun header_roundTrip() {
        val h = PbHeader("content-type", "application/json")
        assertEquals(h, decodeHeader(encodeHeader(h)))
    }

    // ---- ServiceFrame / ServiceRequest --------------------------------------

    @Test
    fun serviceFrame_response_roundTrip() {
        val frame = ServiceFrame(
            streamId = 2L,
            appRequestBytes = null,
            response = AppResponse(200L, "ok".toByteArray(), true),
            bodyChunk = null,
            reset = null,
        )
        val decoded = decodeServiceFrame(encodeServiceFrame(frame))!!
        assertEquals(2L, decoded.streamId)
        assertEquals(frame.response, decoded.response)
        assertNull(decoded.appRequestBytes)
    }

    @Test
    fun serviceFrame_bodyChunkAndReset_roundTrip() {
        val chunkFrame = ServiceFrame(1L, null, null, BodyChunkData("abc".toByteArray(), false), null)
        assertEquals(chunkFrame.bodyChunk, decodeServiceFrame(encodeServiceFrame(chunkFrame))!!.bodyChunk)
        val resetFrame = ServiceFrame(3L, null, null, null, StreamReset(7L, "alasan"))
        val decoded = decodeServiceFrame(encodeServiceFrame(resetFrame))!!
        assertEquals(7L, decoded.reset!!.code)
        assertEquals("alasan", decoded.reset!!.reason)
    }

    @Test
    fun serviceRequest_serviceZero_omittedOnWire() {
        val encoded = encodeServiceRequest(SERVICE_DAEMON, byteArrayOf(0x08, 0x01))
        val fields = pbDecode(encoded)!!
        assertNull(pbGet(fields, 1)) // service 0 tidak ditulis
        assertArrayEquals(byteArrayOf(0x08, 0x01), pbGet(fields, 2)!!.bytes)
        val decoded = decodeServiceRequest(encoded)!!
        assertEquals(0L, decoded.service)
        assertArrayEquals(byteArrayOf(0x08, 0x01), decoded.frameBytes)
    }

    @Test
    fun serviceRequest_sentinel_roundTrip() {
        val encoded = encodeServiceRequest(SERVICE_SENTINEL, byteArrayOf(0x08, 0x02))
        val decoded = decodeServiceRequest(encoded)!!
        assertEquals(1L, decoded.service)
        assertArrayEquals(byteArrayOf(0x08, 0x02), decoded.frameBytes)
    }

    @Test
    fun serviceRequest_field1Fallback_matchesLdjx7Reader() {
        // Server (bila mengikuti reader ldjx7) menaruh frame di field 1.
        val encoded = PbWriter().bytes(1, byteArrayOf(0x08, 0x01)).finish()
        val decoded = decodeServiceRequest(encoded)!!
        assertArrayEquals(byteArrayOf(0x08, 0x01), decoded.frameBytes)
    }

    // ---- Response / BodyChunk / Reset ---------------------------------------

    @Test
    fun appResponse_defaults_status200() {
        // Field status hilang → default 200 (ikut reader ldjx7).
        val decoded = decodeAppResponse(PbWriter().bytes(3, "x".toByteArray()).finish())!!
        assertEquals(200L, decoded.status)
        assertEquals("x", String(decoded.body, Charsets.UTF_8))
        assertFalse(decoded.endBody)
    }

    @Test
    fun appResponse_roundTrip_endBody() {
        val r = AppResponse(404L, "nf".toByteArray(), true)
        assertEquals(r, decodeAppResponse(encodeAppResponse(r)))
    }

    @Test
    fun appResponse_emptyBody_omittedOnWire() {
        val encoded = encodeAppResponse(AppResponse(200L, ByteArray(0), false))
        assertNull(pbGet(pbDecode(encoded)!!, 3))
    }

    @Test
    fun bodyChunk_roundTrip() {
        val c = BodyChunkData("data".toByteArray(), true)
        assertEquals(c, decodeBodyChunk(encodeBodyChunk(c)))
        assertEquals(
            BodyChunkData(ByteArray(0), false),
            decodeBodyChunk(encodeBodyChunk(BodyChunkData(ByteArray(0), false))),
        )
    }

    @Test
    fun reset_roundTrip() {
        val r = StreamReset(0L, "")
        assertEquals(r, decodeStreamReset(encodeStreamReset(r)))
        val r2 = StreamReset(9L, "boom")
        assertEquals(r2, decodeStreamReset(encodeStreamReset(r2)))
    }

    // ---- Chunk ---------------------------------------------------------------

    @Test
    fun noiseChunk_roundTrip_maxU64Id() {
        val c = NoiseChunk(-1L, 3, 5, "isi".toByteArray())
        assertEquals(c, decodeNoiseChunk(encodeNoiseChunk(c)))
    }

    @Test
    fun noiseChunk_decodeDefaults() {
        // Field hilang → default ldjx7: id 0, index 0, total 1, bytes kosong.
        val decoded = decodeNoiseChunk(PbWriter().finish())!!
        assertEquals(0L, decoded.chunkId)
        assertEquals(0, decoded.index)
        assertEquals(1, decoded.total)
        assertEquals(0, decoded.bytes.size)
    }

    @Test
    fun decode_invalidBytes_returnsNull() {
        assertNull(decodeAppRequest(byteArrayOf(0x80.toByte())))
        assertNull(decodeServiceFrame(byteArrayOf(0x80.toByte())))
        assertNull(decodeServiceRequest(byteArrayOf(0x80.toByte())))
        assertNull(decodeNoiseChunk(byteArrayOf(0x80.toByte())))
    }
}
