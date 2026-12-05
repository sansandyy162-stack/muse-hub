package com.masdien.musehub.core.native

/**
 * Codec Protobuf tulisan tangan (M3) — port `PbWriter` / `pb_decode` /
 * `pb_get` ldjx7 (`protocol_muse.rs` ~baris 636–730).
 *
 * Tidak ada `.proto`, tidak ada protoc: seluruh skema muat dalam
 * tabel field di `ldjx7-feasibility.md` §4:
 *
 * ```
 * ServiceRequest { 1: service uint, 2: ServiceFrame bytes }
 * ServiceFrame  { 1: stream_id uint, 2: AppRequest bytes,
 *                  3: Response bytes, 4: BodyChunk bytes, 5: Reset bytes }
 * AppRequest    { 1: verb string, 2: path string,
 *                  3: headers bytes (berulang),
 *                  4: body bytes, 5: stream bool }
 * Response      { 1: status uint, 3: body bytes, 4: end_body bool }
 * BodyChunk     { 1: data bytes, 2: end_body bool }
 * Reset         { 1: code uint, 2: reason string }
 * Chunk         { 1: chunk_id uint, 2: index uint, 3: total uint,
 *                  4: bytes bytes }
 * ```
 *
 * Aturan encode mengikuti writer ldjx7 persis (penting untuk
 * interop): field bernilai 0 / kosong / false DIHILANGKAN, kecuali
 * `AppRequest.stream` yang selalu ditulis `true`, dan `Chunk`
 * yang selalu menulis keempat field-nya.
 *
 * Aturan decode mengikuti reader ldjx7: wire type 0 (varint) dan 2
 * (length-delimited) didukung; wire 1/5 dilewati; wire lain,
 * varint terpotong/overflow, field 0, atau bytes terpotong →
 * decode GAGAL (null) dan pemanggil melewati pesan itu diam-diam.
 *
 * DIVERGENSI YANG DIDOKUMENTASIKAN (bukan ditebak diam-diam):
 * writer ldjx7 menulis ServiceFrame di field 2 ServiceRequest,
 * tapi reader-nya (`read_next_event`, baris 953) mengambil
 * `pb_get(&sr, 1)`. Tidak bisa dipastikan dari baca kode saja
 * field mana yang benar-benar dipakai server — jadi decoder M3
 * menerima KEDUANYA (field 2 didahulukan, lalu field 1). Titik
 * uji live M4 harus mencatat field mana yang tiba dari server
 * sungguhan; bila sudah pasti, cabang yang salah boleh dihapus.
 */

/** Konstanta layanan (ldjx7 §4). */
const val SERVICE_DAEMON = 0
const val SERVICE_SENTINEL = 1

/** Satu field hasil decode: varint (`int`) atau bytes (`bytes`). */
data class PbField(
    val field: Int,
    val int: Long?,
    val bytes: ByteArray?,
) {
    // ByteArray di data class: equals/hashCode default membandingkan
    // referensi — samakan dengan isi supaya test round-trip bermakna.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PbField) return false
        if (field != other.field) return false
        if (int != other.int) return false
        if (bytes == null || other.bytes == null) return bytes == other.bytes
        return bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = field
        result = 31 * result + (int?.hashCode() ?: 0)
        result = 31 * result + (bytes?.contentHashCode() ?: 0)
        return result
    }
}

/** Penulis Protobuf minimal — varint, tag, uint/bool/bytes/string. */
class PbWriter {
    private val buf = ArrayList<Byte>()

    /** Tulis varint u64 (bit pattern Long dipakai apa adanya). */
    fun varint(value: Long): PbWriter {
        var v = value
        while (true) {
            if ((v and -0x80L) == 0L) {
                buf.add(v.toByte())
                return this
            }
            buf.add(((v and 0x7FL) or 0x80L).toByte())
            v = v ushr 7
        }
    }

    fun tag(field: Int, wire: Int): PbWriter =
        varint(((field shl 3) or wire).toLong())

    fun uint(field: Int, value: Long): PbWriter {
        tag(field, 0)
        varint(value)
        return this
    }

    fun bool(field: Int, value: Boolean): PbWriter = uint(field, if (value) 1L else 0L)

    fun bytes(field: Int, value: ByteArray): PbWriter {
        tag(field, 2)
        varint(value.size.toLong())
        for (b in value) buf.add(b)
        return this
    }

    fun string(field: Int, value: String): PbWriter =
        bytes(field, value.toByteArray(Charsets.UTF_8))

    fun finish(): ByteArray = ByteArray(buf.size) { buf[it] }
}

/**
 * Decode satu pesan Protobuf. Null = bytes bukan Protobuf valid
 * (pemanggil melewatinya diam-diam, ikut ldjx7).
 */
fun pbDecode(buf: ByteArray): List<PbField>? {
    val out = ArrayList<PbField>()
    var pos = 0
    while (pos < buf.size) {
        val key = readVarint(buf, pos) ?: return null
        pos = key.second
        val field = (key.first ushr 3).toInt()
        val wire = (key.first and 7L).toInt()
        if (field == 0) return null
        when (wire) {
            0 -> {
                val v = readVarint(buf, pos) ?: return null
                pos = v.second
                out.add(PbField(field, v.first, null))
            }
            2 -> {
                val len = readVarint(buf, pos) ?: return null
                pos = len.second
                val n = len.first
                if (n < 0 || n > (buf.size - pos).toLong()) return null
                val ni = n.toInt()
                out.add(PbField(field, null, buf.copyOfRange(pos, pos + ni)))
                pos += ni
            }
            1 -> {
                if (pos + 8 > buf.size) return null
                pos += 8
            }
            5 -> {
                if (pos + 4 > buf.size) return null
                pos += 4
            }
            else -> return null
        }
    }
    return out
}

/** Baca satu varint mulai [pos]; null bila terpotong/overflow. */
private fun readVarint(buf: ByteArray, pos: Int): Pair<Long, Int>? {
    var result = 0L
    var shift = 0
    var p = pos
    while (true) {
        if (p >= buf.size) return null
        val b = buf[p++].toInt() and 0xFF
        result = result or ((b and 0x7F).toLong() shl shift)
        if ((b and 0x80) == 0) return result to p
        shift += 7
        if (shift > 63) return null
    }
}

/** Field pertama bernomor [n]; null bila tidak ada. */
fun pbGet(fields: List<PbField>, n: Int): PbField? = fields.firstOrNull { it.field == n }

// ---- Amplop -----------------------------------------------------------------

data class PbHeader(val name: String, val value: String)

data class AppRequest(
    val verb: String,
    val path: String,
    val headers: List<PbHeader>,
    val body: ByteArray,
    val stream: Boolean = true,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AppRequest) return false
        return verb == other.verb && path == other.path &&
            headers == other.headers && body.contentEquals(other.body) &&
            stream == other.stream
    }

    override fun hashCode(): Int {
        var result = verb.hashCode()
        result = 31 * result + path.hashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + body.contentHashCode()
        result = 31 * result + stream.hashCode()
        return result
    }
}

data class AppResponse(
    val status: Long,
    val body: ByteArray,
    val endBody: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AppResponse) return false
        return status == other.status && body.contentEquals(other.body) &&
            endBody == other.endBody
    }

    override fun hashCode(): Int {
        var result = status.hashCode()
        result = 31 * result + body.contentHashCode()
        result = 31 * result + endBody.hashCode()
        return result
    }
}

data class BodyChunkData(
    val data: ByteArray,
    val endBody: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BodyChunkData) return false
        return data.contentEquals(other.data) && endBody == other.endBody
    }

    override fun hashCode(): Int {
        var result = data.contentHashCode()
        result = 31 * result + endBody.hashCode()
        return result
    }
}

data class StreamReset(val code: Long, val reason: String)

/** Frame yang sudah di-decode; hanya satu dari keempat isi yang terisi. */
data class ServiceFrame(
    val streamId: Long,
    val appRequestBytes: ByteArray?,
    val response: AppResponse?,
    val bodyChunk: BodyChunkData?,
    val reset: StreamReset?,
)

/**
 * ServiceRequest yang sudah di-decode. [frameBytes] diambil dari
 * field 2 (sesuai skema + writer ldjx7), fallback field 1 (sesuai
 * reader ldjx7) — lihat divergensi di KDoc file ini.
 */
data class ServiceRequest(val service: Long, val frameBytes: ByteArray)

/** Satu chunk Noise (framing §4 ldjx7). */
data class NoiseChunk(
    val chunkId: Long,
    val index: Int,
    val total: Int,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NoiseChunk) return false
        return chunkId == other.chunkId && index == other.index &&
            total == other.total && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = chunkId.hashCode()
        result = 31 * result + index
        result = 31 * result + total
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

/**
 * Header AppRequest (port `encrypt_noise_request` ldjx7):
 * selalu `Accept-Encoding: identity`; bila verb bukan GET atau body
 * tidak kosong, tambah `content-type: application/json`.
 */
fun buildAppRequestHeaders(verb: String, body: ByteArray): List<PbHeader> {
    val headers = mutableListOf(PbHeader("Accept-Encoding", "identity"))
    if (verb != "GET" || body.isNotEmpty()) {
        headers.add(PbHeader("content-type", "application/json"))
    }
    return headers
}

fun encodeHeader(header: PbHeader): ByteArray =
    PbWriter().string(1, header.name).string(2, header.value).finish()

fun decodeHeader(bytes: ByteArray): PbHeader? {
    val fields = pbDecode(bytes) ?: return null
    val name = pbGet(fields, 1)?.bytes ?: return null
    val value = pbGet(fields, 2)?.bytes ?: return null
    return PbHeader(String(name, Charsets.UTF_8), String(value, Charsets.UTF_8))
}

fun encodeAppRequest(req: AppRequest): ByteArray {
    val w = PbWriter().string(1, req.verb).string(2, req.path)
    for (h in req.headers) w.bytes(3, encodeHeader(h))
    if (req.body.isNotEmpty()) w.bytes(4, req.body)
    // stream selalu ditulis (ikut ldjx7: `.bool(5, true)` tanpa syarat).
    w.bool(5, req.stream)
    return w.finish()
}

fun decodeAppRequest(bytes: ByteArray): AppRequest? {
    val fields = pbDecode(bytes) ?: return null
    val verb = pbGet(fields, 1)?.bytes ?: return null
    val path = pbGet(fields, 2)?.bytes ?: return null
    val headers = fields.filter { it.field == 3 }.mapNotNull { f ->
        f.bytes?.let { decodeHeader(it) }
    }
    val body = pbGet(fields, 4)?.bytes ?: ByteArray(0)
    val stream = pbGet(fields, 5)?.int?.let { it != 0L } ?: false
    return AppRequest(
        verb = String(verb, Charsets.UTF_8),
        path = String(path, Charsets.UTF_8),
        headers = headers,
        body = body,
        stream = stream,
    )
}

fun encodeServiceFrame(frame: ServiceFrame): ByteArray {
    val w = PbWriter().uint(1, frame.streamId)
    frame.appRequestBytes?.let { w.bytes(2, it) }
    frame.response?.let { w.bytes(3, encodeAppResponse(it)) }
    frame.bodyChunk?.let { w.bytes(4, encodeBodyChunk(it)) }
    frame.reset?.let { w.bytes(5, encodeStreamReset(it)) }
    return w.finish()
}

fun decodeServiceFrame(bytes: ByteArray): ServiceFrame? {
    val fields = pbDecode(bytes) ?: return null
    val streamId = pbGet(fields, 1)?.int ?: return null
    val appRequest = pbGet(fields, 2)?.bytes
    val response = pbGet(fields, 3)?.bytes?.let { decodeAppResponse(it) }
    val bodyChunk = pbGet(fields, 4)?.bytes?.let { decodeBodyChunk(it) }
    val reset = pbGet(fields, 5)?.bytes?.let { decodeStreamReset(it) }
    return ServiceFrame(streamId, appRequest, response, bodyChunk, reset)
}

fun encodeServiceRequest(service: Int, frameBytes: ByteArray): ByteArray {
    val w = PbWriter()
    if (service != 0) w.uint(1, service.toLong())
    w.bytes(2, frameBytes)
    return w.finish()
}

fun decodeServiceRequest(bytes: ByteArray): ServiceRequest? {
    val fields = pbDecode(bytes) ?: return null
    val service = pbGet(fields, 1)?.int ?: 0L
    // Field 2 sesuai skema; field 1 fallback (reader ldjx7).
    // Hati-hati: bila service terisi (field 1 = uint), pbGet(1).bytes
    // adalah null sehingga fallback tidak keliru mengambil service.
    val frameBytes = pbGet(fields, 2)?.bytes ?: pbGet(fields, 1)?.bytes
        ?: return null
    return ServiceRequest(service, frameBytes)
}

fun encodeAppResponse(resp: AppResponse): ByteArray {
    val w = PbWriter()
    if (resp.status != 0L) w.uint(1, resp.status)
    if (resp.body.isNotEmpty()) w.bytes(3, resp.body)
    if (resp.endBody) w.bool(4, true)
    return w.finish()
}

fun decodeAppResponse(bytes: ByteArray): AppResponse? {
    val fields = pbDecode(bytes) ?: return null
    // Default status 200 ikut reader ldjx7.
    val status = pbGet(fields, 1)?.int ?: 200L
    val body = pbGet(fields, 3)?.bytes ?: ByteArray(0)
    val endBody = pbGet(fields, 4)?.int?.let { it != 0L } ?: false
    return AppResponse(status, body, endBody)
}

fun encodeBodyChunk(chunk: BodyChunkData): ByteArray {
    val w = PbWriter()
    if (chunk.data.isNotEmpty()) w.bytes(1, chunk.data)
    if (chunk.endBody) w.bool(2, true)
    return w.finish()
}

fun decodeBodyChunk(bytes: ByteArray): BodyChunkData? {
    val fields = pbDecode(bytes) ?: return null
    val data = pbGet(fields, 1)?.bytes ?: ByteArray(0)
    val endBody = pbGet(fields, 2)?.int?.let { it != 0L } ?: false
    return BodyChunkData(data, endBody)
}

fun encodeStreamReset(reset: StreamReset): ByteArray {
    val w = PbWriter()
    if (reset.code != 0L) w.uint(1, reset.code)
    if (reset.reason.isNotEmpty()) w.string(2, reset.reason)
    return w.finish()
}

fun decodeStreamReset(bytes: ByteArray): StreamReset? {
    val fields = pbDecode(bytes) ?: return null
    val code = pbGet(fields, 1)?.int ?: 0L
    val reason = pbGet(fields, 2)?.bytes?.let { String(it, Charsets.UTF_8) } ?: ""
    return StreamReset(code, reason)
}

fun encodeNoiseChunk(chunk: NoiseChunk): ByteArray =
    PbWriter()
        .uint(1, chunk.chunkId)
        .uint(2, chunk.index.toLong())
        .uint(3, chunk.total.toLong())
        .bytes(4, chunk.bytes)
        .finish()

/** Decode Chunk; null bila bukan Protobuf valid. Default ikut reader ldjx7. */
fun decodeNoiseChunk(bytes: ByteArray): NoiseChunk? {
    val fields = pbDecode(bytes) ?: return null
    val chunkId = pbGet(fields, 1)?.int ?: 0L
    val index = pbGet(fields, 2)?.int?.toInt() ?: 0
    val total = pbGet(fields, 3)?.int?.toInt() ?: 1
    val data = pbGet(fields, 4)?.bytes ?: ByteArray(0)
    return NoiseChunk(chunkId, index, total, data)
}
