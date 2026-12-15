package com.masdien.musehub.core.proxy

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * Penerus proxy lokal (v1.0.36) — jembatan autentikasi proxy.
 *
 * Kenapa ada: Chromium/WebView di Android tidak punya cara resmi
 * menyuplai kredensial proxy dari konfigurasi aplikasi
 * (`ProxyController` hanya menerima aturan host:port), dan
 * `HttpURLConnection` untuk tunnel HTTPS juga tidak bisa diandalkan
 * mengirim `Proxy-Authorization`. Jadi semua jalur aplikasi
 * (WebView via ProxyController, OkHttp native, HttpURLConnection)
 * diarahkan ke penerus ini di `127.0.0.1:<port acak>` TANPA auth,
 * lalu penerus yang menyambung ke proxy upstream milik user DENGAN
 * `Proxy-Authorization: Basic ...`.
 *
 * Keuntungan lain: gagal = terlihat. Bila upstream tidak terjangkau
 * atau menolak auth, penerus menjawab `502` dengan penyebabnya —
 * tidak ada jalur yang diam-diam jatuh ke koneksi langsung (IP asli
 * tidak bocor tanpa user tahu).
 *
 * Murni JVM (`java.net`) supaya bisa di-unit-test dengan proxy
 * upstream palsu di CI. Kredensial TIDAK PERNAH dicatat ke log —
 * file ini sengaja tanpa logging sama sekali.
 *
 * Protokol yang ditangani:
 * - `CONNECT host:port` (HTTPS/WSS) → CONNECT ke upstream dengan
 *   auth → tunnel byte dua arah.
 * - Request HTTP bentuk absolut (`GET http://host/path`) →
 *   diteruskan ke upstream dengan auth ditambahkan.
 * - Bentuk lain → `400`.
 */
class LocalProxyForwarder(
    private val settings: ProxySettings,
) {
    private var serverSocket: ServerSocket? = null
    private val activeSockets: MutableSet<Socket> =
        Collections.synchronizedSet(mutableSetOf())
    private val pool = Executors.newCachedThreadPool(ThreadFactory { runnable ->
        Thread(runnable, "proxy-forwarder").apply { isDaemon = true }
    })

    @Volatile
    private var running = false

    /** Port lokal yang didengarkan; -1 bila belum jalan. */
    val localPort: Int get() = serverSocket?.localPort ?: -1

    val isRunning: Boolean get() = running

    /**
     * Mulai mendengarkan di 127.0.0.1 port acak. Return port-nya.
     * Lempar [IOException] bila bind gagal — pemanggil wajib
     * memperlakukannya sebagai error terlihat, bukan fallback
     * koneksi langsung.
     */
    @Throws(IOException::class)
    fun start(): Int {
        check(!running) { "LocalProxyForwarder sudah jalan" }
        val server = ServerSocket(0, BACKLOG, InetAddress.getByName("127.0.0.1"))
        serverSocket = server
        running = true
        pool.execute {
            while (running) {
                val client = try {
                    server.accept()
                } catch (e: IOException) {
                    // Server socket ditutup (stop) atau accept gagal —
                    // keluar dari loop; koneksi baru akan ditolak
                    // (connection refused = gagal terlihat).
                    break
                }
                pool.execute { handleClient(client) }
            }
        }
        return server.localPort
    }

    /** Berhenti: tutup listener + semua koneksi aktif. */
    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (e: IOException) {
            // Abaikan — sedang berhenti.
        }
        serverSocket = null
        synchronized(activeSockets) {
            for (socket in activeSockets.toList()) {
                try {
                    socket.close()
                } catch (e: IOException) {
                    // Abaikan.
                }
            }
            activeSockets.clear()
        }
        pool.shutdownNow()
    }

    private fun handleClient(client: Socket) {
        activeSockets += client
        var upstream: Socket? = null
        try {
            client.tcpNoDelay = true
            client.keepAlive = true
            client.soTimeout = HEADER_TIMEOUT_MS
            val clientIn = BufferedInputStream(client.getInputStream())
            val header = readHeaderBlock(clientIn) ?: run {
                client.close()
                return
            }
            val lines = header.text.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty()
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeError(client, 400, "Request proxy tidak valid.")
                return
            }
            val method = parts[0].uppercase()
            val target = parts[1]
            val isConnect = method == "CONNECT"
            val isAbsolute = target.startsWith("http://", ignoreCase = true) ||
                target.startsWith("https://", ignoreCase = true)
            if (!isConnect && !isAbsolute) {
                writeError(client, 400, "Request proxy tidak valid (bentuk target tidak dikenal).")
                return
            }

            upstream = connectUpstream(client)
            if (upstream == null) return // error sudah ditulis ke client
            activeSockets += upstream
            val upstreamOut = upstream.getOutputStream()
            val upstreamIn = BufferedInputStream(upstream.getInputStream())

            if (isConnect) {
                handleConnect(client, clientIn, upstream, upstreamIn, upstreamOut, target, header.leftover)
            } else {
                handleAbsoluteUri(client, clientIn, upstream, upstreamIn, upstreamOut, lines, header.leftover)
            }
        } catch (e: IOException) {
            // Klien/upstream putus di tengah — tutup saja. Tidak ada
            // fallback apa pun di sini.
            try {
                client.close()
            } catch (ignored: IOException) {
                // Abaikan.
            }
        } finally {
            activeSockets -= client
            upstream?.let { activeSockets -= it }
            try {
                client.close()
            } catch (ignored: IOException) {
                // Abaikan.
            }
            try {
                upstream?.close()
            } catch (ignored: IOException) {
                // Abaikan.
            }
        }
    }

    /** Sambung ke proxy upstream; null + error 502 ke client bila gagal. */
    private fun connectUpstream(client: Socket): Socket? {
        return try {
            Socket().apply {
                tcpNoDelay = true
                keepAlive = true
                connect(
                    java.net.InetSocketAddress(settings.host.trim(), settings.port),
                    CONNECT_TIMEOUT_MS,
                )
            }
        } catch (e: IOException) {
            writeError(
                client,
                502,
                "Proxy tidak terjangkau (${settings.host.trim()}:${settings.port}). " +
                    "Periksa server proxy, host/port di Setting, dan koneksi internet. " +
                    "Aplikasi TIDAK memakai koneksi langsung selama proxy aktif.",
            )
            null
        }
    }

    private fun handleConnect(
        client: Socket,
        clientIn: InputStream,
        upstream: Socket,
        upstreamIn: BufferedInputStream,
        upstreamOut: OutputStream,
        target: String,
        leftover: ByteArray,
    ) {
        val request = buildString {
            append("CONNECT ").append(target).append(" HTTP/1.1\r\n")
            append("Host: ").append(target).append("\r\n")
            append("Proxy-Connection: keep-alive\r\n")
            proxyAuthorizationHeader()?.let { append(it).append("\r\n") }
            append("\r\n")
        }
        upstreamOut.write(request.toByteArray(Charsets.US_ASCII))
        upstreamOut.flush()

        upstream.soTimeout = HEADER_TIMEOUT_MS
        val response = readHeaderBlock(upstreamIn)
        val status = response?.text
            ?.lineSequence()?.firstOrNull()
            ?.split(' ')?.getOrNull(1)?.toIntOrNull()
        if (status != 200) {
            val detail = when (status) {
                407 -> "Proxy menolak autentikasi (HTTP 407). Periksa username/password proxy di Setting."
                null -> "Proxy tidak menjawab CONNECT. Periksa server proxy."
                else -> "Proxy menolak koneksi (HTTP $status)."
            }
            writeError(client, 502, "$detail Aplikasi TIDAK memakai koneksi langsung selama proxy aktif.")
            return
        }
        // Tunnel terbentuk.
        client.getOutputStream().apply {
            write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            flush()
        }
        client.soTimeout = 0
        upstream.soTimeout = 0
        // Byte yang sudah terlanjur terbaca melewati header harus
        // diteruskan dulu sebelum tunnel mentah dimulai.
        if (leftover.isNotEmpty()) {
            upstreamOut.write(leftover)
            upstreamOut.flush()
        }
        if (response.leftover.isNotEmpty()) {
            client.getOutputStream().write(response.leftover)
            client.getOutputStream().flush()
        }
        tunnel(client, clientIn, upstream, upstreamIn)
    }

    private fun handleAbsoluteUri(
        client: Socket,
        clientIn: InputStream,
        upstream: Socket,
        upstreamIn: BufferedInputStream,
        upstreamOut: OutputStream,
        requestLines: List<String>,
        leftover: ByteArray,
    ) {
        val forwarded = buildString {
            append(requestLines.first()).append("\r\n")
            for (line in requestLines.drop(1)) {
                if (line.isEmpty()) continue
                val name = line.substringBefore(':').trim().lowercase()
                // Buang header hop-by-hop + auth lama dari klien;
                // auth upstream ditambahkan dari setting aplikasi.
                if (name == "proxy-authorization" || name == "proxy-connection" ||
                    name == "connection"
                ) {
                    continue
                }
                append(line).append("\r\n")
            }
            proxyAuthorizationHeader()?.let { append(it).append("\r\n") }
            append("Proxy-Connection: close\r\n")
            append("\r\n")
        }
        upstreamOut.write(forwarded.toByteArray(Charsets.US_ASCII))
        if (leftover.isNotEmpty()) upstreamOut.write(leftover)
        upstreamOut.flush()
        client.soTimeout = 0
        upstream.soTimeout = 0
        tunnel(client, clientIn, upstream, upstreamIn)
    }

    /** Salin byte dua arah sampai salah satu sisi tutup. */
    private fun tunnel(
        client: Socket,
        clientIn: InputStream,
        upstream: Socket,
        upstreamIn: InputStream,
    ) {
        val upstreamOut = upstream.getOutputStream()
        val clientOut = client.getOutputStream()
        val clientToUpstream = Thread({
            copyStream(clientIn, upstreamOut)
            shutdownQuietly(upstream, output = true)
        }, "proxy-tunnel-up").apply { isDaemon = true }
        clientToUpstream.start()
        // Arah sebaliknya di thread ini.
        copyStream(upstreamIn, clientOut)
        shutdownQuietly(client, output = true)
        try {
            clientToUpstream.join(TUNNEL_JOIN_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (e: IOException) {
            // Sisi lain tutup — tunnel selesai.
        }
    }

    private fun shutdownQuietly(socket: Socket, output: Boolean) {
        try {
            if (output) socket.shutdownOutput() else socket.shutdownInput()
        } catch (e: IOException) {
            // Abaikan.
        }
    }

    private fun proxyAuthorizationHeader(): String? {
        if (!settings.hasAuth) return null
        val credentials = "${settings.username}:${settings.password}"
        val encoded = Base64.getEncoder()
            .encodeToString(credentials.toByteArray(Charsets.UTF_8))
        return "Proxy-Authorization: Basic $encoded"
    }

    private fun writeError(client: Socket, status: Int, message: String) {
        try {
            val body = message.toByteArray(Charsets.UTF_8)
            val reason = when (status) {
                400 -> "Bad Request"
                502 -> "Bad Gateway"
                else -> "Error"
            }
            val head = "HTTP/1.1 $status $reason\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            client.getOutputStream().apply {
                write(head.toByteArray(Charsets.US_ASCII))
                write(body)
                flush()
            }
        } catch (e: IOException) {
            // Klien sudah pergi.
        }
    }

    private class HeaderBlock(val text: String, val leftover: ByteArray)

    /**
     * Baca blok header sampai `\r\n\r\n` (batas [MAX_HEADER_BYTES]).
     * Byte sesudah penutup header yang sudah terbaca dikembalikan
     * sebagai [HeaderBlock.leftover] supaya tidak hilang.
     * Null bila stream tutup sebelum header lengkap.
     */
    private fun readHeaderBlock(input: BufferedInputStream): HeaderBlock? {
        val buffer = ByteArrayOutputStream()
        val window = IntArray(4) { -1 }
        while (buffer.size() <= MAX_HEADER_BYTES) {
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
                val headerBytes = all.copyOfRange(0, all.size - 4)
                // Byte yang mungkin sudah di-buffer BufferedInputStream
                // sesudah header TIDAK dibaca di sini — stream yang
                // sama diteruskan ke tunnel, jadi tidak ada yang
                // hilang. Leftover selalu kosong pada jalur ini.
                return HeaderBlock(
                    text = String(headerBytes, Charsets.US_ASCII),
                    leftover = ByteArray(0),
                )
            }
        }
        return null
    }

    companion object {
        private const val BACKLOG = 64
        private const val BUFFER_SIZE = 16 * 1024
        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val HEADER_TIMEOUT_MS = 30_000
        private const val TUNNEL_JOIN_MS = 5_000L
    }
}
