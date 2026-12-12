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
        // Send small writes (commands, TLS handshakes, HTTP requests) at once instead of waiting
        // up to ~200 ms for Nagle's algorithm to batch them.
        raw.tcpNoDelay = true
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
    /**
     * Copies both directions until either side ends, then closes both. When one direction ends
     * it closes the sockets, so the other direction's read fails with "Socket closed": that is the
     * normal end of a tunnel, not an error, and is not reported.
     */
    fun bridge(a: Socket, b: Socket, beforeDownload: (() -> Unit)? = null, onError: (Exception) -> Unit = {}) {
        a.soTimeout = 0
        runCatching { a.tcpNoDelay = true }; runCatching { b.tcpNoDelay = true }
        fun pump(from: Socket, to: Socket) {
            try { from.getInputStream().copyTo(to.getOutputStream(), 65536) }
            catch (_: java.io.IOException) {}
            finally { runCatching { a.close() }; runCatching { b.close() } }
        }
        val upstream = thread(name = "relay-upload") { pump(a, b) }
        try {
            // e.g. read the relay's READY line before anything is passed back to a.
            beforeDownload?.invoke()
            b.soTimeout = 0
            pump(b, a)
        } catch (e: Exception) {
            runCatching { a.close() }; runCatching { b.close() }
            onError(e)
        }
        upstream.join(1000)
    }
}

/**
 * Keeps a few TLS connections to the relay open and ready, so a new tunnel does not wait for a
 * TCP + TLS handshake (2+ round trips). Spares are kept only while tunnels are being opened
 * (the warm period) and are replaced before the relay's 30-second limit for the first command.
 */
internal class RelayPool(private val host: String, private val group: SocketGroup, private val spares: Int) : Closeable {
    private class Spare(val socket: SSLSocket, val created: Long)
    private val idle = java.util.concurrent.LinkedBlockingDeque<Spare>()
    private val lock = Object()
    @Volatile private var lastUse = 0L
    @Volatile private var open = true
    private fun now() = android.os.SystemClock.elapsedRealtime()

    init { thread(name = "relay-pool", isDaemon = true) { fill() } }

    /** A connected TLS socket, and whether it came from the pool (it may then be stale). */
    fun take(): Pair<SSLSocket, Boolean> {
        lastUse = now()
        synchronized(lock) { lock.notifyAll() }
        while (true) {
            val spare = idle.pollFirst() ?: break
            if (now() - spare.created < MAX_AGE_MS && !spare.socket.isClosed) return spare.socket to true
            group.remove(spare.socket)
        }
        return RelayTransport.connect(host, group) to false
    }

    private fun fill() {
        while (open) {
            idle.removeIf { spare -> (now() - spare.created >= MAX_AGE_MS).also { if (it) group.remove(spare.socket) } }
            val warm = now() - lastUse < WARM_MS
            if (warm && idle.size < spares) {
                // Open the missing spares in parallel.
                val missing = spares - idle.size
                val workers = (1..missing).map {
                    thread(name = "relay-pool-connect") {
                        try { idle.addLast(Spare(RelayTransport.connect(host, group), now())) } catch (_: Exception) {}
                    }
                }
                workers.forEach { it.join() }
                if (idle.size < spares) runCatching { Thread.sleep(2000) }
                continue
            }
            if (!warm) while (true) { group.remove((idle.pollFirst() ?: break).socket) }
            synchronized(lock) { if (open) lock.wait(1000) }
        }
    }

    override fun close() {
        open = false
        synchronized(lock) { lock.notifyAll() }
        while (true) { group.remove((idle.pollFirst() ?: break).socket) }
    }

    companion object {
        const val MAX_AGE_MS = 20_000L
        const val WARM_MS = 90_000L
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
