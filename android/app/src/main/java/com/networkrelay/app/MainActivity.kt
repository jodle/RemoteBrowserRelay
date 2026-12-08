package com.networkrelay.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.webkit.*
import android.widget.*
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.security.SecureRandom

class MainActivity : Activity() {
    private var proxy: BrowserProxy? = null
    private var web: WebView? = null
    private var generation = 0
    private var destroyed = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("identity", MODE_PRIVATE)
        fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
        val id = prefs.getString("id", null) ?: random(16).also { prefs.edit().putString("id", it).commit() }
        val key = prefs.getString("key", null) ?: random(32).also { prefs.edit().putString("key", it).commit() }
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16, 16, 16, 8) }
        setContentView(layout)
        val toggle = Button(this).apply { text = "Hide connection settings"; layout.addView(this) }
        val setup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layout.addView(this) }
        toggle.setOnClickListener {
            setup.visibility = if (setup.visibility == android.view.View.VISIBLE) android.view.View.GONE else android.view.View.VISIBLE
            toggle.text = if (setup.visibility == android.view.View.VISIBLE) "Hide connection settings" else "Show connection settings"
        }
        fun label(value: String) = TextView(this).apply { text = value; setup.addView(this) }
        fun field(title: String, value: String = "") = EditText(this).apply {
            hint = title; setText(value); setSingleLine(true); setup.addView(this)
        }
        fun button(title: String) = Button(this).apply { text = title; setup.addView(this) }
        val mode = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Client browser (A)", "Server (B)"))
            setup.addView(this)
        }
        label("My device ID: $id").setTextIsSelectable(true)
        val secret = label("My pairing key: hidden").apply { setTextIsSelectable(true) }
        button("Show / hide pairing key").setOnClickListener {
            secret.text = if (secret.text.toString().endsWith("hidden")) "My pairing key: $key" else "My pairing key: hidden"
        }
        val relay = field("Relay hostname", prefs.getString("relay", RelayTransport.DEFAULT_HOST) ?: RelayTransport.DEFAULT_HOST)
        val remote = field("B device ID", prefs.getString("remote", "") ?: "")
        val remoteKey = field("B pairing key").apply { inputType = 129 }
        val start = button("Connect browser / Start server")
        val stop = button("Disconnect / Stop server")
        val status = TextView(this).apply { text = "Disconnected. Start server B before connecting A."; layout.addView(this) }
        val address = field("Website URL", "https://example.com/").also { setup.removeView(it); layout.addView(it) }
        val navigation = LinearLayout(this)
        layout.addView(navigation)
        val back = Button(this).apply { text = "Back"; navigation.addView(this) }
        val go = Button(this).apply { text = "Go"; navigation.addView(this) }
        val reload = Button(this).apply { text = "Reload"; navigation.addView(this) }
        fun navigate() {
            val value = address.text.toString().trim()
            val url = if (value.contains("://")) value else "https://$value"
            val uri = android.net.Uri.parse(url)
            if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) { status.text = "Enter an HTTP or HTTPS website"; return }
            if (web == null) { status.text = "Connect the browser first"; return }
            web?.loadUrl(url)
        }
        go.setOnClickListener { navigate() }
        back.setOnClickListener { web?.let { if (it.canGoBack()) it.goBack() } }
        reload.setOnClickListener { web?.reload() }
        stop.setOnClickListener {
            generation++; closeBrowser(); stopService(Intent(this, ServerService::class.java))
            status.text = "Disconnected"; start.isEnabled = true; mode.isEnabled = true
        }
        start.setOnClickListener {
            val host = relay.text.toString().trim()
            if (!host.matches(Regex("[A-Za-z0-9.-]{1,253}"))) { status.text = "Enter a relay hostname"; return@setOnClickListener }
            prefs.edit().putString("relay", host).apply()
            if (mode.selectedItemPosition == 1) {
                if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 41)
                    status.text = "Allow notifications, then press Start again"; return@setOnClickListener
                }
                startForegroundService(Intent(this, ServerService::class.java).putExtra("relay", host))
                status.text = "Server requested — check notification for connection status"
                return@setOnClickListener
            }
            val device = remote.text.toString().trim(); val pairing = remoteKey.text.toString().trim()
            if (!device.matches(Regex("[a-f0-9]{32}")) || !pairing.matches(Regex("[a-f0-9]{64}"))) { status.text = "Enter B's device ID and pairing key"; return@setOnClickListener }
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) { status.text = "Update Android System WebView to support the browser proxy"; return@setOnClickListener }
            prefs.edit().putString("remote", device).apply()
            closeBrowser()
            val current = ++generation
            val local = try { BrowserProxy(host, device, pairing) } catch (e: Exception) { status.text = "Unable to start browser: ${e.message}"; return@setOnClickListener }
            proxy = local; start.isEnabled = false; mode.isEnabled = false
            status.text = "Configuring browser…"
            // No direct fallback; wait until the proxy has been applied before creating/loading WebView.
            val config = ProxyConfig.Builder().addProxyRule("http://127.0.0.1:${local.port}").removeImplicitRules().build()
            ProxyController.getInstance().setProxyOverride(config, mainExecutor) {
                if (!destroyed && generation == current) {
                    val browser = WebView(this)
                    browser.settings.apply {
                        javaScriptEnabled = true; domStorageEnabled = true
                        allowFileAccess = false; allowContentAccess = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        setGeolocationEnabled(false)
                    }
                    CookieManager.getInstance().setAcceptCookie(true)
                    browser.webViewClient = object : WebViewClient() {
                        private var failed = false
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = request.url.scheme !in listOf("http", "https")
                        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) { failed = false; address.setText(url); status.text = "Loading through B…" }
                        override fun onPageFinished(view: WebView, url: String) { if (!failed) status.text = "Page loaded through B" }
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                            if (request.isForMainFrame) { failed = true; status.text = "Load failed: ${error.description}. Check B and relay." }
                        }
                    }
                    browser.webChromeClient = WebChromeClient()
                    setup.visibility = android.view.View.GONE; toggle.text = "Show connection settings"
                    web = browser
                    layout.addView(browser, LinearLayout.LayoutParams(-1, 0, 1f))
                    navigate()
                }
            }
        }
    }
    private fun closeBrowser() {
        web?.let { it.stopLoading(); (it.parent as? android.view.ViewGroup)?.removeView(it); it.destroy() }
        web = null; proxy?.close(); proxy = null
        // Keep the last proxy override: a closed proxy fails instead of falling back to A's network.
    }
    override fun onDestroy() { destroyed = true; generation++; closeBrowser(); super.onDestroy() }
}
