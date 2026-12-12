# Chromium-based Android A — build preparation

Status: build tooling is implemented; the Chromium browser fork and relay startup integration are NOT implemented or built. The existing Android app is still WebView-based. Running this workflow produces upstream Chromium, not a NetworkRelay replacement. Do not use that APK expecting traffic to exit through B.

## Build machine

Use x86-64 Linux, Git, Python 3, at least 100 GB free disk, and preferably more than 16 GB RAM. Chromium Android builds are not supported directly on Windows or macOS. The checkout and toolchain are downloaded separately from this repository. Chromium obtains its Android SDK/NDK and Java tooling through its dependencies/hooks; this is not the existing Gradle build.

Official instructions: https://chromium.googlesource.com/chromium/src/+/main/docs/android_build_instructions.md

## Reproducible upstream baseline

From the NetworkRelay project directory:

```bash
python3 chromium-a/build.py doctor --work /tmp/networkrelay-chromium
```

Use a durable checkout directory instead of `/tmp` on your own build machine. First prepare the download tools. This step has a 180-second timeout and prints a heartbeat every 20 seconds:

```bash
python3 chromium-a/build.py tools --work /tmp/networkrelay-chromium
```

Stop if tool setup fails; source/build commands cannot work until it succeeds. The fetch action resolves Chromium main to an exact commit on first use, saves that revision, and reuses it on retries. You may override it with `--revision` followed by a real 40-character commit hash. Main is a development baseline, not a stable browser release.

```bash
python3 chromium-a/build.py fetch --work /tmp/networkrelay-chromium
```

This is a large download and can take hours. Install the Linux build dependencies using Chromium's own script (this changes system packages and may request sudo):

```bash
cd /tmp/networkrelay-chromium/chromium/src
./build/install-build-deps.sh
```

Return to the NetworkRelay directory, then run:

```bash
python3 chromium-a/build.py hooks --work /tmp/networkrelay-chromium
python3 chromium-a/build.py build --work /tmp/networkrelay-chromium --cpu arm64
python3 chromium-a/build.py install --work /tmp/networkrelay-chromium --cpu arm64
```

Installation requires Android A connected through USB with USB debugging enabled. The APK is under `chromium/src/out/NetworkRelay-arm64/apks/ChromePublic.apk`. The upstream browser may install alongside the existing NetworkRelay app; it does not replace its package.

## Required integration work after source checkout

1. Inspect startup, GN targets, Android manifest, and proxy configuration at the selected source revision. Add a separate application identity and NetworkRelay settings entry.
2. Port the existing `BrowserProxy.kt` and `RelayTransport.kt` into the browser's GN-managed Android module. Keep credentials inside the app's private storage, separate from command-line flags and logs.
3. Start the loopback relay proxy in the browser process before browser network contexts can send requests. Handle process recreation, settings changes, backgrounding, and disconnect cleanup.
4. Configure Chromium's network contexts with a mandatory loopback proxy and no direct fallback or implicit loopback bypass. Integrate the configuration into native startup/profile lifecycle; WebView's ProxyController does not configure Chromium.
5. Retain Chromium's normal origin-specific permission UI and Android runtime camera/microphone requests. Test the actual build on A; existing WebView permission handling does not transfer automatically.
6. Decide and implement WebRTC transport policy. The current relay is TCP-only and provides no UDP relay. Do not claim that camera/microphone calls use B until tested. QUIC, DNS, service workers, downloads and background browser networking also require routing validation.
7. Test against the existing VPS relay and Windows/Android B: HTTP, HTTPS, binary transfers, redirects, forms, uploads, multiple tabs and recovery. Stop B and the relay separately and verify no direct fallback. Inspect real network traffic, not only an IP-check page.
8. Maintain signed builds and regularly update Chromium with reviewed/retested integration patches. Do not distribute a stale fork as a secure browser.

No speculative upstream patches are applied by this tool. Native startup hooks must be implemented against the checked-out source, then compiled and tested. The first local fetch attempt failed because the editing environment could not resolve `chromium.googlesource.com`; no Chromium source checkout was created.

## Tool checks

```bash
python3 -m unittest discover -s chromium-a/tests -v
```

## First milestone acceptance

The milestone is complete only when `ChromePublic.apk` is built, installed on A, opens HTTP/HTTPS pages, and its normal camera/microphone permission prompts are tested on a suitable HTTPS site. Camera/microphone use requires real device hardware and Android permissions. This upstream baseline uses A's normal internet connection; B is not involved yet. No fingerprint modification or Google Chrome branding is added.
