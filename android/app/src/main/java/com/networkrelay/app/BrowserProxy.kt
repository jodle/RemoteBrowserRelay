package com.networkrelay.app

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/** Loopback HTTP proxy. HTTPS uses CONNECT, retaining end-to-end website TLS. */
internal class BrowserProxy(private val relay: String, private val device: String, private val key: String, bindPort: Int = 0, private val report: (String) -> Unit = {}) : Closeable {
    // bindPort > 0 re-binds a known port: GeckoView reads its proxy port once per process.
    private val listener = ServerSocket().apply {
        reuseAddress = true
        bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), bindPort), 32)
    }
    private val sockets = SocketGroup()
    private val slots = Semaphore(48)
    private val pool = RelayPool(relay, sockets, spares = 6)
    @Volatile private var active = true
    val port: Int get() = listener.localPort
    init {
        thread(name = "browser-proxy") {
            while (active) {
                val client = try { listener.accept() } catch (_: Exception) { break }
                if (!slots.tryAcquire()) { client.close(); continue }
                thread(name = "browser-request") {
                    try { sockets.add(client); client.tcpNoDelay = true; serve(client) }
                    catch (e: Exception) {
                        // Only reached before the tunnel is established: tell the browser it failed.
                        if (active) report("Tunnel failed: ${e.javaClass.simpleName}: ${e.message}")
                        runCatching { client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()) }
                    }
                    finally { sockets.remove(client); slots.release() }
                }
            }
        }
    }
    private fun serve(client: Socket) {
        client.soTimeout = 15000
        // WebView opens spare proxy connections ahead of time and may close them unused.
        val requestLine = try { RelayTransport.line(client, 8192) }
            catch (_: java.io.EOFException) { return } catch (_: java.net.SocketTimeoutException) { return }
        val first = requestLine.split(' ')
        require(first.size == 3)
        val headers = mutableListOf<String>()
        var size = 0
        while (true) {
            val header = RelayTransport.line(client, 8192)
            size += header.length
            require(size <= 65536)
            if (header.isEmpty()) break
            headers.add(header)
        }
        val connect = first[0] == "CONNECT"
        val uri = URI(if (connect) "https://${first[1]}" else first[1])
        require(uri.scheme in listOf("http", "https") && uri.userInfo == null)
        val host = (uri.host ?: throw IllegalArgumentException()).removePrefix("[").removeSuffix("]")
        require(host.matches(Regex("[A-Za-z0-9.:%_-]{1,253}")))
        val port = if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80
        require(port in 1..65535)
        val began = System.nanoTime()
        report("${first[0]} $host:$port — opening through B")
        // Speed: do not wait for the relay's READY (a round trip through relay and B). The browser's
        // first bytes follow the TUNNEL command at once; the relay holds them until B is attached.
        // READY is checked before anything is passed back to the browser.
        val remote = sendTunnel(host, port)
        try {
            if (connect) {
                client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            } else {
                val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
                val request = buildString {
                    append("${first[0]} $path ${first[2]}\r\n")
                    headers.filterNot { it.startsWith("Proxy-", true) || it.startsWith("Connection:", true) }.forEach { append(it).append("\r\n") }
                    // Each plain HTTP request gets its own tunnel; HTTPS can reuse connections normally.
                    append("Connection: close\r\n\r\n")
                }
                remote.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
            }
        } catch (e: Exception) {
            sockets.remove(remote); throw e
        }
        try {
            // Errors other than the READY check are normal tunnel ends (browser or website closed it).
            RelayTransport.bridge(client, remote, beforeDownload = {
                val response = RelayTransport.line(remote)
                if (response != "READY") throw IllegalStateException(describe(response))
                report("$host:$port — tunnel ready (${(System.nanoTime() - began) / 1_000_000} ms)")
            }, onError = { e ->
                val reason = when (e) {
                    is IllegalStateException -> e.message
                    // The relay closed without READY: B could not reach the website (see B's log).
                    is java.io.EOFException -> "B could not reach this website"
                    // Our own close: the browser cancelled the request (e.g. navigated away).
                    is java.net.SocketException -> if (client.isClosed) null else e.message
                    else -> "${e.javaClass.simpleName}: ${e.message}"
                }
                if (active && reason != null) report("$host:$port — tunnel failed: $reason")
            })
        } finally { sockets.remove(remote); report("$host:$port — closed (${(System.nanoTime() - began) / 1_000_000} ms total)") }
    }
    /** Sends TUNNEL on a ready relay connection (pooled if possible); a dead spare is retried once. */
    private fun sendTunnel(host: String, port: Int): javax.net.ssl.SSLSocket {
        val (first, pooled) = pool.take()
        try {
            RelayTransport.send(first, "TUNNEL $device $key $host $port")
            return first
        } catch (e: java.io.IOException) {
            sockets.remove(first)
            if (!pooled) throw e
        }
        val fresh = RelayTransport.connect(relay, sockets)
        try { RelayTransport.send(fresh, "TUNNEL $device $key $host $port") } catch (e: Exception) { sockets.remove(fresh); throw e }
        return fresh
    }

    private fun describe(response: String) = when (response) {
        "UNAVAILABLE" -> "B is offline or the pairing key is wrong"
        "BUSY" -> "B has too many open connections"
        "INVALID" -> "invalid destination"
        else -> "relay answered $response"
    }

    override fun close() { active = false; listener.close(); pool.close(); sockets.close() }
}
