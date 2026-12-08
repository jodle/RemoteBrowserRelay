package com.networkrelay.app

import java.io.Closeable
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

internal object RelayTransport {
    const val DEFAULT_HOST = "myrelay20262026.duckdns.org"
    const val PORT = 8446
    fun connect(host: String, group: SocketGroup): SSLSocket {
        val raw = Socket()
        group.add(raw)
        var established: SSLSocket? = null
        try {
            raw.connect(InetSocketAddress(host, PORT), 10000)
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, host, PORT, true) as SSLSocket
            established = tls
            group.add(tls)
            group.forget(raw)
            tls.soTimeout = 25000
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            tls.startHandshake()
            return tls
        } catch (e: Exception) { established?.let { group.remove(it) }; group.remove(raw); throw e }
    }
    // Do not buffer command reads: the next byte may already belong to a TLS tunnel.
    fun line(socket: Socket, limit: Int = 4096): String {
        val out = java.io.ByteArrayOutputStream()
        while (out.size() < limit) {
            val b = socket.getInputStream().read()
            if (b < 0) throw EOFException()
            if (b == 10) return out.toString("US-ASCII").trimEnd('\r')
            out.write(b)
        }
        throw java.io.IOException("Command too long")
    }
    fun send(socket: Socket, line: String) {
        socket.getOutputStream().apply { write((line + "\n").toByteArray(Charsets.US_ASCII)); flush() }
    }
    fun bridge(a: Socket, b: Socket) {
        a.soTimeout = 0; b.soTimeout = 0
        val upstream = thread(name = "relay-upload") {
            try { a.getInputStream().copyTo(b.getOutputStream(), 32768) }
            catch (_: Exception) {} finally { runCatching { a.close() }; runCatching { b.close() } }
        }
        try { b.getInputStream().copyTo(a.getOutputStream(), 32768) }
        finally { runCatching { a.close() }; runCatching { b.close() }; upstream.join(1000) }
    }
}

internal class SocketGroup : Closeable {
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var closed = false
    @Synchronized fun add(socket: Socket) {
        if (closed) { socket.close(); throw java.io.IOException("Stopped") }
        sockets.add(socket)
    }
    fun forget(socket: Socket) { sockets.remove(socket) }
    fun remove(socket: Socket) { sockets.remove(socket); runCatching { socket.close() } }
    @Synchronized override fun close() { closed = true; sockets.forEach { runCatching { it.close() } }; sockets.clear() }
}
