#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Set ANDROID_HOME}"
: "${APK_KEYSTORE:?Set APK_KEYSTORE to the original signing keystore}"
: "${APK_PASSWORD:?Set APK_PASSWORD}"
tools="$ANDROID_HOME/build-tools/34.0.0"
bash gradlew "$@" :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
unsigned=app/build/outputs/apk/release/app-release-unsigned.apk
info=$("$tools/aapt" dump badging "$unsigned" | sed -n "1p")
code=$(sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p" <<< "$info")
version=$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<< "$info")
[[ "$code" =~ ^[0-9]+$ && "$version" =~ ^[0-9]+(\.[0-9]+)+$ ]]
apk="app/build/outputs/apk/release/GPT-Live-$code.apk"
"$tools/apksigner" sign --ks "$APK_KEYSTORE" --ks-pass env:APK_PASSWORD --out "$apk" "$unsigned"
cert=$("$tools/apksigner" verify --print-certs "$apk")
echo "$cert"
grep -q 'SHA-256 digest: 731e0607621f99b90b8c1512a3be718b2b5bad48864c6babb0582d22955e3439' <<< "$cert"
sha256sum "$apk"
if [[ "${PUBLISH_RELEASE:-}" == 1 ]]; then
    gh release create "v$version" "$apk" --target "$(git rev-parse HEAD)" \
        --title "GPT Live Translate $version" --generate-notes
fi
