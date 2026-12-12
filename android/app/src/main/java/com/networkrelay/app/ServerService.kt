package com.networkrelay.app

import android.app.*
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

class ServerService : Service() {
    companion object {
        /** Latest server status, shown live in the app's B screen as well as in the notification. */
        @Volatile var status = "Stopped"; private set
        @Volatile var running = false; private set
        /** Called on the main thread whenever [status] changes. */
        var onStatus: (() -> Unit)? = null
        private val main = android.os.Handler(android.os.Looper.getMainLooper())
        private fun publish(value: String, isRunning: Boolean) {
            status = value; running = isRunning
            main.post { onStatus?.invoke() }
        }
    }
    private val sockets = SocketGroup()
    private val slots = Semaphore(64)
    private val connector = java.util.concurrent.Executors.newCachedThreadPool()
    @Volatile private var active = false
    private var worker: Thread? = null
    private val channel = "relay_server"
    private fun notification(status: String): Notification {
        publish(status, true)
        val stop = PendingIntent.getService(this, 1, Intent(this, ServerService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, channel).setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("NetworkRelay browsing server").setContentText(status).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop server", stop).build()).build()
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (active) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(channel, "Browsing server", NotificationManager.IMPORTANCE_LOW))
        startForeground(41, notification("Connecting"))
        val prefs = getSharedPreferences("identity", MODE_PRIVATE)
        val id = prefs.getString("id", "") ?: ""
        val key = prefs.getString("key", "") ?: ""
        val host = intent?.getStringExtra("relay") ?: RelayTransport.DEFAULT_HOST
        if (!id.matches(Regex("[a-f0-9]{32}")) || !key.matches(Regex("[a-f0-9]{64}"))) { publish("Stopped — invalid identity", false); stopSelf(); return START_NOT_STICKY }
        active = true
        val pool = RelayPool(host, sockets, spares = 4)
        worker = thread(name = "relay-server") {
            val deadline = SystemClock.elapsedRealtime() + 5 * 60 * 60 * 1000L
            while (active && SystemClock.elapsedRealtime() < deadline) {
                var control: Socket? = null
                try {
                    val s = RelayTransport.connect(host, sockets); control = s
                    s.soTimeout = 35000
                    RelayTransport.send(s, "AGENT2 $id $key")
                    check(RelayTransport.line(s) == "READY") { "Registration rejected" }
                    if (active) manager.notify(41, notification("Online — browsing ready"))
                    while (active && SystemClock.elapsedRealtime() < deadline) {
                        val parts = RelayTransport.line(s).split(' ')
                        when {
                            parts.size == 2 && parts[0] == "PING" -> RelayTransport.send(s, "PONG ${parts[1]}")
                            parts.size == 4 && parts[0] == "OPEN" -> {
                                require(parts[1].matches(Regex("[a-f0-9]{64}")))
                                require(parts[2].matches(Regex("[A-Za-z0-9.:%_-]{1,253}")))
                                val port = parts[3].toInt(); require(port in 1..65535)
                                if (slots.tryAcquire()) thread(name = "relay-exit") {
                                    var destination: Socket? = null
                                    var pipe: Socket? = null
                                    // Get the relay connection (usually a ready spare) while connecting to the website.
                                    val relayConnection = java.util.concurrent.CompletableFuture.supplyAsync({ pool.take() }, connector)
                                    try {
                                        val out = Socket(); destination = out; sockets.add(out)
                                        out.tcpNoDelay = true
                                        out.connect(InetSocketAddress(parts[2], port), 10000)
                                        val (first, pooled) = relayConnection.get(15, java.util.concurrent.TimeUnit.SECONDS)
                                        pipe = first
                                        val response = try {
                                            RelayTransport.send(first, "PIPE ${parts[1]} $key"); RelayTransport.line(first)
                                        } catch (e: java.io.IOException) {
                                            // A pooled spare may have been closed: retry once on a new connection.
                                            sockets.remove(first)
                                            if (!pooled) throw e
                                            val fresh = RelayTransport.connect(host, sockets); pipe = fresh
                                            RelayTransport.send(fresh, "PIPE ${parts[1]} $key"); RelayTransport.line(fresh)
                                        }
                                        check(response == "READY")
                                        RelayTransport.bridge(out, pipe!!)
                                    } catch (_: Exception) {
                                        if (pipe == null && active) runCatching {
                                            // Website unreachable: attach and close at once so the relay ends A's
                                            // tunnel now instead of after its 20-second timeout.
                                            val (early, _) = relayConnection.get(10, java.util.concurrent.TimeUnit.SECONDS)
                                            pipe = early
                                            RelayTransport.send(early, "PIPE ${parts[1]} $key")
                                        }
                                    } finally {
                                        destination?.let { sockets.remove(it) }; pipe?.let { sockets.remove(it) }
                                        // If the website connection failed first, discard the prepared relay connection.
                                        if (pipe == null) relayConnection.thenAccept { sockets.remove(it.first) }
                                        slots.release()
                                    }
                                }
                            }
                            else -> throw java.io.IOException("Invalid relay command")
                        }
                    }
                } catch (_: Exception) {
                    if (active) {
                        manager.notify(41, notification("Disconnected — retrying"))
                        try { Thread.sleep(3000) } catch (_: InterruptedException) { break }
                    }
                } finally { control?.let { sockets.remove(it) } }
            }
            pool.close()
            if (active) stopSelf()
        }
        return START_NOT_STICKY
    }
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }
    override fun onDestroy() {
        active = false; sockets.close(); worker?.interrupt(); connector.shutdown()
        publish("Stopped", false)
        stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy()
    }
}
