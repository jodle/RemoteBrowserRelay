package com.networkrelay.app

import android.app.*
import android.content.Intent
import android.os.IBinder
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

class ServerService : Service() {
    @Volatile private var active = false
    @Volatile private var socket: java.net.Socket? = null
    private var worker: Thread? = null
    private val channel = "relay_server"
    override fun onBind(intent: Intent?): IBinder? = null
    private fun notification(status: String): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, ServerService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, channel).setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("NetworkRelay approved page service").setContentText(status).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop server", stop).build()).build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(channel, "Remote page service", NotificationManager.IMPORTANCE_LOW))
        startForeground(41, notification("Starting"))
        if (active) return START_NOT_STICKY
        val prefs = getSharedPreferences("identity", MODE_PRIVATE)
        val id = prefs.getString("id", "") ?: ""
        val key = prefs.getString("key", "") ?: ""
        if (!id.matches(Regex("[a-f0-9]{32}")) || !key.matches(Regex("[a-f0-9]{64}"))) { stopSelf(); return START_NOT_STICKY }
        active = true
        worker = thread {
            // Explicitly bounded foreground session; no boot or silent restart.
            val started = android.os.SystemClock.elapsedRealtime()
            val deadline = android.os.SystemClock.elapsedRealtime() + 5 * 60 * 60 * 1000L
            while (active && android.os.SystemClock.elapsedRealtime() < deadline) {
                try {
                    val host = "myrelay20262026.duckdns.org"
                    val raw = java.net.Socket(); socket = raw
                    raw.use {
                        raw.connect(java.net.InetSocketAddress(host, 8446), 10000)
                        val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 8446, true) as SSLSocket
                        tls.use { s ->
                            socket = s; s.soTimeout = 35000
                            s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }; s.startHandshake()
                            val r = s.inputStream.bufferedReader(Charsets.US_ASCII); val w = s.outputStream.bufferedWriter(Charsets.US_ASCII)
                            fun send(line: String) { w.write(line); w.newLine(); w.flush() }
                            send("AGENT $id $key")
                            if (r.readLine() != "READY") throw java.io.IOException("Registration rejected")
                            if (active) manager.notify(41, notification("Online — approved pages"))
                            while (active && android.os.SystemClock.elapsedRealtime() < deadline) {
                                val line = r.readLine() ?: throw java.io.EOFException()
                                when {
                                    line.startsWith("PING ") -> send("PONG " + line.substring(5))
                                    line in ApprovedPages.requests -> { send("PAGE " + fetchDemo(line)); if (active) manager.notify(41, notification("Online — uptime ${(android.os.SystemClock.elapsedRealtime()-started)/60000} min")) }
                                    line.matches(Regex("MSG (?:[a-f0-9]{2}){1,1024}")) -> send("ACK " + line.substring(4))
                                    else -> throw java.io.IOException("Invalid request")
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    if (active) { manager.notify(41, notification("Disconnected — retrying")); try { Thread.sleep(3000) } catch (_: InterruptedException) { break } }
                } finally { socket = null }
            }
            if (active) stopSelf()
        }
        return START_NOT_STICKY
    }
    private fun fetchDemo(request: String): String {
        val bytes = try {
            val c = java.net.URL(ApprovedPages.requests.getValue(request)).openConnection() as javax.net.ssl.HttpsURLConnection
            c.instanceFollowRedirects = false; c.connectTimeout = 4000; c.readTimeout = 4000
            try {
                if (c.responseCode != 200) throw java.io.IOException("HTTP error")
                c.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(256)
                    while (out.size() < 1024) { val n = input.read(buf, 0, minOf(buf.size, 1024-out.size())); if (n <= 0) break; out.write(buf, 0, n) }; out.toByteArray()
                }
            } finally { c.disconnect() }
        } catch (_: Exception) { "Unable to retrieve demo".toByteArray() }
        return bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }
    override fun onDestroy() { active = false; try { socket?.close() } catch (_: Exception) {}; worker?.interrupt(); stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy() }
}
