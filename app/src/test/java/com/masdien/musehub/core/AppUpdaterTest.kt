package com.masdien.musehub.core

import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit test v1.0.17 — [AppUpdater] + [UpdateChecker.resolveCheckResult]
 * (murni JVM, tanpa Android).
 *
 * Yang diuji:
 * - Keputusan hasil cek: gagal jaringan dibedakan dari "sudah terbaru"
 *   (pelajaran bug repo privat — null dulu berarti keduanya).
 * - Dialog otomatis: versi yang ditolak tidak ditampilkan lagi.
 * - Nama file APK update.
 * - Unduh APK lewat server HTTP lokal (ServerSocket java.base —
 *   tanpa modul JDK tambahan): sukses + progres, 404, dan pembatalan
 *   menghapus file setengah jadi.
 */
class AppUpdaterTest {

    // ------------------------------------------------------------------
    // Keputusan hasil cek (UpdateChecker.resolveCheckResult)
    // ------------------------------------------------------------------

    @Test
    fun checkFailedWhenFetchFails() {
        val result = UpdateChecker.resolveCheckResult(found = null, currentVersion = "1.0.16")
        assertTrue(result is UpdateChecker.UpdateCheckResult.CheckFailed)
    }

    @Test
    fun updateAvailableWhenNewer() {
        val info = UpdateChecker.UpdateInfo("1.0.17", "https://example.invalid/app.apk")
        val result = UpdateChecker.resolveCheckResult(info, "1.0.16")
        assertTrue(result is UpdateChecker.UpdateCheckResult.UpdateAvailable)
        assertEquals(
            info,
            (result as UpdateChecker.UpdateCheckResult.UpdateAvailable).info,
        )
    }

    @Test
    fun upToDateWhenSameVersion() {
        val info = UpdateChecker.UpdateInfo("1.0.16", "https://example.invalid/app.apk")
        val result = UpdateChecker.resolveCheckResult(info, "1.0.16")
        assertTrue(result is UpdateChecker.UpdateCheckResult.UpToDate)
    }

    @Test
    fun upToDateWhenOlderVersion() {
        val info = UpdateChecker.UpdateInfo("1.0.15", "https://example.invalid/app.apk")
        val result = UpdateChecker.resolveCheckResult(info, "1.0.16")
        assertTrue(result is UpdateChecker.UpdateCheckResult.UpToDate)
    }

    @Test
    fun updateAvailableComparesNumerically() {
        // "1.0.9" < "1.0.10" — per segmen angka, bukan string.
        val info = UpdateChecker.UpdateInfo("1.0.10", "https://example.invalid/app.apk")
        val result = UpdateChecker.resolveCheckResult(info, "1.0.9")
        assertTrue(result is UpdateChecker.UpdateCheckResult.UpdateAvailable)
    }

    // ------------------------------------------------------------------
    // Dialog otomatis: jangan nagih versi yang ditolak
    // ------------------------------------------------------------------

    @Test
    fun autoDialogShowsWhenNeverDismissed() {
        val info = UpdateChecker.UpdateInfo("1.0.17", "https://example.invalid/app.apk")
        assertTrue(AppUpdater.shouldShowAutoUpdateDialog(null, info))
    }

    @Test
    fun autoDialogHiddenForDismissedVersion() {
        val info = UpdateChecker.UpdateInfo("1.0.17", "https://example.invalid/app.apk")
        assertFalse(AppUpdater.shouldShowAutoUpdateDialog("1.0.17", info))
    }

    @Test
    fun autoDialogShowsAgainForNewerVersion() {
        val info = UpdateChecker.UpdateInfo("1.0.18", "https://example.invalid/app.apk")
        assertTrue(AppUpdater.shouldShowAutoUpdateDialog("1.0.17", info))
    }

    // ------------------------------------------------------------------
    // Nama file APK
    // ------------------------------------------------------------------

    @Test
    fun apkFileName() {
        assertEquals("MuseHub-1.0.17.apk", AppUpdater.apkFileName("1.0.17"))
        assertEquals("MuseHub-latest.apk", AppUpdater.apkFileName("   "))
        assertEquals("MuseHub-1.0.17_beta.apk", AppUpdater.apkFileName("1.0.17/beta"))
    }

    // ------------------------------------------------------------------
    // Unduh APK lewat server HTTP lokal
    // ------------------------------------------------------------------

    private lateinit var tmpDir: File
    private var server: LocalHttpServer? = null

    @Before
    fun setUp() {
        tmpDir = Files.createTempDirectory("app-updater-test").toFile()
    }

    @After
    fun tearDown() {
        server?.stop()
        server = null
        tmpDir.deleteRecursively()
    }

    @Test
    fun downloadSuccessWritesFileAndReportsProgress() = runBlocking {
        val body = ByteArray(256 * 1024) { (it % 251).toByte() }
        server = LocalHttpServer(mapOf("/app.apk" to LocalHttpServer.Route(200, body))).also {
            it.start()
        }
        val dest = File(tmpDir, "MuseHub-1.0.17.apk")
        val progress = ArrayList<Pair<Long, Long>>()
        val result = AppUpdater.downloadApk(server!!.url("/app.apk"), dest) { d, t ->
            progress.add(d to t)
        }
        assertTrue(result is DownloadResult.Success)
        assertTrue(dest.exists())
        assertEquals(body.size.toLong(), dest.length())
        assertTrue(dest.readBytes().contentEquals(body))
        assertTrue(progress.isNotEmpty())
        val (lastDownloaded, lastTotal) = progress.last()
        assertEquals(body.size.toLong(), lastDownloaded)
        assertEquals(body.size.toLong(), lastTotal)
    }

    @Test
    fun downloadHttp404FailsWithoutLeavingFile() = runBlocking {
        server = LocalHttpServer(
            mapOf("/app.apk" to LocalHttpServer.Route(404, ByteArray(0))),
        ).also { it.start() }
        val dest = File(tmpDir, "MuseHub-1.0.17.apk")
        val result = AppUpdater.downloadApk(server!!.url("/app.apk"), dest) { _, _ -> }
        assertTrue(result is DownloadResult.Failed)
        assertFalse(dest.exists())
    }

    @Test
    fun downloadCancellationDeletesPartialFile() = runBlocking {
        // Server meneteskan 100 byte tiap 200 ms — unduhan 100 KB butuh
        // ~200 detik; test membatalkan setelah ~700 ms.
        val body = ByteArray(100 * 1024) { 7 }
        server = LocalHttpServer(
            mapOf("/slow.apk" to LocalHttpServer.Route(200, body, dripMsPerChunk = 200)),
        ).also { it.start() }
        val dest = File(tmpDir, "MuseHub-1.0.17.apk")
        val job = launch(Dispatchers.IO) {
            AppUpdater.downloadApk(server!!.url("/slow.apk"), dest) { _, _ -> }
        }
        delay(700)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(dest.exists())
    }

    /**
     * Server HTTP/1.1 minimal di atas ServerSocket (java.base) —
     * cukup untuk menguji [AppUpdater.downloadApk] tanpa dependensi
     * server tambahan. Satu thread accept; tiap koneksi ditangani
     * thread sendiri. [Route.dripMsPerChunk] > 0 = kirim body
     * 100 byte per jeda (untuk tes pembatalan).
     */
    private class LocalHttpServer(
        private val routes: Map<String, Route>,
    ) {
        data class Route(
            val status: Int,
            val body: ByteArray,
            val dripMsPerChunk: Long = 0L,
        )

        private val serverSocket = ServerSocket(0)
        private val acceptThread = Thread {
            while (!serverSocket.isClosed) {
                try {
                    val socket = serverSocket.accept()
                    Thread { handle(socket) }.start()
                } catch (e: Exception) {
                    // Socket ditutup saat stop() — keluar diam-diam.
                    break
                }
            }
        }.apply { isDaemon = true }

        val port: Int get() = serverSocket.localPort

        fun start() = acceptThread.start()

        fun stop() {
            runCatching { serverSocket.close() }
        }

        fun url(path: String): String = "http://127.0.0.1:$port$path"

        private fun handle(socket: Socket) {
            socket.use { s ->
                val input = s.getInputStream().bufferedReader()
                val requestLine = input.readLine() ?: return
                val path = requestLine.split(" ").getOrNull(1) ?: "/"
                // Baca header sampai baris kosong.
                var line: String?
                do {
                    line = input.readLine()
                } while (line != null && line.isNotEmpty())
                val route = routes[path] ?: Route(404, ByteArray(0))
                val out = s.getOutputStream()
                val statusText = if (route.status == 200) "OK" else "Not Found"
                val header = "HTTP/1.1 ${route.status} $statusText\r\n" +
                    "Content-Length: ${route.body.size}\r\n" +
                    "Content-Type: application/vnd.android.package-archive\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.UTF_8))
                out.flush()
                if (route.dripMsPerChunk > 0) {
                    var offset = 0
                    while (offset < route.body.size) {
                        val end = minOf(offset + 100, route.body.size)
                        out.write(route.body, offset, end - offset)
                        out.flush()
                        offset = end
                        Thread.sleep(route.dripMsPerChunk)
                    }
                } else {
                    out.write(route.body)
                    out.flush()
                }
            }
        }
    }
}
