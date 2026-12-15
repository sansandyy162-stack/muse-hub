package com.masdien.musehub.core.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.Collections
import kotlin.concurrent.thread

/**
 * Test integrasi penerus proxy lokal (v1.0.36) dengan proxy
 * upstream PALSU di localhost — membuktikan jalur auth sungguhan:
 * CONNECT + Proxy-Authorization, tunnel byte, request absolut,
 * dan gagal-terlihat (502) saat upstream menolak auth / mati.
 * Tidak ada jaringan keluar; semua soket 127.0.0.1.
 */
class LocalProxyForwarderTest {

    /** Proxy upstream palsu: handler menerima soket + teks header. */
    private class FakeUpstream(
        private val handler: (Socket, String) -> Unit,
    ) {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        val receivedHeaders: MutableList<String> =
            Collections.synchronizedList(mutableListOf())

        @Volatile
        private var running = true

        private val acceptThread = thread(name = "fake-upstream", isDaemon = true) {
            while (running) {
                val socket = try {
                    server.accept()
                } catch (e: Exception) {
                    break
                }
                thread(isDaemon = true) {
                    try {
                        socket.soTimeout = 5_000
                        val header = readHeaderBlock(BufferedInputStream(socket.getInputStream()))
                        if (header != null) {
                            receivedHeaders += header
                            handler(socket, header)
                        }
                    } catch (e: Exception) {
                        // Klien tutup — selesai.
                    } finally {
                        try {
                            socket.close()
                        } catch (e: Exception) {
                            // Abaikan.
                        }
                    }
                }
            }
        }

        fun stop() {
            running = false
            try {
                server.close()
            } catch (e: Exception) {
                // Abaikan.
            }
            acceptThread.join(2_000)
        }

        companion object {
            fun readHeaderBlock(input: BufferedInputStream): String? {
                val buffer = ByteArrayOutputStream()
                val window = IntArray(4) { -1 }
                while (buffer.size() <= 64 * 1024) {
                    val b = input.read()
                    if (b < 0) return null
                    buffer.write(b)
                    window[0] = window[1]
                    window[1] = window[2]
                    window[2] = window[3]
                    window[3] = b
                    if (window[0] == '\r'.code && window[1] == '\n'.code &&
                        window[2] == '\r'.code && window[3] == '\n'.code
                    ) {
                        val all = buffer.toByteArray()
                        return String(all.copyOfRange(0, all.size - 4), Charsets.US_ASCII)
                    }
                }
                return null
            }
        }
    }

    private fun settingsFor(port: Int, username: String = "user1", password: String = "rahasia") =
        ProxySettings(
            enabled = true,
            host = "127.0.0.1",
            port = port,
            username = username,
            password = password,
        )

    /** Sambung ke penerus, kirim [request], baca respons sampai tutup/timeout. */
    private fun roundTrip(forwarderPort: Int, request: String): String {
        Socket("127.0.0.1", forwarderPort).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            try {
                while (true) {
                    val read = socket.getInputStream().read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
            } catch (e: Exception) {
                // Timeout sesudah data diterima — cukup untuk assert.
                if (out.size() == 0) throw e
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }

    @Test
    fun `CONNECT dengan auth benar membentuk tunnel`() {
        val upstream = FakeUpstream { socket, _ ->
            socket.getOutputStream().apply {
                write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
            // Echo tunnel: baca byte, kirim balik.
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val buffer = ByteArray(1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                output.flush()
            }
        }
        val forwarder = LocalProxyForwarder(settingsFor(upstream.port))
        try {
            val localPort = forwarder.start()
            Socket("127.0.0.1", localPort).use { socket ->
                socket.soTimeout = 5_000
                val input = BufferedInputStream(socket.getInputStream())
                socket.getOutputStream().apply {
                    write(
                        "CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n"
                            .toByteArray(Charsets.US_ASCII),
                    )
                    flush()
                }
                val responseHeader = FakeUpstream.readHeaderBlock(input)
                assertTrue(
                    "respons CONNECT harus 200, dapat: $responseHeader",
                    responseHeader?.startsWith("HTTP/1.1 200") == true,
                )
                // Tunnel: kirim byte, harus kembali utuh (echo).
                socket.getOutputStream().apply {
                    write("ping-tunnel".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val echoed = ByteArray("ping-tunnel".length)
                var offset = 0
                while (offset < echoed.size) {
                    val read = input.read(echoed, offset, echoed.size - offset)
                    assertTrue("tunnel tutup sebelum echo lengkap", read > 0)
                    offset += read
                }
                assertEquals("ping-tunnel", String(echoed, Charsets.US_ASCII))
            }
            // Upstream harus menerima Proxy-Authorization yang benar.
            assertEquals(1, upstream.receivedHeaders.size)
            val expectedAuth = "Proxy-Authorization: Basic " +
                Base64.getEncoder().encodeToString("user1:rahasia".toByteArray(Charsets.UTF_8))
            assertTrue(
                "upstream harus menerima auth: ${upstream.receivedHeaders[0]}",
                upstream.receivedHeaders[0].contains(expectedAuth),
            )
            assertTrue(upstream.receivedHeaders[0].startsWith("CONNECT muse.ai:443"))
        } finally {
            forwarder.stop()
            upstream.stop()
        }
    }

    @Test
    fun `CONNECT ditolak auth upstream menjadi 502 terlihat tanpa bocor password`() {
        val upstream = FakeUpstream { socket, _ ->
            socket.getOutputStream().apply {
                write(
                    (
                        "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                            "Proxy-Authenticate: Basic realm=\"proxy\"\r\n" +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII),
                )
                flush()
            }
        }
        val forwarder = LocalProxyForwarder(
            settingsFor(upstream.port, password = "password-salah-rahasia"),
        )
        try {
            val localPort = forwarder.start()
            val response = roundTrip(
                localPort,
                "CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n",
            )
            assertTrue(
                "harus 502 terlihat, dapat: $response",
                response.startsWith("HTTP/1.1 502"),
            )
            assertTrue(response.contains("menolak autentikasi"))
            assertFalse(
                "password tidak boleh bocor ke respons",
                response.contains("password-salah-rahasia"),
            )
        } finally {
            forwarder.stop()
            upstream.stop()
        }
    }

    @Test
    fun `upstream mati menjadi 502 terlihat bukan fallback langsung`() {
        // Port yang pasti tertutup: bind lalu tutup.
        val deadPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use {
            it.localPort
        }
        val forwarder = LocalProxyForwarder(settingsFor(deadPort))
        try {
            val localPort = forwarder.start()
            val response = roundTrip(
                localPort,
                "CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n",
            )
            assertTrue(
                "harus 502 terlihat, dapat: $response",
                response.startsWith("HTTP/1.1 502"),
            )
            assertTrue(response.contains("tidak terjangkau"))
            assertTrue(response.contains("TIDAK memakai koneksi langsung"))
        } finally {
            forwarder.stop()
        }
    }

    @Test
    fun `request absolut diteruskan dengan auth ditambahkan`() {
        val upstream = FakeUpstream { socket, _ ->
            socket.getOutputStream().apply {
                write(
                    (
                        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n" +
                            "Connection: close\r\n\r\nok"
                        ).toByteArray(Charsets.US_ASCII),
                )
                flush()
            }
        }
        val forwarder = LocalProxyForwarder(settingsFor(upstream.port))
        try {
            val localPort = forwarder.start()
            val response = roundTrip(
                localPort,
                "GET http://example.com/halo HTTP/1.1\r\nHost: example.com\r\n\r\n",
            )
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertTrue(response.endsWith("ok"))
            assertEquals(1, upstream.receivedHeaders.size)
            assertTrue(
                upstream.receivedHeaders[0].startsWith("GET http://example.com/halo"),
            )
            val expectedAuth = "Proxy-Authorization: Basic " +
                Base64.getEncoder().encodeToString("user1:rahasia".toByteArray(Charsets.UTF_8))
            assertTrue(upstream.receivedHeaders[0].contains(expectedAuth))
        } finally {
            forwarder.stop()
            upstream.stop()
        }
    }

    @Test
    fun `tanpa auth tidak mengirim Proxy-Authorization`() {
        val upstream = FakeUpstream { socket, _ ->
            socket.getOutputStream().apply {
                write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
        }
        val forwarder = LocalProxyForwarder(
            settingsFor(upstream.port, username = "", password = ""),
        )
        try {
            val localPort = forwarder.start()
            val response = roundTrip(
                localPort,
                "CONNECT muse.ai:443 HTTP/1.1\r\nHost: muse.ai:443\r\n\r\n",
            )
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertEquals(1, upstream.receivedHeaders.size)
            assertFalse(
                "tanpa auth tidak boleh ada header Proxy-Authorization",
                upstream.receivedHeaders[0].contains("Proxy-Authorization"),
            )
        } finally {
            forwarder.stop()
            upstream.stop()
        }
    }

    @Test
    fun `request bentuk origin ditolak 400`() {
        val upstream = FakeUpstream { _, _ -> }
        val forwarder = LocalProxyForwarder(settingsFor(upstream.port))
        try {
            val localPort = forwarder.start()
            val response = roundTrip(
                localPort,
                "GET /path-saja HTTP/1.1\r\nHost: example.com\r\n\r\n",
            )
            assertTrue(
                "harus 400, dapat: $response",
                response.startsWith("HTTP/1.1 400"),
            )
        } finally {
            forwarder.stop()
            upstream.stop()
        }
    }
}
