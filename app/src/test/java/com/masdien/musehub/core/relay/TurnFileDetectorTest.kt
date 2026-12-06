package com.masdien.musehub.core.relay

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test v1.0.19 — deteksi file hasil giliran (murni JVM).
 *
 * (a) URL file di teks balasan → kartu file terlampir;
 * (b) file baru di folder unduhan selama giliran → kartu terlampir;
 * (c) giliran tanpa file → tidak ada kartu.
 */
class TurnFileDetectorTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = File.createTempFile("muse-hub-downloads", "").apply {
            delete()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }

    // ------------------------------------------------------------------
    // (a) tautan file di teks balasan
    // ------------------------------------------------------------------

    @Test
    fun `tautanMarkdownPdf_jadiKartuRemote_namaDariLabel`() {
        val text = "Selesai. File-nya di sini: [Laporan Q4.pdf](https://files.contoh.id/unduh/laporan-q4.pdf) ya."
        val files = TurnFileDetector.extractFileLinks(text)

        assertEquals(1, files.size)
        val file = files[0]
        assertEquals("Laporan Q4.pdf", file.name)
        assertEquals("https://files.contoh.id/unduh/laporan-q4.pdf", file.downloadUrl)
        assertTrue(file.isRemote)
        assertNull(file.sizeBytes)
        assertNull(file.localPath)
    }

    @Test
    fun `urlTelanjangXlsx_namaDariSegmenPath`() {
        val text = "https://cdn.contoh.id/laporan/ringkasan-2026.xlsx sudah jadi."
        val files = TurnFileDetector.extractFileLinks(text)

        assertEquals(1, files.size)
        assertEquals("ringkasan-2026.xlsx", files[0].name)
        assertTrue(files[0].isRemote)
    }

    @Test
    fun `tautanHalamanBiasa_bukanFile_tidakAdaKartu`() {
        val text = "Lihat https://muse.ai/chat/abc123 dan https://contoh.id/tentang untuk detailnya."
        assertEquals(emptyList<RelayRoom.AttachedFile>(), TurnFileDetector.extractFileLinks(text))
    }

    @Test
    fun `blobDanSkemaLain_dikecualikan`() {
        val text = "Unduh blob:https://muse.ai/abc-123 dan data:text/plain;base64,aGVsbG8= ini."
        assertEquals(emptyList<RelayRoom.AttachedFile>(), TurnFileDetector.extractFileLinks(text))
    }

    @Test
    fun `urlDownloadTanpaEkstensi_tetapDianggapFile`() {
        val text = "Ambil di https://api.contoh.id/download/98765 ya."
        val files = TurnFileDetector.extractFileLinks(text)

        assertEquals(1, files.size)
        assertEquals("98765", files[0].name)
    }

    @Test
    fun `urlSama_markdownDanTelanjang_hanyaSekali`() {
        val url = "https://files.contoh.id/data.pdf"
        val text = "Lihat [Data](https://files.contoh.id/data.pdf) atau langsung $url"
        val files = TurnFileDetector.extractFileLinks(text)

        assertEquals(1, files.size)
        assertEquals("Data.pdf", files[0].name)
    }

    @Test
    fun `teksTanpaTautan_tidakAdaKartu`() {
        assertEquals(
            emptyList<RelayRoom.AttachedFile>(),
            TurnFileDetector.extractFileLinks("Halo semua, ini balasan biasa tanpa file."),
        )
    }

    // ------------------------------------------------------------------
    // (b) snapshot folder unduhan
    // ------------------------------------------------------------------

    @Test
    fun `fileBaruSelamaGiliran_terlampirSebagaiLokal_denganUkuranDanPath`() {
        val detector = TurnFileDetector(dir)
        val before = detector.snapshot()
        // File "muncul" selama giliran (dibuat setelah snapshot awal).
        val fresh = File(dir, "hasil-agen.pdf").apply { writeBytes(ByteArray(1234) { 7 }) }

        val files = detector.detect("Balasan tanpa tautan.", before)

        assertEquals(1, files.size)
        val file = files[0]
        assertEquals("hasil-agen.pdf", file.name)
        assertEquals(1234L, file.sizeBytes)
        assertEquals(fresh.absolutePath, file.localPath)
        assertTrue(file.isLocal)
        assertNull(file.downloadUrl)
    }

    @Test
    fun `fileLamaSebelumGiliran_tidakTerlampir`() {
        File(dir, "lama.pdf").apply { writeBytes(ByteArray(10)) }
        val detector = TurnFileDetector(dir)
        val before = detector.snapshot()

        val files = detector.detect("Balasan tanpa tautan.", before)

        assertEquals(emptyList<RelayRoom.AttachedFile>(), files)
    }

    @Test
    fun `fileYangSama_hanyaDiklaimSatuGiliran_dalamSatuRound`() {
        val detector = TurnFileDetector(dir)
        val before = detector.snapshot()
        File(dir, "hasil-agen.pdf").apply { writeBytes(ByteArray(10)) }

        // Giliran pertama mengklaim file itu…
        val first = detector.detect("Balasan pertama.", before)
        assertEquals(1, first.size)
        // …giliran paralel kedua di round yang sama tidak boleh
        // mengklaimnya lagi (tidak muncul di dua kartu).
        val second = detector.detect("Balasan kedua.", before)
        assertEquals(emptyList<RelayRoom.AttachedFile>(), second)
    }

    @Test
    fun `detectorTanpaFolder_hanyaTautanTeks`() {
        val detector = TurnFileDetector(null)
        val before = detector.snapshot()
        val files = detector.detect(
            "File: [Data.csv](https://files.contoh.id/data.csv)",
            before,
        )

        assertEquals(1, files.size)
        assertEquals("Data.csv", files[0].name)
        assertTrue(files[0].isRemote)
    }

    @Test
    fun `tautanDanFileLokal_digabung_tautanDulu`() {
        val detector = TurnFileDetector(dir)
        val before = detector.snapshot()
        File(dir, "lokal.pdf").apply { writeBytes(ByteArray(5)) }
        val files = detector.detect(
            "Lihat [Ringkasan.pdf](https://files.contoh.id/ringkasan.pdf).",
            before,
        )

        assertEquals(2, files.size)
        assertTrue(files[0].isRemote)
        assertEquals("Ringkasan.pdf", files[0].name)
        assertTrue(files[1].isLocal)
        assertEquals("lokal.pdf", files[1].name)
    }
}
