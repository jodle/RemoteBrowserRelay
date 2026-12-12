package com.networkrelay.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.webkit.*
import android.widget.*
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.norman.webviewup.lib.UpgradeCallback
import com.norman.webviewup.lib.WebViewUpgrade
import java.security.SecureRandom

/** Page engines for browser A. Both WebView engines share one code path; only the provider differs. */
internal enum class Engine(val pref: String, val title: String, val description: String) {
    SYSTEM("system", "System WebView", "Chromium provided and updated by Android. Smallest and recommended."),
    CHROMIUM("chromium", "Bundled Chromium", "Chromium shipped inside this app, independent of the phone's WebView."),
    GECKO("gecko", "GeckoView (Firefox)", "Mozilla's Firefox engine shipped inside this app. WebRTC stays on B's connection."),
}

class MainActivity : Activity() {
    companion object {
        /** WebView provider loaded in this process (null = none yet). It cannot change until restart. */
        private var webViewProvider: Engine? = null
    }
    private val networkEvents = java.util.ArrayDeque<String>()
    private fun recordNetwork(message: String) {
        synchronized(networkEvents) {
            if (networkEvents.size >= 200) networkEvents.removeFirst()
            networkEvents.addLast("${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())} $message")
        }
    }
    private var proxy: BrowserProxy? = null
    private var web: WebView? = null
    private var gecko: GeckoBrowser? = null
    private var permissionResult: ((Boolean) -> Unit)? = null
    private var generation = 0
    private var destroyed = false
    private var mediaRequest: PermissionRequest? = null
    private var mediaResources = emptyArray<String>()
    private var mediaDialog: android.app.AlertDialog? = null
    private var mediaRuntimePending = false

    private fun sameSecureOrigin(a: android.net.Uri, b: android.net.Uri): Boolean =
        a.scheme == "https" && b.scheme == "https" && a.host != null &&
            a.host.equals(b.host, ignoreCase = true) &&
            (if (a.port == -1) 443 else a.port) == (if (b.port == -1) 443 else b.port)

    private fun cancelMediaRequest() {
        val request = mediaRequest
        mediaRequest = null
        mediaResources = emptyArray()
        mediaDialog?.dismiss(); mediaDialog = null
        request?.deny()
    }

    private fun finishMediaRequest() {
        val request = mediaRequest ?: return
        val page = web?.url?.let { android.net.Uri.parse(it) }
        val allowed = mediaResources.filter { resource ->
            val permission = if (resource == PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                android.Manifest.permission.CAMERA else android.Manifest.permission.RECORD_AUDIO
            checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
        mediaRequest = null; mediaResources = emptyArray()
        if (!destroyed && page != null && sameSecureOrigin(request.origin, page) && allowed.isNotEmpty()) {
            request.grant(allowed)
        } else request.deny()
    }

    private fun requestMedia(request: PermissionRequest) {
        val page = web?.url?.let { android.net.Uri.parse(it) }
        if (destroyed || mediaRequest != null || mediaRuntimePending || page == null ||
            !sameSecureOrigin(request.origin, page)) {
            request.deny(); return
        }
        val resources = request.resources.filter {
            it == PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
        }.toTypedArray()
        if (resources.isEmpty()) { request.deny(); return }
        mediaRequest = request; mediaResources = resources
        val devices = resources.joinToString(" and ") {
            if (it == PermissionRequest.RESOURCE_VIDEO_CAPTURE) "camera" else "microphone"
        }
        mediaDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Website permission")
            .setMessage("Allow ${request.origin} to use this phone's $devices?")
            .setNegativeButton("Deny") { _, _ -> cancelMediaRequest() }
            .setOnCancelListener { cancelMediaRequest() }
            .setPositiveButton("Allow") { _, _ ->
                mediaDialog = null
                if (mediaRequest === request) {
                    val missing = resources.map {
                        if (it == PermissionRequest.RESOURCE_VIDEO_CAPTURE) android.Manifest.permission.CAMERA
                        else android.Manifest.permission.RECORD_AUDIO
                    }.filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
                    if (missing.isEmpty()) finishMediaRequest()
                    else {
                        mediaRuntimePending = true
                        requestPermissions(missing.toTypedArray(), 42)
                    }
                }
            }.show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 42) {
            mediaRuntimePending = false
            finishMediaRequest()
        }
        if (requestCode == 41) {
            val next = afterNotificationPermission; afterNotificationPermission = null
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) next?.invoke()
            else Toast.makeText(this, "Allow notifications so sharing can run in the background", Toast.LENGTH_LONG).show()
        }
        if (requestCode == 43) {
            val result = permissionResult; permissionResult = null
            result?.invoke(grantResults.isNotEmpty() && grantResults.all { it == android.content.pm.PackageManager.PERMISSION_GRANTED })
        }
    }

    private val chromiumAsset = "chromium-webview.apk"

    /** Loads the bundled Chromium WebView into this process (before any WebView is created). */
    private fun loadBundledChromium(progress: (String) -> Unit, done: (Throwable?) -> Unit) {
        if (WebViewUpgrade.isCompleted()) { done(null); return }
        WebViewUpgrade.addUpgradeCallback(object : UpgradeCallback {
            override fun onUpgradeProcess(percent: Float) { progress("Preparing bundled Chromium… ${(percent * 100).toInt()}%") }
            override fun onUpgradeComplete() { WebViewUpgrade.removeUpgradeCallback(this); done(null) }
            override fun onUpgradeError(error: Throwable) { WebViewUpgrade.removeUpgradeCallback(this); done(error) }
        })
        val version = packageManager.getPackageInfo(packageName, 0).longVersionCode
        WebViewUpgrade.upgrade(BundledChromiumSource(applicationContext, chromiumAsset, BuildConfig.BUNDLED_CHROMIUM_SIZE, version))
        webViewProvider = Engine.CHROMIUM
    }

    private fun restartApp() {
        val intent = packageManager.getLaunchIntentForPackage(packageName)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(intent)
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    // ---- Small UI toolkit (the screen is built in code; no XML layouts) ----
    private val accent = 0xFF1A73E8.toInt()
    private val ink = 0xFF1F2933.toInt()
    private val muted = 0xFF5F6B7A.toInt()
    private val surface = 0xFFFFFFFF.toInt()
    private val canvas = 0xFFF2F4F8.toInt()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, radius: Int = 14, stroke: Int? = null) =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color); cornerRadius = dp(radius).toFloat(); stroke?.let { setStroke(dp(1), it) }
        }
    private fun vertical() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun horizontal() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
    private fun LinearLayout.label(value: String, size: Float = 15f, color: Int = ink, bold: Boolean = false, top: Int = 0) =
        TextView(this@MainActivity).apply {
            text = value; textSize = size; setTextColor(color)
            if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
            this@label.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
        }
    private fun LinearLayout.input(hint: String, value: String = "", mono: Boolean = false) =
        EditText(this@MainActivity).apply {
            this.hint = hint; setText(value); setSingleLine(true); textSize = 15f
            if (mono) typeface = android.graphics.Typeface.MONOSPACE
            background = rounded(0xFFF7F9FC.toInt(), 10, 0xFFD5DCE6.toInt()); setPadding(dp(12), dp(10), dp(12), dp(10))
            this@input.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
    private fun LinearLayout.card(title: String, subtitle: String? = null) = vertical().apply {
        background = rounded(surface, 16); setPadding(dp(16), dp(14), dp(16), dp(16)); elevation = dp(1).toFloat()
        label(title, 17f, bold = true)
        subtitle?.let { label(it, 13f, muted, top = 2) }
        this@card.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
    }
    private fun primary(label: String) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 16f; setTextColor(surface)
        background = rounded(accent, 12); stateListAnimator = null
    }
    private fun secondary(label: String) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 14f; setTextColor(accent)
        background = rounded(surface, 12, 0xFFC7D3E6.toInt()); stateListAnimator = null
        minHeight = dp(40); minimumHeight = dp(40)
    }
    private fun <T : android.view.View> LinearLayout.full(view: T, top: Int = 12, height: Int = 52): T =
        view.also { addView(it, LinearLayout.LayoutParams(-1, dp(height)).apply { topMargin = dp(top) }) }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    /** One string that carries everything A needs: "NR1:<relay>:<device id>:<pairing key>". */
    private fun pairingCode(relay: String, id: String, key: String) = "NR1:$relay:$id:$key"
    private fun parsePairingCode(text: String): Triple<String, String, String>? =
        Regex("NR1:([A-Za-z0-9.-]{1,253}):([a-f0-9]{32}):([a-f0-9]{64})").find(text.trim())
            ?.destructured?.let { (relay, id, key) -> Triple(relay, id, key) }

    private var onBack: (() -> Boolean)? = null
    private var afterNotificationPermission: (() -> Unit)? = null

    @Deprecated("Activity back handling")
    override fun onBackPressed() { if (onBack?.invoke() != true) @Suppress("DEPRECATION") super.onBackPressed() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("identity", MODE_PRIVATE)
        fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
        val id = prefs.getString("id", null) ?: random(16).also { prefs.edit().putString("id", it).commit() }
        val key = prefs.getString("key", null) ?: random(32).also { prefs.edit().putString("key", it).commit() }
        val engines = Engine.entries.filter { it != Engine.CHROMIUM || BuildConfig.BUNDLED_CHROMIUM }

        val root = FrameLayout(this).apply { setBackgroundColor(canvas) }
        setContentView(root)
        // targetSdk 35 draws edge-to-edge: keep content clear of the status/navigation bars and keyboard.
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            android.view.WindowInsets.CONSUMED
        }

        // =============================== Home screen ===============================
        val home = ScrollView(this).apply { isFillViewport = true }
        root.addView(home, FrameLayout.LayoutParams(-1, -1))
        val page = vertical().apply { setPadding(dp(18), dp(18), dp(18), dp(28)) }
        home.addView(page)
        page.label("Network Relay", 26f, bold = true)
        page.label("Browse the web through another device's internet connection.", 14f, muted, top = 2)

        // Mode switch: A (browse) or B (share)
        val modes = horizontal().apply { background = rounded(0xFFE1E7F0.toInt(), 14); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        page.addView(modes, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        fun modeButton(label: String) = Button(this).apply {
            text = label; isAllCaps = false; textSize = 14f; stateListAnimator = null
            modes.addView(this, LinearLayout.LayoutParams(0, dp(46), 1f))
        }
        val modeA = modeButton("Browse  (A)")
        val modeB = modeButton("Share internet  (B)")

        // Relay (shared by both modes)
        val relayCard = page.card("Relay server", "Hostname of your relay, without https://")
        val relay = relayCard.input("relay.example.com", prefs.getString("relay", RelayTransport.DEFAULT_HOST) ?: RelayTransport.DEFAULT_HOST)
        relay.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI

        // ---- A: connect to B ----
        val clientCard = page.card("Connect to B", "Paste the pairing code shown on B, or type B's details.")
        val paste = clientCard.full(secondary("Paste pairing code"), top = 10, height = 44)
        val remote = clientCard.input("B device ID (32 characters)", prefs.getString("remote", "") ?: "", mono = true)
        val remoteKey = clientCard.input("B pairing key (64 characters)", prefs.getString("remoteKey", "") ?: "", mono = true)
        remoteKey.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        val showKey = CheckBox(this).apply { text = "Show key"; setTextColor(muted); clientCard.addView(this) }
        showKey.setOnCheckedChangeListener { _, on ->
            remoteKey.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                (if (on) android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
            remoteKey.typeface = android.graphics.Typeface.MONOSPACE; remoteKey.setSelection(remoteKey.text.length)
        }
        clientCard.label("Browser engine", 13f, muted, top = 8)
        val engineChoice = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, engines.map { it.title })
            setSelection(engines.indexOfFirst { it.pref == prefs.getString("engine", Engine.SYSTEM.pref) }.coerceAtLeast(0))
            clientCard.addView(this, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(6) })
        }
        val engineInfo = clientCard.label("", 12f, muted, top = 4)
        engineChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, rowId: Long) { engineInfo.text = engines[position].description }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        clientCard.label("Start page", 13f, muted, top = 10)
        val startPage = clientCard.input("example.com", prefs.getString("home", "https://example.com/") ?: "https://example.com/")
        startPage.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        val connect = clientCard.full(primary("Connect and browse"), top = 16)
        val clientStatus = clientCard.label("Start sharing on B first, then connect.", 13f, muted, top = 10)

        // ---- B: share this phone's internet ----
        val serverCard = page.card("Share this phone's internet", "A browses through this phone. Keep it online and charged.")
        val serverState = serverCard.label("", 15f, bold = true, top = 10)
        serverCard.label("Pairing code for A", 13f, muted, top = 12)
        val codePreview = serverCard.label("", 13f, ink, top = 4).apply {
            typeface = android.graphics.Typeface.MONOSPACE; background = rounded(0xFFF7F9FC.toInt(), 10, 0xFFD5DCE6.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(10)); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        val codeButtons = horizontal()
        serverCard.addView(codeButtons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val copyCode = secondary("Copy code").also { codeButtons.addView(it, LinearLayout.LayoutParams(0, dp(44), 1f)) }
        codeButtons.addView(android.view.View(this), LinearLayout.LayoutParams(dp(10), 1))
        val shareCode = secondary("Send to A…").also { codeButtons.addView(it, LinearLayout.LayoutParams(0, dp(44), 1f)) }
        serverCard.label("Anyone with this code can browse through this phone. Share it only with your own devices.", 12f, muted, top = 8)
        val details = serverCard.label("Show device ID and key", 13f, accent, top = 10)
        val detailText = serverCard.label("", 12f, muted, top = 4).apply { typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true); visibility = android.view.View.GONE }
        details.setOnClickListener {
            val shown = detailText.visibility == android.view.View.VISIBLE
            detailText.visibility = if (shown) android.view.View.GONE else android.view.View.VISIBLE
            detailText.text = "Device ID\n$id\n\nPairing key\n$key"
            details.text = if (shown) "Show device ID and key" else "Hide device ID and key"
        }
        val serverToggle = serverCard.full(primary("Start sharing"), top = 16)
        serverCard.label("Sessions last up to 5 hours. Use Stop in the notification or here to end sharing.", 12f, muted, top = 8)

        fun currentRelay() = relay.text.toString().trim()
        fun updateCode() { codePreview.text = pairingCode(currentRelay(), id, key) }
        relay.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { updateCode() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        updateCode()
        fun updateServer() {
            val online = ServerService.status.startsWith("Online")
            serverState.text = "● " + ServerService.status
            serverState.setTextColor(if (online) 0xFF1E8E3E.toInt() else if (ServerService.running) 0xFFE37400.toInt() else muted)
            serverToggle.text = if (ServerService.running) "Stop sharing" else "Start sharing"
            serverToggle.background = rounded(if (ServerService.running) 0xFFD93025.toInt() else accent, 12)
        }
        ServerService.onStatus = { updateServer() }
        updateServer()

        fun selectMode(b: Boolean) {
            prefs.edit().putBoolean("modeB", b).apply()
            clientCard.visibility = if (b) android.view.View.GONE else android.view.View.VISIBLE
            serverCard.visibility = if (b) android.view.View.VISIBLE else android.view.View.GONE
            for ((button, selected) in listOf(modeA to !b, modeB to b)) {
                button.background = if (selected) rounded(surface, 11) else null
                button.setTextColor(if (selected) accent else muted)
                button.typeface = if (selected) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
            }
        }
        modeA.setOnClickListener { selectMode(false) }
        modeB.setOnClickListener { selectMode(true) }
        selectMode(prefs.getBoolean("modeB", false))

        fun validRelay(): String? {
            val host = currentRelay()
            if (!host.matches(Regex("[A-Za-z0-9.-]{1,253}"))) { relay.error = "Enter a hostname such as relay.example.com"; relay.requestFocus(); return null }
            prefs.edit().putString("relay", host).apply()
            return host
        }
        copyCode.setOnClickListener {
            if (validRelay() == null) return@setOnClickListener
            getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("Network Relay pairing code", codePreview.text))
            toast("Pairing code copied")
        }
        shareCode.setOnClickListener {
            if (validRelay() == null) return@setOnClickListener
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, codePreview.text.toString()), "Send pairing code to A"))
        }
        paste.setOnClickListener {
            val clip = getSystemService(android.content.ClipboardManager::class.java).primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            val code = parsePairingCode(text)
            if (code == null) { toast("No pairing code on the clipboard. Copy it on B first."); return@setOnClickListener }
            relay.setText(code.first); remote.setText(code.second); remoteKey.setText(code.third)
            relay.error = null; remote.error = null; remoteKey.error = null
            toast("Pairing details filled in")
        }
        fun startServer() {
            val host = validRelay() ?: return
            if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                afterNotificationPermission = { startServer() }
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 41)
                return
            }
            startForegroundService(Intent(this, ServerService::class.java).putExtra("relay", host))
            serverState.text = "● Starting…"
        }
        serverToggle.setOnClickListener {
            if (ServerService.running) stopService(Intent(this, ServerService::class.java)) else startServer()
        }

        // ============================== Browser screen ==============================
        val browserPage = vertical().apply { setBackgroundColor(surface); visibility = android.view.View.GONE }
        root.addView(browserPage, FrameLayout.LayoutParams(-1, -1))
        val bar = horizontal().apply { setPadding(dp(6), dp(6), dp(6), dp(6)) }
        browserPage.addView(bar, LinearLayout.LayoutParams(-1, -2))
        fun barButton(label: String, description: String) = Button(this).apply {
            text = label; textSize = 20f; setTextColor(ink); contentDescription = description
            background = null; stateListAnimator = null; setPadding(0, 0, 0, 0)
            bar.addView(this, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        val back = barButton("‹", "Back")
        val address = EditText(this).apply {
            setSingleLine(true); textSize = 15f; hint = "Search or enter address"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
            background = rounded(0xFFF1F3F4.toInt(), 22); setPadding(dp(16), dp(8), dp(16), dp(8)); setSelectAllOnFocus(true)
            bar.addView(this, LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(2); rightMargin = dp(2) })
        }
        val reload = barButton("⟳", "Reload")
        val menu = barButton("⋮", "Menu")
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = android.view.View.INVISIBLE }
        browserPage.addView(progress, LinearLayout.LayoutParams(-1, dp(3)))
        val status = TextView(this).apply { textSize = 12f; setTextColor(muted); setPadding(dp(12), dp(2), dp(12), dp(4)) }
        browserPage.addView(status, LinearLayout.LayoutParams(-1, -2))
        val holder = FrameLayout(this)
        browserPage.addView(holder, LinearLayout.LayoutParams(-1, 0, 1f))

        fun setProgress(p: Int) {
            progress.progress = p
            progress.visibility = if (p in 1..99) android.view.View.VISIBLE else android.view.View.INVISIBLE
        }
        fun showHome(message: String) {
            browserPage.visibility = android.view.View.GONE; home.visibility = android.view.View.VISIBLE
            connect.isEnabled = true; engineChoice.isEnabled = true; modeB.isEnabled = true
            clientStatus.text = message
        }
        fun disconnect(message: String = "Disconnected.") { generation++; closeBrowser(); showHome(message) }

        fun navigate(input: String) {
            val value = input.trim()
            if (value.isEmpty()) return
            // Text without a dot or scheme is treated as a search.
            val url = when {
                value.contains("://") -> value
                value.contains('.') && !value.contains(' ') -> "https://$value"
                else -> "https://duckduckgo.com/?q=" + android.net.Uri.encode(value)
            }
            val uri = android.net.Uri.parse(url)
            if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) { status.text = "Enter an HTTP or HTTPS address"; return }
            address.clearFocus()
            getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(address.windowToken, 0)
            web?.loadUrl(url); gecko?.load(url)
        }
        address.setOnEditorActionListener { _, _, _ -> navigate(address.text.toString()); true }
        back.setOnClickListener { web?.let { if (it.canGoBack()) it.goBack() }; gecko?.back() }
        reload.setOnClickListener { web?.reload(); gecko?.reload() }
        fun showNetworkDetails() {
            val log = TextView(this).apply {
                setPadding(dp(20), dp(12), dp(20), dp(12)); setTextIsSelectable(true); textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                text = synchronized(networkEvents) {
                    "Relay tunnel log (latest 200 events).\nHTTPS paths, headers and status codes are encrypted.\n\n" +
                        networkEvents.joinToString("\n").ifEmpty { "No connections recorded yet." }
                }
            }
            android.app.AlertDialog.Builder(this).setTitle("Network details")
                .setView(ScrollView(this).apply { addView(log) })
                .setPositiveButton("Close", null)
                .setNeutralButton("Clear") { _, _ -> synchronized(networkEvents) { networkEvents.clear() } }
                .show()
        }
        menu.setOnClickListener {
            PopupMenu(this, menu).apply {
                this.menu.add("Start page"); this.menu.add("Network details"); this.menu.add("Disconnect")
                setOnMenuItemClickListener { item ->
                    when (item.title) {
                        "Start page" -> navigate(startPage.text.toString())
                        "Network details" -> showNetworkDetails()
                        "Disconnect" -> disconnect()
                    }
                    true
                }
            }.show()
        }
        onBack = {
            when {
                browserPage.visibility != android.view.View.VISIBLE -> false
                web?.canGoBack() == true -> { web?.goBack(); true }
                gecko?.canGoBackNow == true -> { gecko?.back(); true }
                else -> {
                    android.app.AlertDialog.Builder(this).setTitle("Disconnect from B?")
                        .setPositiveButton("Disconnect") { _, _ -> disconnect() }
                        .setNegativeButton("Keep browsing", null).show()
                    true
                }
            }
        }

        // ================================ Connect (A) ================================
        connect.setOnClickListener {
            val host = validRelay() ?: return@setOnClickListener
            val device = remote.text.toString().trim().lowercase(); val pairing = remoteKey.text.toString().trim().lowercase()
            if (!device.matches(Regex("[a-f0-9]{32}"))) { remote.error = "32 characters, 0-9 and a-f"; remote.requestFocus(); return@setOnClickListener }
            if (!pairing.matches(Regex("[a-f0-9]{64}"))) { remoteKey.error = "64 characters, 0-9 and a-f"; remoteKey.requestFocus(); return@setOnClickListener }
            val engine = engines[engineChoice.selectedItemPosition]
            val firstPage = startPage.text.toString().trim().ifEmpty { "https://example.com/" }
            prefs.edit().putString("remote", device).putString("remoteKey", pairing)
                .putString("engine", engine.pref).putString("home", firstPage).apply()
            // A WebView provider is fixed for the life of the process; switching needs a cold start.
            val loaded = webViewProvider
            if (engine != Engine.GECKO && loaded != null && loaded != engine) {
                android.app.AlertDialog.Builder(this).setTitle("Restart required")
                    .setMessage("${loaded.title} is already loaded in this app. Restart the app to use ${engine.title}. Sharing (B) running in this app will also stop.")
                    .setPositiveButton("Restart") { _, _ -> restartApp() }
                    .setNegativeButton("Cancel", null).show()
                return@setOnClickListener
            }
            closeBrowser()
            val current = ++generation
            connect.isEnabled = false; engineChoice.isEnabled = false; modeB.isEnabled = false
            clientStatus.text = "Connecting…"
            fun fail(message: String) {
                if (generation != current) return
                generation++; closeBrowser(); showHome(message)
            }
            fun startProxy(port: Int): BrowserProxy? = try { BrowserProxy(host, device, pairing, port) { event -> recordNetwork(event) } }
                catch (e: Exception) { fail("Unable to start browser: ${e.message}"); null }
            fun showBrowser(view: android.view.View) {
                holder.removeAllViews(); holder.addView(view, FrameLayout.LayoutParams(-1, -1))
                home.visibility = android.view.View.GONE; browserPage.visibility = android.view.View.VISIBLE
                status.text = "Connected through B · ${engine.title}"
                address.setText(firstPage)
                navigate(firstPage)
            }

            if (engine == Engine.GECKO) {
                // Gecko reads its proxy port once per process, so later sessions re-bind the same port.
                val local = startProxy(GeckoBrowser.proxyPort) ?: return@setOnClickListener
                proxy = local
                try { GeckoBrowser.runtime(this, local.port) }
                catch (e: Exception) { fail("Unable to start GeckoView: ${e.message}"); return@setOnClickListener }
                val browser = GeckoBrowser(this, object : GeckoBrowser.Events {
                    private var failed = false
                    override fun started(url: String) { failed = false; if (!address.hasFocus()) address.setText(url); status.text = "Loading through B…" }
                    override fun finished(success: Boolean) { setProgress(100); if (success && !failed) status.text = "Loaded through B · ${engine.title}" }
                    override fun progress(percent: Int) { setProgress(percent) }
                    override fun failed(message: String) { failed = true; status.text = message }
                    override fun requestAndroidPermissions(permissions: Array<String>, result: (Boolean) -> Unit) {
                        permissionResult?.invoke(false)
                        permissionResult = result
                        requestPermissions(permissions, 43)
                    }
                })
                gecko = browser
                showBrowser(browser.view)
                return@setOnClickListener
            }

            fun openWebView() {
                if (destroyed || generation != current) return
                webViewProvider = engine
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) { fail("This WebView does not support the browser proxy. Update it or choose another engine."); return }
                val local = startProxy(0) ?: return
                proxy = local
                clientStatus.text = "Configuring browser…"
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
                            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                cancelMediaRequest(); failed = false
                                if (!address.hasFocus()) address.setText(url)
                                status.text = "Loading through B…"
                            }
                            override fun onPageFinished(view: WebView, url: String) { if (!failed) status.text = "Loaded through B · ${engine.title}" }
                            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                if (request.isForMainFrame) { failed = true; status.text = "Load failed: ${error.description}. Check B and the relay." }
                            }
                        }
                        browser.webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView, newProgress: Int) { setProgress(newProgress) }
                            override fun onPermissionRequest(request: PermissionRequest) {
                                requestMedia(request)
                            }
                            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                                if (mediaRequest === request) {
                                    mediaRequest = null; mediaResources = emptyArray()
                                    mediaDialog?.dismiss(); mediaDialog = null
                                }
                            }
                        }
                        web = browser
                        showBrowser(browser)
                    }
                }
            }
            if (engine == Engine.CHROMIUM) {
                clientStatus.text = "Preparing bundled Chromium…"
                loadBundledChromium({ if (generation == current) clientStatus.text = it }) { error ->
                    if (error != null) fail("Bundled Chromium failed to load: ${error.javaClass.simpleName}: ${error.message}")
                    else openWebView()
                }
            } else openWebView()
        }
        // Load the bundled Chromium early (it copies ~100 MB on first use) so Connect is quick.
        if (BuildConfig.BUNDLED_CHROMIUM && webViewProvider == null && prefs.getString("engine", null) == Engine.CHROMIUM.pref) {
            loadBundledChromium({}) { error -> if (error != null) recordNetwork("Bundled Chromium failed to load: ${error.message}") }
        }
    }
    private fun closeBrowser() {
        cancelMediaRequest()
        web?.let { it.stopLoading(); (it.parent as? android.view.ViewGroup)?.removeView(it); it.destroy() }
        web = null
        gecko?.close(); gecko = null
        permissionResult?.invoke(false); permissionResult = null
        proxy?.close(); proxy = null
        // Keep the last proxy override: a closed proxy fails instead of falling back to A's network.
    }
    override fun onDestroy() { destroyed = true; generation++; ServerService.onStatus = null; onBack = null; closeBrowser(); super.onDestroy() }
}
