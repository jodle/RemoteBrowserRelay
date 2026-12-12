#!/usr/bin/env bash
# Puts a Chromium WebView APK where the build looks for it, enabling the
# "Bundled Chromium" engine. Rebuild the app afterwards.
#
#   scripts/fetch-chromium-webview.sh              # latest Cromite arm64 SystemWebView
#   scripts/fetch-chromium-webview.sh my/SystemWebView.apk   # your own Chromium build
#
# Cromite (https://github.com/uazo/cromite) is an open-source, privacy-hardened
# Chromium fork. Its releases can trail Chrome stable; for the newest security
# fixes, build //android_webview:system_webview_apk from Chromium source and
# pass that APK instead. Re-run this script and rebuild to update.
set -euo pipefail
cd "$(dirname "$0")/.."
dest=app/src/main/assets/chromium-webview.apk
mkdir -p "$(dirname "$dest")"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT

if [[ $# -ge 1 ]]; then
    cp "$1" "$tmp/webview.apk"
    echo "Using $1"
else
    url=$(curl -fsSL https://api.github.com/repos/uazo/cromite/releases/latest \
        | grep -oE '"browser_download_url": *"[^"]*/arm64_SystemWebView\.apk"' | grep -oE 'https://[^"]+')
    [[ -n "$url" ]] || { echo "Could not find arm64_SystemWebView.apk in the latest Cromite release" >&2; exit 1; }
    echo "Downloading $url"
    curl -fL --retry 3 -o "$tmp/webview.apk" "$url"
fi

unzip -l "$tmp/webview.apk" AndroidManifest.xml >/dev/null 2>&1 || { echo "Not an APK" >&2; exit 1; }
unzip -l "$tmp/webview.apk" 'lib/arm64-v8a/*' >/dev/null 2>&1 || { echo "APK has no arm64-v8a native code" >&2; exit 1; }
mv "$tmp/webview.apk" "$dest"
echo "Installed $dest ($(du -h "$dest" | cut -f1), sha256 $(sha256sum "$dest" | cut -c1-16)…)"
echo "Rebuild the app to enable the Bundled Chromium engine."
