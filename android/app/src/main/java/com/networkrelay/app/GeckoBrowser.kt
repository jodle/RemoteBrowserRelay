package com.networkrelay.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PermissionDelegate
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.MediaSource
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebRequestError
import java.io.File

/**
 * Firefox-engine browser (GeckoView). All traffic goes to the loopback BrowserProxy, with
 * direct fallback, DNS prefetch, HTTP/3 and non-proxied WebRTC disabled.
 */
internal class GeckoBrowser(
    private val activity: Activity,
    private val events: Events,
) {
    interface Events {
        fun started(url: String)
        fun finished(success: Boolean)
        fun progress(percent: Int)
        fun failed(message: String)
        /** Request Android runtime permissions; call back on the main thread with the result. */
        fun requestAndroidPermissions(permissions: Array<String>, result: (Boolean) -> Unit)
    }

    companion object {
        private var runtime: GeckoRuntime? = null

        /** Port written into Gecko's prefs; 0 until the runtime is created in this process. */
        var proxyPort = 0
            private set

        /** Creates the process-wide runtime the first time, bound to the proxy on [port]. */
        fun runtime(context: Context, port: Int): GeckoRuntime {
            runtime?.let { return it }
            check(port in 1..65535)
            val config = File(context.filesDir, "geckoview-config.yaml")
            // GeckoView reads arbitrary prefs only from this file, once, when the runtime starts.
            config.writeText(
                """
                prefs:
                  network.proxy.type: 1
                  network.proxy.http: "127.0.0.1"
                  network.proxy.http_port: $port
                  network.proxy.ssl: "127.0.0.1"
                  network.proxy.ssl_port: $port
                  network.proxy.share_proxy_settings: true
                  network.proxy.no_proxies_on: ""
                  network.proxy.allow_hijacking_localhost: true
                  network.proxy.failover_direct: false
                  network.trr.mode: 5
                  network.dns.disablePrefetch: true
                  network.predictor.enabled: false
                  network.http.speculative-parallel-limit: 0
                  network.http.http3.enable: false
                  network.captive-portal-service.enabled: false
                  network.connectivity-service.enabled: false
                  media.peerconnection.ice.proxy_only: true
                """.trimIndent() + "\n"
            )
            val settings = GeckoRuntimeSettings.Builder()
                .configFilePath(config.absolutePath)
                .remoteDebuggingEnabled(false)
                .aboutConfigEnabled(false)
                .consoleOutput(false)
                .build()
            return GeckoRuntime.create(context.applicationContext, settings).also {
                runtime = it; proxyPort = port
            }
        }
    }

    private val session = GeckoSession()
    val view = GeckoView(activity)
    var currentUrl: String? = null
        private set
    private var canGoBack = false
    private var closed = false
    private var mediaCallback: PermissionDelegate.MediaCallback? = null
    private var mediaDialog: AlertDialog? = null

    init {
        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                cancelMedia(); events.started(url)
            }
            override fun onPageStop(session: GeckoSession, success: Boolean) { events.finished(success) }
            override fun onProgressChange(session: GeckoSession, progress: Int) { events.progress(progress) }
        }
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession, url: String?, perms: MutableList<ContentPermission>, hasUserGesture: Boolean,
            ) { currentUrl = url }
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) { this@GeckoBrowser.canGoBack = canGoBack }
            // Same rule as the WebView engines: only http/https navigations; block intent:, file:, etc.
            override fun onLoadRequest(session: GeckoSession, request: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny> {
                val scheme = Uri.parse(request.uri).scheme
                return GeckoResult.fromValue(if (scheme in listOf("http", "https", "about", "data", "blob")) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }
            override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String> {
                val reason = when (error.code) {
                    // BrowserProxy answers 502 when the relay or B is unreachable; Gecko reports that as unknown.
                    WebRequestError.ERROR_UNKNOWN, WebRequestError.ERROR_PROXY_CONNECTION_REFUSED -> "B or the relay is unreachable"
                    WebRequestError.ERROR_NET_TIMEOUT -> "connection timed out"
                    WebRequestError.ERROR_NET_RESET, WebRequestError.ERROR_NET_INTERRUPT -> "connection was interrupted"
                    WebRequestError.ERROR_CONNECTION_REFUSED -> "the website refused the connection"
                    WebRequestError.ERROR_UNKNOWN_HOST -> "unknown website address"
                    WebRequestError.ERROR_SECURITY_SSL, WebRequestError.ERROR_SECURITY_BAD_CERT, WebRequestError.ERROR_BAD_HSTS_CERT -> "the website's certificate is not trusted"
                    else -> "Gecko error 0x${error.code.toString(16)}"
                }
                val message = "Load failed: $reason. Check B and relay."
                events.failed(message)
                val html = "<html><body style='font-family:sans-serif;padding:24px'><h3>Page not loaded</h3><p>" +
                    android.text.Html.escapeHtml(uri ?: "") + "</p><p>" + message + "</p></body></html>"
                return GeckoResult.fromValue("data:text/html;charset=utf-8," + Uri.encode(html))
            }
        }
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCrash(session: GeckoSession) { events.failed("Gecko content process crashed. Disconnect and connect again.") }
            override fun onKill(session: GeckoSession) { events.failed("Gecko content process was stopped. Disconnect and connect again.") }
        }
        session.permissionDelegate = object : PermissionDelegate {
            // Only camera and microphone (for getUserMedia) are ever granted; everything else is denied.
            override fun onAndroidPermissionsRequest(session: GeckoSession, permissions: Array<out String>?, callback: PermissionDelegate.Callback) {
                val wanted = permissions?.toList().orEmpty()
                val allowed = setOf(android.Manifest.permission.CAMERA, android.Manifest.permission.RECORD_AUDIO)
                if (closed || wanted.isEmpty() || !allowed.containsAll(wanted)) { callback.reject(); return }
                val missing = wanted.filter { activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                if (missing.isEmpty()) { callback.grant(); return }
                events.requestAndroidPermissions(missing.toTypedArray()) { ok -> if (ok && !closed) callback.grant() else callback.reject() }
            }
            override fun onContentPermissionRequest(session: GeckoSession, perm: ContentPermission): GeckoResult<Int> =
                GeckoResult.fromValue(ContentPermission.VALUE_DENY)
            override fun onMediaPermissionRequest(
                session: GeckoSession, uri: String, video: Array<out MediaSource>?, audio: Array<out MediaSource>?,
                callback: PermissionDelegate.MediaCallback,
            ) { requestMedia(Uri.parse(uri), video, audio, callback) }
        }
        session.open(runtime ?: error("Gecko runtime not started"))
        view.setSession(session)
    }

    private fun sameSecureOrigin(a: Uri, b: Uri): Boolean =
        a.scheme == "https" && b.scheme == "https" && a.host != null &&
            a.host.equals(b.host, ignoreCase = true) &&
            (if (a.port == -1) 443 else a.port) == (if (b.port == -1) 443 else b.port)

    private fun granted(permission: String) =
        activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun requestMedia(origin: Uri, video: Array<out MediaSource>?, audio: Array<out MediaSource>?, callback: PermissionDelegate.MediaCallback) {
        val page = currentUrl?.let { Uri.parse(it) }
        val camera = video?.firstOrNull { it.source == MediaSource.SOURCE_CAMERA }?.takeIf { granted(android.Manifest.permission.CAMERA) }
        val microphone = audio?.firstOrNull { it.source == MediaSource.SOURCE_MICROPHONE }?.takeIf { granted(android.Manifest.permission.RECORD_AUDIO) }
        // Requests from other origins (e.g. iframes) or plain HTTP pages are denied, as in the WebView engines.
        if (closed || mediaCallback != null || page == null || !sameSecureOrigin(origin, page) || (camera == null && microphone == null)) {
            callback.reject(); return
        }
        mediaCallback = callback
        val devices = listOfNotNull(camera?.let { "camera" }, microphone?.let { "microphone" }).joinToString(" and ")
        mediaDialog = AlertDialog.Builder(activity)
            .setTitle("Website permission")
            .setMessage("Allow ${origin.scheme}://${origin.host} to use this phone's $devices?")
            .setNegativeButton("Deny") { _, _ -> cancelMedia() }
            .setOnCancelListener { cancelMedia() }
            .setPositiveButton("Allow") { _, _ ->
                mediaDialog = null
                if (mediaCallback === callback) { mediaCallback = null; callback.grant(camera, microphone) }
            }.show()
    }

    private fun cancelMedia() {
        val callback = mediaCallback
        mediaCallback = null
        mediaDialog?.dismiss(); mediaDialog = null
        callback?.reject()
    }

    fun load(url: String) { if (!closed) session.loadUri(url) }
    val canGoBackNow: Boolean get() = !closed && canGoBack
    fun back(): Boolean = if (!closed && canGoBack) { session.goBack(); true } else false
    fun reload() { if (!closed) session.reload() }

    fun close() {
        if (closed) return
        closed = true
        cancelMedia()
        view.releaseSession()
        session.close()
        (view.parent as? android.view.ViewGroup)?.removeView(view)
    }
}
