#!/bin/sh
# Prints the two values passkeys need from an app's signing certificate:
#   - the WebAuthn origin for CIRAVA_WEBAUTHN_ORIGINS  (android:apk-key-hash:<base64url SHA-256>)
#   - the SHA-256 fingerprint for well-known/assetlinks.json
#
#   sh scripts/android-origin.sh "AB:CD:…"          # a SHA-256 fingerprint, as Play Console shows it
set -eu
fp=$(printf '%s' "${1:?usage: android-origin.sh <SHA-256 fingerprint with colons>}" | tr -d ' ' | tr 'a-f' 'A-F')
hex=$(printf '%s' "$fp" | tr -d ':')
b64=$(printf '%s' "$hex" | xxd -r -p | openssl base64 -A | tr '+/' '-_' | tr -d '=')
echo "CIRAVA_WEBAUTHN_ORIGINS=android:apk-key-hash:$b64"
echo "assetlinks sha256_cert_fingerprints: $fp"
