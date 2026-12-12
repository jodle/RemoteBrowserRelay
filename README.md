# NetworkRelay 4.3 — in-app browser

Browse HTTP and HTTPS websites inside NetworkRelay on Android A using Android B's connection. The setup is Android A → VPS relay → Android B → website. Websites see B's outgoing public IP. No Ubuntu agent is required. There is no domain allowlist and no page-size or total byte quota. Pages render with JavaScript, images, cookies and local storage in one of three selectable engines (see [Browser engines](#browser-engines)). A maximum of 48 simultaneous proxy connections on A and 64 streams per B bounds resource use; these are concurrency limits, not browsing quotas.

## Windows B app

To use a Windows PC as B while keeping Android A and the existing VPS relay, see [Windows B setup](windows-b/README.md). The desktop app provides Start/Stop controls, saved pairing credentials, automatic reconnection, and an EXE build script.

## Upgrade and run

**Update the Python relay and BOTH Android installations together.** The new protocol is incompatible with the earlier approved-page demo. Stop the old Python process before starting this one. Device IDs and pairing keys are preserved when installing with the same signing key and application ID (`com.networkrelay.app.v4`).

1. On the relay machine, install Python 3.10 or newer. Set `CERT` to the TLS certificate-chain file and `KEY` to its private-key file. Start `python windows-relay/relay.py`. TCP port 8446 must be reachable. `PORT` can override the Python listener, but the Android transport currently uses 8446.
2. Open `android/` in Android Studio, or build with `./gradlew assembleDebug`. Requirements: JDK 17 (newer JDKs such as Android Studio's bundled JDK 25 are rejected by this Gradle setup), Android Gradle Plugin 9.5.3 with Gradle 9.9.4 (selected by the wrapper), Kotlin 2.4, and Android SDK platform 37.2 (Gradle installs it automatically when SDK licences are accepted). Optionally run `android/scripts/fetch-chromium-webview.sh` first to include the Bundled Chromium engine. Build/install the app on A and B. Keep machine-specific SDK paths and IDE files local.
3. On B open **Share internet (B)**, enter the relay hostname matching the certificate, and tap **Start sharing**. Allow notifications when asked; sharing starts automatically. The card shows the live status; wait for **Online — browsing ready**.
4. On B tap **Copy code** (or **Send to A…**) to pass the pairing code, a single `NR1:<relay>:<device id>:<pairing key>` string, to A. **Show device ID and key** reveals the two values for manual entry.
5. On A open **Browse (A)**, copy the code there and tap **Paste pairing code**: relay, device ID and key are filled in. Choose a **Browser engine** and a start page, then tap **Connect and browse**. A remembers B's details for next time.
6. The browser screen has Back, an address bar (press Go on the keyboard; text without a dot is searched with DuckDuckGo through B), Reload and a ⋮ menu with **Start page**, **Network details** and **Disconnect**. The system Back button goes back through pages, then offers to disconnect.
7. Keep B online. Tap **Stop sharing** in the app or **Stop server** in B's notification to end sharing. Closing A's activity ends its browser tunnels; B's foreground service runs independently.

The WebView engines need proxy override support; the app refuses to start them if this feature is absent. Site logins use WebView's cookie store; some providers explicitly disallow embedded browsers.

## Browser engines

A chooses the page engine under **Browser engine (A)**. All three use the same loopback proxy, relay and B; only page rendering differs.

| Engine | What it is | Updates | Notes |
| --- | --- | --- | --- |
| System WebView | Android System WebView (Chromium), configured with `ProxyController` | By Android / Play Store | Default; smallest. |
| Bundled Chromium | A Chromium WebView APK shipped inside this app and loaded only for this app, via the vendored [WebViewUpgrade](android/third_party/webviewup/build.gradle) library | Rebuild the app with a newer APK | Shown only if the build includes `chromium-webview.apk` for the build's CPU architecture. |
| GeckoView | Mozilla's embeddable Firefox engine (`org.mozilla.geckoview`, version pinned in `app/build.gradle.kts`) | Bump the version and rebuild | Independent of the phone's WebView. |

**Bundled Chromium.** Run `android/scripts/fetch-chromium-webview.sh` to download Cromite's arm64 SystemWebView (an open-source Chromium fork), or pass your own APK, e.g. one built from Chromium source with `//android_webview:system_webview_apk`. Then rebuild. Cromite releases can trail Chrome stable (at the time of writing Cromite 153 vs. Chrome 160). Ship a fresh APK regularly for security fixes. The APK is stored compressed in the app (about +160 MB) and unpacked once on first use (about 300 MB on the device, plus extracted native code). The loader replaces Android's WebView lookup through hidden APIs. It works on the devices its authors list, but must be validated on yours.

**Switching engines.** Android fixes the WebView implementation (system or bundled) for the lifetime of the app process. Switching between System WebView and Bundled Chromium after one has been used asks to restart the app, which also stops a server (B) running in the same app. GeckoView can be selected at any time.

**GeckoView networking.** The proxy is written into GeckoView's preferences once per app process. Later connections re-bind the same loopback port. Direct fallback, DNS-over-HTTPS, DNS prefetch, HTTP/3 (QUIC) and captive-portal/connectivity checks are disabled. WebRTC is limited to proxied candidates (`media.peerconnection.ice.proxy_only`), so unlike the WebView engines it does not send UDP from A's own network. GeckoView itself fetches Mozilla settings/update data (for example `firefox.settings.services.mozilla.com`); this traffic also goes through B. With B stopped, pages fail instead of loading directly.

**CPU architecture and size.** Builds target arm64-v8a by default. For an x86_64 emulator use `./gradlew assembleDebug -Prelay.abi=x86_64`; GeckoView's x86_64 build is used, and Bundled Chromium is omitted because Cromite publishes only arm64 WebView builds. Approximate debug APK sizes: about 120 MB without Bundled Chromium, about 280 MB with it.

## Camera and microphone on Android A

Rebuild and install the updated Android app on A. Open an HTTPS website inside the connected browser (any engine) and use its camera/microphone button. Approve the prompt showing the website origin, then approve Android's camera and/or microphone dialog. Access is limited to the requested camera/microphone resources; other WebView permission types are denied. Requests from a different origin than the top-level page are denied. Navigation or disconnect cancels pending requests. With GeckoView, Android's permission dialog may appear before the website-origin prompt.

If previously denied, enable Camera and Microphone under Android Settings → Apps → Network Relay → Permissions, then retry the website action. Device-wide camera/microphone privacy switches must also allow access. Capture uses A's hardware. This change adds permission handling, not file-picker uploads or WebRTC transport through B. WebRTC media may use A's direct network outside the HTTP proxy; do not assume a live call uses B's IP.

## Traffic and protocol

A's WebView → A's loopback HTTP proxy → TLS relay → B's outbound TCP socket → website.

HTTPS uses HTTP CONNECT. Website TLS runs between A's WebView and the website, inside the relay tunnel; certificates are verified normally. The relay does not decrypt website HTTPS. Plain HTTP is unencrypted at the website layer. The relay sees pairing credentials, destination names/ports, timing and traffic volume, so use a relay you control and keep pairing keys private. B resolves destination hostnames and opens the outbound connection. Pairing keys authorize destination access through B, including networks B can reach.

The loopback proxy has no direct-network fallback. It waits for WebView proxy configuration before loading pages, removes implicit local-address bypass rules, and keeps the closed proxy configured after disconnect. This applies to WebView HTTP/HTTPS networking; it is not a device-wide VPN or a guarantee about UDP/WebRTC traffic.

Each website TCP connection uses a separate authenticated TLS tunnel. The B control connection receives heartbeat and OPEN commands, while separate PIPE connections carry binary data. Registration and pending connections are held in relay memory. A relay restart ends existing streams; B retries every three seconds. Reload a failed page after B reconnects.

Protocol commands (ASCII newline-terminated, followed by raw bytes after READY):

| Command | Purpose |
| --- | --- |
| `AGENT2 <device-id> <pairing-key>` | Register B's control connection |
| `PING <nonce>` / `PONG <nonce>` | Control heartbeat |
| `TUNNEL <device-id> <pairing-key> <host> <port>` | A requests a destination connection |
| `OPEN <one-time-token> <host> <port>` | Relay asks B to connect |
| `PIPE <one-time-token> <pairing-key>` | B attaches its outbound connection |

## Speed

A new website connection used to wait for several round trips before data could flow: A's TCP + TLS handshake with the relay, the relay's READY, then B's website connection, followed by B's own TCP + TLS handshake with the relay. Without changing the relay or the protocol:

- A and B keep a few spare TLS connections to the relay ready while browsing (A: 6, B: 4; for 90 seconds after the last request, each renewed every 20 seconds, before the relay's 30-second limit). A spare that turns out to be closed is retried once on a new connection.
- A sends the browser's first bytes right behind the `TUNNEL` command instead of waiting for `READY`; the relay buffers them until B is attached. `READY` is still checked before anything reaches the browser. If B is offline, the browser sees a closed connection, and the reason is recorded in Network details.
- B connects to the website and prepares its relay connection at the same time.
- When B cannot reach a website (for example DNS failure), it attaches and closes immediately, so A's tunnel ends in well under a second instead of after the relay's 20-second timeout. Previously each such host tied up a browser connection for 20 seconds.
- Android sockets disable Nagle's algorithm (`TCP_NODELAY`), so small packets are not delayed; Windows B uses larger stream buffers.

In a local benchmark with 100 ms of simulated delay on the A–relay and B–relay links, one request on a new tunnel fell from 621 ms to 342 ms, and 24 requests (6 in parallel) from 2.6 s to 1.7 s. A tunnel to an unreachable host now closes after 0.3 s instead of 20 s.

"Tunnel failed: SocketException: Socket closed" entries were not real failures. When one direction of a tunnel ended, it closed both sockets, and the other direction's read was reported as a failure. Tunnel ends and browser-cancelled requests are no longer reported. Real failures are described, for example "B could not reach this website".

## Practical limits

- This version removes the three-site restriction and the 1,024-byte response cap. It cannot guarantee every website works: WebView restrictions, site policies and network reachability still apply.
- B retains the five-hour foreground-service session limit. Android may stop it earlier. It is not a 24/7 service and does not start at boot.
- Only this app's browser uses B. Chrome and other apps are unaffected.
- UDP/QUIC, WebRTC calls, native app links, file-picker uploads, download management, client certificates and browser popup windows are not implemented or validated. Ordinary HTTPS streaming and WebSockets use TCP, but have not been tested on devices.
- The earlier message UI and approved-page protocol have been replaced.

## Validation

Run `python3 -m unittest discover -s windows-relay/tests -v` for the seven in-memory protocol integration tests: unavailable agent, wrong key, invalid destination, duplicate registration, uninvited pipe, eight concurrent binary transfers larger than 1 MB, and disconnect cleanup. These exercise the actual relay handler and binary forwarding with paired streams, without external network access.

The Android app compiles with the toolchain above. On an x86_64 Android 17 emulator (`-Prelay.abi=x86_64`), with the Python relay and the Windows B agent running locally, the following were checked:

- GeckoView loaded HTTPS pages through B and failed closed with B stopped.
- GeckoView loaded pages again after B restarted, and after a disconnect/reconnect in the same process.
- System WebView loaded pages through B after switching from GeckoView.

Bundled Chromium could not be validated on the emulator: under arm64 translation its platform support library resolves to the x86_64 system copy. It must be tested on a physical arm64 device. Physical-device behavior of all engines remains unverified.

On two test devices, verify HTTPS and HTTP pages, redirects, images/scripts, forms, large pages, back/reload, and two different sites. Compare an IP-check page on A with B's public IP. Then stop B: a new page request on A must fail. Restart B and reload. Verify lock-screen operation separately on B and confirm the notification Stop action closes active requests. Check that credentials survive an app upgrade.
