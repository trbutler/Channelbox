#!/usr/bin/env bash
# Signed cablebox release build (A2457).
#
# One command, from a clean checkout of a pushed commit:
#   ./tools/sign-release.sh
#
# It builds both release APKs (:app and :inlineplayer) signed with the key the
# test box already trusts, then proves the signatures: the script FAILS unless
# apksigner verifies both APKs AND both carry the expected certificate.
#
# Environment (set once per build host, outside any checkout):
#   SIGNING_KEYSTORE_PATH   path to the shared keystore (on oliver: the copy of
#                           Wellingtonia's ~/.android/debug.keystore)
#   SIGNING_KEY_ALIAS       key alias in that keystore (debug key: androiddebugkey)
#   SIGNING_STORE_PASSWORD  keystore password (debug key: android)
#   SIGNING_KEY_PASSWORD    key password (debug key: android)
#   ANDROID_HOME            optional; defaults to ~/Library/Android/sdk on macOS,
#                           /opt/android-sdk elsewhere (Wellingtonia layout)
#
# The build itself runs through the A2280 gate (tools/gate.sh: unit tests plus
# both release assemblies). APKs land at:
#   app/build/outputs/apk/release/app-release.apk
#   inlineplayer/build/outputs/apk/release/inlineplayer-release.apk
#
# Memory (the build host also serves a model): Gradle and Kotlin heap caps live
# in the build account's ~/.gradle/gradle.properties, outside every checkout.
# This script starts no daemon of its own and stops any running one at the end.
#
# macOS + Linux portable (no GNU-only flags).

set -uo pipefail

EXPECTED_CERT_SHA256="1a66b54ac115e10003c52f617fd9cbe2b30e327acef50ecdddf40703b8eb3b13"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

fail() { echo "sign-release: FAIL: $*" >&2; exit 1; }

# --- SDK (no per-checkout hand edits) ---------------------------------------
if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME" ]; then
  SDK="$ANDROID_HOME"
elif [ -d "$HOME/Library/Android/sdk" ]; then
  SDK="$HOME/Library/Android/sdk"
elif [ -d /opt/android-sdk ]; then
  SDK=/opt/android-sdk
else
  fail "no Android SDK found (set ANDROID_HOME)"
fi
export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"

newest_tool() { ls -d "$SDK"/build-tools/*/"$1" 2>/dev/null | sort | tail -1; }
APKSIGNER="$(newest_tool apksigner)"
AAPT2="$(newest_tool aapt2)"
[ -n "$APKSIGNER" ] || fail "apksigner not found under $SDK/build-tools"
[ -n "$AAPT2" ] || fail "aapt2 not found under $SDK/build-tools"

# --- key (fail fast: without it Gradle would silently use the local debug key,
# whose signature the test box refuses) ---------------------------------------
# Per-host key location, outside any checkout, so interactive and non-interactive
# shells both work with no per-checkout edits (may be overridden by exporting
# CABLEBOX_SIGNING_ENV or the SIGNING_* variables directly).
if [ -z "${SIGNING_KEYSTORE_PATH:-}" ]; then
  SIGNING_ENV="${CABLEBOX_SIGNING_ENV:-$HOME/.config/cablebox/signing.env}"
  [ -f "$SIGNING_ENV" ] && . "$SIGNING_ENV"
fi
[ -n "${SIGNING_KEYSTORE_PATH:-}" ] || fail "SIGNING_KEYSTORE_PATH is not set"
[ -f "$SIGNING_KEYSTORE_PATH" ] || fail "keystore not found: $SIGNING_KEYSTORE_PATH"

# --- build through the A2280 gate --------------------------------------------
rc=0
./tools/gate.sh || rc=$?
./gradlew --console=plain --stop >/dev/null 2>&1 || true
[ $rc -eq 0 ] || fail "gate failed (see its log path above)"

# --- prove both signatures ----------------------------------------------------
check_apk() {
  local apk="$1" certs fp norm badge package vcode vname
  [ -f "$apk" ] || fail "missing APK: $apk"
  "$APKSIGNER" verify "$apk" >/dev/null || fail "$apk is not signed (apksigner verify failed)"
  certs="$("$APKSIGNER" verify --print-certs "$apk")"
  fp="$(printf '%s\n' "$certs" | awk '/certificate SHA-256 digest:/ {print $NF; exit}')"
  if [ -z "$fp" ]; then
    fp="$(printf '%s\n' "$certs" | grep -oE '[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){31}' | head -1)"
  fi
  [ -n "$fp" ] || fail "no SHA-256 certificate digest for $apk"
  norm="$(printf '%s' "$fp" | tr -d ':' | tr 'A-F' 'a-f')"
  [ "$norm" = "$EXPECTED_CERT_SHA256" ] \
    || fail "$apk signer $norm is not the test-box key $EXPECTED_CERT_SHA256"
  badge="$("$AAPT2" dump badging "$apk" | head -1)"
  package="$(printf '%s' "$badge" | sed -n "s/.*name='\([^']*\)'.*/\1/p")"
  vcode="$(printf '%s' "$badge" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p")"
  vname="$(printf '%s' "$badge" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")"
  echo "OK  $apk"
  echo "    signer SHA-256: $norm"
  echo "    package: $package  versionCode: $vcode  versionName: $vname"
}

check_apk app/build/outputs/apk/release/app-release.apk
check_apk inlineplayer/build/outputs/apk/release/inlineplayer-release.apk
echo "sign-release: PASS - both APKs carry the test-box key"
