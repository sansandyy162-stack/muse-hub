package com.masdien.musehub.core.relay

import java.io.File
import java.net.URLDecoder
import java.util.Collections

/**
 * Deteksi file hasil giliran relay (v1.0.19 — "file hasil agen juga
 * dikirim di room").
 *
 * BATAS YANG TERBUKTI DARI KODE: balasan native HANYA teks
 * (`delta.text_append` / `delta.message_done` di MuseEventParser —
 * tidak ada event attachment/file di protokol). Maka file HANYA bisa
 * dideteksi dari dua sumber yang bisa dibuktikan:
 *
 * (a) TAUTAN FILE DI TEKS BALASAN — [extractFileLinks]: tautan
 *     http(s) di balasan (markdown `[label](url)` + URL telanjang)
 *     yang bentuknya tautan file: path diakhiri ekstensi file yang
 *     dikenal, atau mengandung "/download". Tautan halaman biasa
 *     (tanpa ekstensi, tanpa penanda unduh) BUKAN file — tidak
 *     dijadikan kartu. `blob:` / `data:` / skema non-http(s)
 *     dikecualikan (tidak bisa diunduh dari aplikasi).
 *     CATATAN JUJUR: bentuk tautan file dari Muse belum pernah
 *     dilihat langsung di balasan live (belum ada sampel) — aturan
 *     ini memakai pola umum (nama file di path / endpoint unduh).
 *     Bila balasan live memakai bentuk tautan lain, kirim sampel
 *     teks balasannya supaya aturan ini diperluas.
 * (b) FILE BARU DI FOLDER UNDUHAN — [snapshot]/[detect]: folder
 *     "Muse Hub" di Downloads dipotret sebelum giliran dan
 *     dibandingkan sesudahnya; file yang baru muncul / berubah
 *     selama giliran itu (dan masih ada di disk, ukuran > 0)
 *     dilampirkan sebagai kartu lokal. Giliran native sendiri
 *     TIDAK mengunduh apa pun — sumber ini praktis hanya terpicu
 *     bila ada yang mendarat di folder itu selama giliran berjalan
 *     (mis. admin mengunduh dari tab WebView di saat yang sama).
 *
 * JANGAN mengarang file: hanya file yang terverifikasi ada di disk
 * (b) atau URL unduh valid dari balasan (a) yang dilampirkan; bila
 * tidak ada, tidak ada kartu.
 *
 * Satu instance dipakai untuk SATU round (dibuat [RelayEngine]
 * per [RelayEngine.startRound] dan dipakai bersama semua giliran
 * paralel round itu): [claimedPaths] memastikan satu file lokal
 * hanya diklaim SATU giliran — tidak muncul di dua kartu sekaligus
 * bila dua giliran paralel sama-sama melihatnya muncul.
 *
 * MURNI JVM (tanpa Context Android) supaya bisa di-unit-test:
 * folder unduhan disuntik sebagai [File] (null = tidak ada
 * deteksi snapshot, hanya tautan teks).
 */
class TurnFileDetector(private val downloadsDir: File?) {

    /** Satu file di folder unduhan: ukuran + waktu ubah terakhir. */
    data class FileFingerprint(val sizeBytes: Long, val lastModifiedMs: Long)

    /** Potret folder unduhan pada satu saat. */
    data class Snapshot(
        val files: Map<String, FileFingerprint>,
        val atMs: Long,
    )

    /** Jalur absolut file lokal yang sudah diklaim giliran round ini. */
    private val claimedPaths: MutableSet<String> =
        Collections.synchronizedSet(mutableSetOf())

    /** Potret folder unduhan sekarang (kosong bila folder tidak ada). */
    fun snapshot(): Snapshot {
        val dir = downloadsDir
        val map = mutableMapOf<String, FileFingerprint>()
        if (dir != null && dir.isDirectory) {
            runCatching { dir.listFiles() } .getOrNull()?.forEach { file ->
                if (file.isFile) {
                    map[file.name] = FileFingerprint(file.length(), file.lastModified())
                }
            }
        }
        return Snapshot(map, System.currentTimeMillis())
    }

    /**
     * Deteksi file dari [replyText] + perubahan folder sejak
     * [before]: tautan file di teks (urutan kemunculan) + file lokal
     * baru (urutan muncul). File lokal yang sudah diklaim giliran
     * lain di round ini tidak dikembalikan lagi.
     */
    fun detect(replyText: String, before: Snapshot): List<RelayRoom.AttachedFile> {
        val out = ArrayList<RelayRoom.AttachedFile>()
        out += extractFileLinks(replyText)
        val after = snapshot()
        val fresh = after.files.entries
            .filter { (name, fp) ->
                val old = before.files[name]
                // Baru (nama belum ada) ATAU berubah (ukuran/waktu
                // ubah beda) DAN disentuh selama jendela giliran.
                (old == null || old != fp) &&
                    fp.sizeBytes > 0 &&
                    fp.lastModifiedMs >= before.atMs - CLOCK_TOLERANCE_MS
            }
            .sortedBy { it.value.lastModifiedMs }
        for ((name, fp) in fresh) {
            val file = File(downloadsDir, name)
            val path = file.absolutePath
            if (!file.isFile || !file.exists()) continue
            if (!claimedPaths.add(path)) continue
            out += RelayRoom.AttachedFile(
                name = name,
                sizeBytes = fp.sizeBytes,
                localPath = path,
            )
        }
        return out
    }

    companion object {
        /** Toleransi granularity waktu-ubah filesystem (1 detik). */
        private const val CLOCK_TOLERANCE_MS = 1_000L

        /** Ekstensi yang dianggap tautan file (tanpa titik, huruf kecil). */
        val FILE_EXTENSIONS = setOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "csv", "txt", "md", "json", "xml", "log", "sql",
            "zip", "rar", "7z", "tar", "gz",
            "apk",
            "png", "jpg", "jpeg", "webp", "gif", "bmp", "heic",
            "mp4", "mov", "webm", "mkv",
            "mp3", "wav", "m4a", "ogg",
            "epub", "pages", "numbers", "key",
        )

        private val MARKDOWN_LINK = Regex("""\[([^\]]+)\]\((https?://[^)\s]+)\)""")
        private val BARE_URL = Regex("""https?://[^\s)>\]"]+""")

        /**
         * Tautan file di [text] — MURNI (tanpa I/O). Urutan = urutan
         * kemunculan di teks; URL yang sama hanya sekali (tautan
         * markdown + telanjang yang sama tidak diduplikasi).
         * Bukan file: tautan halaman biasa, `blob:`/`data:`/skema
         * non-http(s), URL tanpa nama file yang bisa dipakai.
         */
        fun extractFileLinks(text: String): List<RelayRoom.AttachedFile> {
            val byUrl = LinkedHashMap<String, RelayRoom.AttachedFile>()
            // 1) Tautan markdown [label](url) — label jadi nama bila
            //    mirip nama file.
            for (match in MARKDOWN_LINK.findAll(text)) {
                val label = match.groupValues[1].trim()
                val url = cleanUrl(match.groupValues[2])
                fileFromUrl(url, label)?.let { byUrl.putIfAbsent(url, it) }
            }
            // 2) URL telanjang — nama dari segmen terakhir path.
            for (match in BARE_URL.findAll(text)) {
                val url = cleanUrl(match.value)
                if (byUrl.containsKey(url)) continue
                fileFromUrl(url, null)?.let { byUrl.putIfAbsent(url, it) }
            }
            return byUrl.values.toList()
        }

        /** True bila [url] bentuknya tautan file yang bisa diunduh. */
        fun isFileUrl(url: String): Boolean = fileFromUrl(url, null) != null

        /**
         * Satu kandidat URL → [RelayRoom.AttachedFile] (remote) atau
         * null bila bukan tautan file. [label] = label markdown bila
         * ada (dipakai sebagai nama bila mirip nama file).
         */
        fun fileFromUrl(rawUrl: String, label: String?): RelayRoom.AttachedFile? {
            val url = rawUrl.trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) return null
            val noQuery = url.substringBefore('?').substringBefore('#')
            val path = try {
                java.net.URL(noQuery).path ?: ""
            } catch (e: Exception) {
                return null
            }
            val segments = path.split('/').filter { it.isNotBlank() }
            if (segments.isEmpty()) return null
            val last = decodeSegment(segments.last())
            val ext = last.substringAfterLast('.', "").lowercase()
            val isDownloadPath = path.lowercase().contains("/download")
            if (ext !in FILE_EXTENSIONS && !isDownloadPath) return null
            // Label tanpa ekstensi tapi masuk akal ("Data") + URL
            // punya ekstensi dikenal → gabung ("Data.pdf") supaya
            // kartu memakai kata si agen, bukan segmen path mentah.
            val name = label?.takeIf { looksLikeFilename(it) }
                ?: label?.takeIf { it.length in 2..60 && ext in FILE_EXTENSIONS }
                    ?.let { "$it.$ext" }
                ?: last.ifBlank { null }
                ?: return null
            return RelayRoom.AttachedFile(
                name = name.take(100),
                sizeBytes = null,
                downloadUrl = url,
            )
        }

        /** True bila [label] mirip nama file (punya ekstensi). */
        private fun looksLikeFilename(label: String): Boolean {
            val clean = label.trim()
            if (clean.isEmpty() || clean.length > 100) return false
            val ext = clean.substringAfterLast('.', "").lowercase()
            return clean.contains('.') && ext in FILE_EXTENSIONS
        }

        /** Buang tanda baca akhir yang menempel dari teks (")", ".", ","). */
        private fun cleanUrl(raw: String): String {
            var url = raw.trim()
            while (url.isNotEmpty() && url.last() in ".,;:!?)]}'\"") {
                url = url.dropLast(1)
            }
            return url
        }

        /** Decode segmen path URL (%20 dsb.) — gagal = apa adanya. */
        private fun decodeSegment(segment: String): String = try {
            URLDecoder.decode(segment, "UTF-8")
        } catch (e: Exception) {
            segment
        }
    }
}
