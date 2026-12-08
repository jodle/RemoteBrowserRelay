package com.networkrelay.app

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/** Loopback HTTP proxy. HTTPS uses CONNECT, retaining end-to-end website TLS. */
internal class BrowserProxy(private val relay: String, private val device: String, private val key: String) : Closeable {
    private val listener = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val sockets = SocketGroup()
    private val slots = Semaphore(48)
    @Volatile private var active = true
    val port: Int get() = listener.localPort
    init {
        thread(name = "browser-proxy") {
            while (active) {
                val client = try { listener.accept() } catch (_: Exception) { break }
                if (!slots.tryAcquire()) { client.close(); continue }
                thread(name = "browser-request") {
                    try { sockets.add(client); serve(client) }
                    catch (_: Exception) { runCatching { client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()) } }
                    finally { sockets.remove(client); slots.release() }
                }
            }
        }
    }
    private fun serve(client: Socket) {
        client.soTimeout = 15000
        val first = RelayTransport.line(client, 8192).split(' ')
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
        val remote = RelayTransport.connect(relay, sockets)
        try {
            RelayTransport.send(remote, "TUNNEL $device $key $host $port")
            check(RelayTransport.line(remote) == "READY") { "Remote server unavailable" }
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
            RelayTransport.bridge(client, remote)
        } finally { sockets.remove(remote) }
    }
    override fun close() { active = false; listener.close(); sockets.close() }
}
