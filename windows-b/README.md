# NetworkRelay Windows B

Windows B replaces Android B as the internet exit device. Keep the existing VPS relay and Android A client. This app makes outbound TLS connections to the relay on port 8446; no incoming firewall rule or port forwarding is required on Windows B.

## Run on Windows

1. Install Python 3.10 or newer with Tcl/Tk. Enable **Add python.exe to PATH** in the installer, then open a new Command Prompt. The scripts accept either `py -3` or `python`.
2. Double-click `run.cmd` in this folder.
3. Under **Pairing**, enter the same relay hostname used on Android A (hostname only, without `https://`). The existing relay must be running with a valid TLS certificate matching that hostname.
4. Click **Start sharing**. The status card turns green with **Online — sharing** and shows uptime, open connections, total connections and data transferred.
5. Click **Copy code**, send the pairing code to Android A, copy it there and tap **Paste pairing code** in **Browse (A)**. This fills in the relay hostname, device ID and pairing key. Tap **Connect and browse**. **▸ Device ID and key** shows the two values separately, with copy buttons and **New key…**, which replaces the key; A then needs the new code.
6. Minimize the window to keep sharing in the background. **Stop sharing** or closing the window closes active connections. Tick **Start sharing automatically when this app opens** to start without clicking.

The **Activity** panel lists connection status and failures (for example a website B cannot resolve). Tick **Show every connection** to also see each opened and closed connection.

Credentials are saved at `%LOCALAPPDATA%\NetworkRelayB\settings.json`, as plaintext in your Windows user profile. Keep the pairing key private: it authorizes access through this PC, including destinations on networks it can reach. The clipboard may retain copied keys. Windows B has its own identity; Android B's credentials are not automatically imported.

## Build an EXE on Windows

Run `build.cmd`. It creates an isolated build environment, installs PyInstaller, and produces `dist\NetworkRelayB.exe`. Copy that EXE to a Windows PC to run without installing Python. Build on Windows; this repository does not include a compiled or signed EXE. Python package installation requires internet access.

## Long sessions

There is no Android five-hour session timer in Windows B. It reconnects every three seconds after relay/network failures. Keep Windows awake and connected to the internet; locking the screen is fine, but sleep, shutdown, sign-out, or closing the app interrupts service. It does not install a Windows service or start automatically at boot. Existing browser connections fail on disconnect; reload pages after reconnection.

For speed, Windows B keeps up to four spare TLS connections to the relay ready while A is browsing (for 90 seconds after the last request, each renewed every 20 seconds). It connects to the website and prepares the relay connection at the same time. When a website cannot be reached, it closes A's tunnel at once instead of letting the relay's 20-second timeout run out.

Traffic uses the PC's selected Windows network route. HTTP and HTTPS TCP tunnels use the same protocol as Android B, with up to 64 concurrent streams. There is no total-byte quota. This does not route other Android apps, implement UDP, or guarantee every website works in WebView. TLS relay certificates and website certificates remain verified.

## Verification

Run `python -m unittest discover -s windows-b/tests -v` from the repository root. The agent integration tests exercise the existing relay handler with in-memory streams. A real Windows GUI, packaged EXE, and end-to-end TLS/device test must still be verified on Windows.
