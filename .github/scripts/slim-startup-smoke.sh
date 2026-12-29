#!/usr/bin/env bash
# Production-like slim build: R8 enabled, no WebRTC, signed with INTERNAL debug key.
set -euo pipefail

APP="com.riccardopinato.inviaalpc"
APK="app/build/outputs/apk/slim/app-slim.apk"
OUT="build/slim-startup-smoke"
mkdir -p "$OUT"
test -s "$APK"
echo "source_sha=$(git rev-parse HEAD)" > "$OUT/provenance.txt"
echo "variant=slim-internal-debug-signed" >> "$OUT/provenance.txt"
echo "physical_device=NOT_TESTED" >> "$OUT/provenance.txt"

adb install "$APK" > "$OUT/install.txt" 2>&1
adb logcat -c
adb shell am start -W -n "$APP/.MainActivity" > "$OUT/start.txt" 2>&1 || true
sleep 17
adb logcat -d -v threadtime -s AndroidRuntime:E > "$OUT/AndroidRuntime.log" 2>&1 || true
adb shell run-as "$APP" cat shared_prefs/startup_crash_guard.xml > "$OUT/crash-guard.xml" 2>&1 || true
adb shell screencap -p /sdcard/slim-home.png >/dev/null 2>&1 || true
adb pull /sdcard/slim-home.png "$OUT/slim-home.png" >/dev/null 2>&1 || true
PID="$(adb shell pidof -s "$APP" 2>/dev/null | tr -d '\r' || true)"
if grep -Fq "Process: $APP" "$OUT/AndroidRuntime.log" || [ -z "$PID" ]; then
  echo "SLIM_R8_STARTUP_FAIL" | tee "$OUT/outcome.txt"
  grep -A 30 -B 4 "Process: $APP" "$OUT/AndroidRuntime.log" | tail -n 60 || true
  exit 1
fi
echo "SLIM_R8_STARTUP_PASS_PROCESS_$PID" | tee "$OUT/outcome.txt"
