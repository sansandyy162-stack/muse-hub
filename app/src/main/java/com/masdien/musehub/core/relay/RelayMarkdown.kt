package com.masdien.musehub.core.relay

/**
 * Parser markdown RINGKAS untuk teks balasan agen (v1.0.20 —
 * "jawaban tampil sesuai asli").
 *
 * MURNI JVM (tanpa Compose / Context Android) supaya bisa
 * di-unit-test. Tugasnya SATU: memecah teks menjadi segmen
 * ([Segment]) TANPA mengubah isi apa pun — huruf besar/kecil,
 * spasi, dan tanda baca dipertahankan VERBATIM. Tidak ada
 * normalisasi case di sini maupun di jalur penyimpanan/tampilan
 * (jalur relay hanya `trim()` di ujung pesan — lihat
 * [RelayRoomManager.appendMessage]).
 *
 * Yang dikenali (urutan prioritas di tiap posisi):
 * - `` `kode` `` → [Segment.Code] (isi verbatim, tanpa parse di dalam)
 * - `[label](https://…)` → [Segment.Link] (label tampil, URL tujuan)
 * - `**tebal**` → [Segment.Bold]
 * - `*miring*` / `_miring_` → [Segment.Italic] (dengan penjaga batas
 *   kata, supaya `snake_case` dan `2 * 3` tidak salah jadi miring)
 * - `https://…` telanjang → [Segment.Link] (teks = URL-nya; tanda
 *   baca penutup `.,;:!?)]}'"` di ujung URL dibuang dari tautan,
 *   tapi tetap tampil sebagai teks biasa sesudahnya)
 *
 * Yang TIDAK didukung (sengaja, demi parser kecil yang bisa
 * dibuktikan): heading/list/quote blok, tabel, dan format
 * BERTINGKAT (mis. tautan di dalam `**tebal**` — penanda luar
 * menang, isinya tampil apa adanya). Penanda yang tidak berpasangan
 * (mis. `**` sendirian) tampil sebagai teks biasa, bukan hilang.
 */
object RelayMarkdown {

    /** Satu potongan teks hasil parse — isi SELALU verbatim. */
    sealed class Segment {
        /** Teks biasa. */
        data class Text(val text: String) : Segment()

        /** `**tebal**` — tampil tebal. */
        data class Bold(val text: String) : Segment()

        /** `*miring*` / `_miring_` — tampil miring. */
        data class Italic(val text: String) : Segment()

        /** `` `kode` `` — tampil monospace. */
        data class Code(val text: String) : Segment()

        /** Tautan — [text] tampil (biru + bisa diklik), [url] tujuan. */
        data class Link(val text: String, val url: String) : Segment()
    }

    private val CODE = Regex("`([^`\n]+)`")
    private val MARKDOWN_LINK = Regex("""\[([^\]\n]+)\]\((https?://[^)\s]+)\)""")
    private val BOLD = Regex("""\*\*([^\*\n]+)\*\*""")
    private val ITALIC_ASTERISK = Regex("""\*([^\*\n]+)\*""")
    private val ITALIC_UNDERSCORE = Regex("""_([^_\n]+)_""")
    private val BARE_URL = Regex("""https?://[^\s)>\]]+""")

    /** Karakter yang dibuang dari ujung URL telanjang (tetap tampil sebagai teks). */
    private val TRAILING_URL_PUNCT = setOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"')

    /**
     * Pecah [text] menjadi segmen. Teks kosong → daftar kosong.
     * Teks tanpa penanda apa pun → satu [Segment.Text] utuh.
     */
    fun parse(text: String): List<Segment> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<Segment>()
        val plain = StringBuilder()
        fun flushPlain() {
            if (plain.isNotEmpty()) {
                out += Segment.Text(plain.toString())
                plain.clear()
            }
        }
        var i = 0
        while (i < text.length) {
            val match = nextMatch(text, i)
            if (match == null) {
                plain.append(text.substring(i))
                break
            }
            val (start, end, segment) = match
            if (start > i) plain.append(text.substring(i, start))
            flushPlain()
            out += segment
            i = end
        }
        flushPlain()
        return out
    }

    /** Satu kecocokan: (awal, akhir-eksklusif, segmen). */
    private data class Match(val start: Int, val end: Int, val segment: Segment)

    /**
     * Kecocokan paling awal pada/ sesudah [from] — prioritas:
     * kode → tautan markdown → tebal → miring → URL telanjang.
     * Bila dua pola mulai di posisi yang sama, yang prioritasnya
     * lebih tinggi menang; bila posisi berbeda, yang paling awal menang.
     */
    private fun nextMatch(text: String, from: Int): Match? {
        var best: Match? = null
        fun consider(candidate: Match?) {
            if (candidate == null) return
            val cur = best
            if (cur == null || candidate.start < cur.start) best = candidate
        }
        consider(matchCode(text, from))
        consider(matchMarkdownLink(text, from))
        consider(matchBold(text, from))
        consider(matchItalic(text, from))
        consider(matchBareUrl(text, from))
        return best
    }

    private fun matchCode(text: String, from: Int): Match? {
        val m = CODE.find(text, from) ?: return null
        return Match(m.range.first, m.range.last + 1, Segment.Code(m.groupValues[1]))
    }

    private fun matchMarkdownLink(text: String, from: Int): Match? {
        val m = MARKDOWN_LINK.find(text, from) ?: return null
        return Match(
            m.range.first, m.range.last + 1,
            Segment.Link(text = m.groupValues[1], url = m.groupValues[2]),
        )
    }

    private fun matchBold(text: String, from: Int): Match? {
        val m = BOLD.find(text, from) ?: return null
        // Penjaga batas: "**" yang menempel di tengah kata (mis.
        // "a**b**c") bukan penanda tebal — lewati, cari berikutnya.
        if (!isBoundaryBefore(text, m.range.first)) {
            return matchBold(text, m.range.first + 1)
        }
        return Match(m.range.first, m.range.last + 1, Segment.Bold(m.groupValues[1]))
    }

    private fun matchItalic(text: String, from: Int): Match? {
        // Coba `*...*` dulu, lalu `_..._`; yang paling awal menang.
        val asterisk = matchItalicPattern(text, from, ITALIC_ASTERISK)
        val underscore = matchItalicPattern(text, from, ITALIC_UNDERSCORE)
        return when {
            asterisk == null -> underscore
            underscore == null -> asterisk
            asterisk.start <= underscore.start -> asterisk
            else -> underscore
        }
    }

    private fun matchItalicPattern(text: String, from: Int, pattern: Regex): Match? {
        val m = pattern.find(text, from) ?: return null
        // Penjaga batas kata di kedua sisi penanda — "snake_case"
        // dan "2 * 3" bukan miring. Bila gagal, cari kecocokan
        // berikutnya (bukan langsung menyerah).
        if (!isBoundaryBefore(text, m.range.first) ||
            !isBoundaryAfter(text, m.range.last + 1)
        ) {
            return matchItalicPattern(text, m.range.first + 1, pattern)
        }
        return Match(m.range.first, m.range.last + 1, Segment.Italic(m.groupValues[1]))
    }

    private fun matchBareUrl(text: String, from: Int): Match? {
        val m = BARE_URL.find(text, from) ?: return null
        var end = m.range.last + 1
        var url = m.value
        // Buang tanda baca penutup dari ujung URL (".", ",", ")", …)
        // — tanda itu milik kalimat, bukan tautan.
        while (url.isNotEmpty() && url.last() in TRAILING_URL_PUNCT) {
            url = url.dropLast(1)
            end--
        }
        if (url.isEmpty()) return matchBareUrl(text, m.range.first + 1)
        return Match(m.range.first, end, Segment.Link(text = url, url = url))
    }

    /**
     * True bila posisi [index] adalah awal teks / didahului spasi /
     * tanda baca — bukan di tengah kata. Dipakai penjaga penanda
     * tebal/miring supaya "a**b**" atau "snake_case" tidak salah
     * dianggap format.
     */
    private fun isBoundaryBefore(text: String, index: Int): Boolean {
        if (index <= 0) return true
        val prev = text[index - 1]
        return prev.isWhitespace() || !prev.isLetterOrDigit()
    }

    /** True bila posisi [index] adalah akhir teks / diikuti spasi / tanda baca. */
    private fun isBoundaryAfter(text: String, index: Int): Boolean {
        if (index >= text.length) return true
        val next = text[index]
        return next.isWhitespace() || !next.isLetterOrDigit()
    }
}
