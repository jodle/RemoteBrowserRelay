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
    private val sockets = SocketGroup()
    private val slots = Semaphore(64)
    @Volatile private var active = false
    private var worker: Thread? = null
    private val channel = "relay_server"
    private fun notification(status: String): Notification {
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
        if (!id.matches(Regex("[a-f0-9]{32}")) || !key.matches(Regex("[a-f0-9]{64}"))) { stopSelf(); return START_NOT_STICKY }
        active = true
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
                                    try {
                                        val out = Socket(); destination = out; sockets.add(out)
                                        out.connect(InetSocketAddress(parts[2], port), 10000)
                                        val tunnel = RelayTransport.connect(host, sockets); pipe = tunnel
                                        RelayTransport.send(tunnel, "PIPE ${parts[1]} $key")
                                        check(RelayTransport.line(tunnel) == "READY")
                                        RelayTransport.bridge(out, tunnel)
                                    } catch (_: Exception) {} finally {
                                        destination?.let { sockets.remove(it) }; pipe?.let { sockets.remove(it) }; slots.release()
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
            if (active) stopSelf()
        }
        return START_NOT_STICKY
    }
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }
    override fun onDestroy() {
        active = false; sockets.close(); worker?.interrupt()
        stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy()
    }
}
