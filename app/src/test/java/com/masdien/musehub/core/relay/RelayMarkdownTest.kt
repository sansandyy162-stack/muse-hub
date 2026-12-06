package com.masdien.musehub.core.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit test v1.0.20 — parser markdown ringkas ([RelayMarkdown]).
 * Murni JVM.
 *
 * Yang diuji:
 * - **tebal**, *miring*, `kode`, tautan markdown + URL telanjang;
 * - huruf besar/kecil + spasi + tanda baca dipertahankan VERBATIM
 *   (tidak ada normalisasi case di mana pun di jalur ini);
 * - penanda yang tidak berpasangan tampil sebagai teks biasa;
 * - `snake_case` dan `2 * 3` tidak salah jadi miring;
 * - tanda baca penutup URL telanjang bukan bagian tautan.
 */
class RelayMarkdownTest {

    private fun text(s: String) = RelayMarkdown.Segment.Text(s)
    private fun bold(s: String) = RelayMarkdown.Segment.Bold(s)
    private fun italic(s: String) = RelayMarkdown.Segment.Italic(s)
    private fun code(s: String) = RelayMarkdown.Segment.Code(s)
    private fun link(t: String, u: String) = RelayMarkdown.Segment.Link(t, u)

    @Test
    fun `teksBiasa_satuSegmenText_utuh`() {
        assertEquals(
            listOf(text("Halo semua, lanjut ya.")),
            RelayMarkdown.parse("Halo semua, lanjut ya."),
        )
    }

    @Test
    fun `teksKosong_daftarKosong`() {
        assertEquals(emptyList<RelayMarkdown.Segment>(), RelayMarkdown.parse(""))
    }

    @Test
    fun `bold_direnderBold_caseDipertahankan`() {
        assertEquals(
            listOf(text("Ini "), bold("PENTING Sekali"), text(" ya.")),
            RelayMarkdown.parse("Ini **PENTING Sekali** ya."),
        )
    }

    @Test
    fun `italicAsterisk_danUnderscore_direnderItalic`() {
        assertEquals(
            listOf(italic("miring"), text(" dan "), italic("juga")),
            RelayMarkdown.parse("*miring* dan _juga_"),
        )
    }

    @Test
    fun `code_direnderCode_verbatim`() {
        assertEquals(
            listOf(text("ketik "), code("git push"), text(" dulu")),
            RelayMarkdown.parse("ketik `git push` dulu"),
        )
    }

    @Test
    fun `tautanMarkdown_labelTampil_urlTujuan`() {
        assertEquals(
            listOf(
                text("buka "),
                link("rilis v1.0.20", "https://github.com/a/b/releases/tag/v1.0.20"),
                text(" ya"),
            ),
            RelayMarkdown.parse(
                "buka [rilis v1.0.20](https://github.com/a/b/releases/tag/v1.0.20) ya",
            ),
        )
    }

    @Test
    fun `urlTelanjang_jadiTautan_tandaBacaPenutupBukanBagianTautan`() {
        assertEquals(
            listOf(
                text("lihat "),
                link("https://example.com/laporan.pdf", "https://example.com/laporan.pdf"),
                text("."),
            ),
            RelayMarkdown.parse("lihat https://example.com/laporan.pdf."),
        )
    }

    @Test
    fun `hurufBesarKecilCampuran_tidakDiubah`() {
        val parsed = RelayMarkdown.parse("HeLLo **WORLD** dan *MiXeD* https://eXaMpLe.CoM/AbC")
        assertEquals(
            listOf(
                text("HeLLo "),
                bold("WORLD"),
                text(" dan "),
                italic("MiXeD"),
                text(" "),
                link("https://eXaMpLe.CoM/AbC", "https://eXaMpLe.CoM/AbC"),
            ),
            parsed,
        )
    }

    @Test
    fun `penandaTidakBerpasangan_tampilSebagaiTeksBiasa`() {
        assertEquals(
            listOf(text("ini ** sendirian tanpa penutup")),
            RelayMarkdown.parse("ini ** sendirian tanpa penutup"),
        )
    }

    @Test
    fun `snakeCase_danPerkalian_bukanItalic`() {
        assertEquals(
            listOf(text("nama_file dan 2 * 3 = 6")),
            RelayMarkdown.parse("nama_file dan 2 * 3 = 6"),
        )
    }

    @Test
    fun `boldDiDalamKalimat_prioritasAtasItalicDiPosisiSama`() {
        assertEquals(
            listOf(bold("tebal")),
            RelayMarkdown.parse("**tebal**"),
        )
    }

    @Test
    fun `spasiUjungDelta_dipertahankan`() {
        // Parser tidak pernah memangkas isi segmen (trim hanya di
        // ujung pesan saat dicatat — lihat appendMessage).
        val parsed = RelayMarkdown.parse("Halo **Dhy ** lanjut")
        assertTrue(parsed.any { it is RelayMarkdown.Segment.Bold })
        assertEquals("Dhy ", (parsed[1] as RelayMarkdown.Segment.Bold).text)
    }
}
