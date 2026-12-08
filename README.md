# NetworkRelay 4.3 — in-app browser

Browse HTTP and HTTPS websites inside NetworkRelay on Android A using Android B's connection. The setup is Android A → VPS relay → Android B → website. Websites see B's outgoing public IP. No Ubuntu agent is required. There is no domain allowlist and no page-size or total byte quota. Pages render in Android System WebView with JavaScript, images, cookies and local storage. A maximum of 48 simultaneous proxy connections on A and 64 streams per B bounds resource use; these are concurrency limits, not browsing quotas.

## Windows B app

To use a Windows PC as B while keeping Android A and the existing VPS relay, see [Windows B setup](windows-b/README.md). The desktop app provides Start/Stop controls, saved pairing credentials, automatic reconnection, and an EXE build script.

## Upgrade and run

**Update the Python relay and BOTH Android installations together.** The new protocol is incompatible with the earlier approved-page demo. Stop the old Python process before starting this one. Device IDs and pairing keys are preserved when installing with the same signing key and application ID (`com.networkrelay.app.v4`).

1. On the relay machine, install Python 3.10 or newer. Set `CERT` to the TLS certificate-chain file and `KEY` to its private-key file. Start `python windows-relay/relay.py`. TCP port 8446 must be reachable. `PORT` can override the Python listener, but the Android transport currently uses 8446.
2. Open `android/` in Android Studio. Use JDK 17, Android SDK 35, and a Gradle version compatible with Android Gradle Plugin 8.7.3 (Gradle 8.9). Sync dependencies and build/install the app on A and B. The wrapper configuration now selects Gradle 8.9. Keep machine-specific SDK paths and IDE files local.
3. On B choose **Server (B)**. Enter the relay hostname matching the certificate, then press **Connect browser / Start server**. Grant notification permission and press Start again if prompted. Wait for **Online — browsing ready** in B's notification.
4. On A choose **Client browser (A)**. Enter the same relay hostname, B's device ID and B's pairing key. Press **Connect browser / Start server**.
5. Enter an HTTP/HTTPS address and press **Go**. Addresses without a scheme default to HTTPS. Connection settings collapse while browsing; use **Show connection settings** to access Disconnect.
6. Keep B online. Use **Stop server** in B's notification to end the server session. Closing A's activity ends its browser tunnels; B's foreground service runs independently.

A recent Android System WebView with proxy override support is required. The app refuses to start the browser if this feature is absent. Site logins use WebView's cookie store; some providers explicitly disallow embedded browsers.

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

## Practical limits

- This version removes the three-site restriction and the 1,024-byte response cap. It cannot guarantee every website works: WebView restrictions, site policies and network reachability still apply.
- B retains the five-hour foreground-service session limit. Android may stop it earlier. It is not a 24/7 service and does not start at boot.
- Only this app's browser uses B. Chrome and other apps are unaffected.
- UDP/QUIC, WebRTC calls, native app links, file-picker uploads, download management, client certificates and browser popup windows are not implemented or validated. Ordinary HTTPS streaming and WebSockets use TCP, but have not been tested on devices.
- The earlier message UI and approved-page protocol have been replaced.

## Validation

Run `python3 -m unittest discover -s windows-relay/tests -v` for the seven in-memory protocol integration tests: unavailable agent, wrong key, invalid destination, duplicate registration, uninvited pipe, eight concurrent binary transfers larger than 1 MB, and disconnect cleanup. These exercise the actual relay handler and binary forwarding with paired streams, without external network access.

Android compilation could not be performed in the editing environment because no Java runtime is available. Real socket/TLS tests were blocked by sandbox socket restrictions. Physical-device WebView behavior remains unverified.

On two test devices, verify HTTPS and HTTP pages, redirects, images/scripts, forms, large pages, back/reload, and two different sites. Compare an IP-check page on A with B's public IP. Then stop B: a new page request on A must fail. Restart B and reload. Verify lock-screen operation separately on B and confirm the notification Stop action closes active requests. Check that credentials survive an app upgrade.
