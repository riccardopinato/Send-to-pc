#!/usr/bin/env bash
# Run as ONE shell process. android-emulator-runner executes 'script:' lines
# independently, so multiline loops cannot be embedded there.
set -Eeuo pipefail

adb wait-for-device
ready=0
for attempt in $(seq 1 36); do
  boot="$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
  if [[ "$boot" == "1" ]] && adb shell cmd package list packages android >/dev/null 2>&1; then
    ready=1
    break
  fi
  echo "Waiting for emulator package manager ($attempt/36)"
  sleep 5
done
if [[ "$ready" != "1" ]]; then
  echo "::error::Android emulator package manager did not become ready"
  adb devices -l || true
  exit 1
fi

adb logcat -c
# A runner transient must not be interpreted as a WebRTC failure.
if ! ./gradlew installDebug installDebugAndroidTest --stacktrace; then
  echo "::warning::First APK install failed; checking package manager before a bounded retry"
  adb wait-for-device
  adb shell cmd package list packages android >/dev/null
  sleep 8
  ./gradlew installDebug installDebugAndroidTest --stacktrace
fi

node remote-browser-src/pairing-service/test/android-chromium-interop.playwright.mjs
