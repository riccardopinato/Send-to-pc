#!/usr/bin/env bash
set -euo pipefail
ROOT=build/arm64-fixed
APP=com.riccardopinato.inviaalpc
echo "API $(adb shell getprop ro.build.version.sdk)" | tee "$ROOT/DEVICE.txt"
echo "device abi $(adb shell getprop ro.product.cpu.abilist)" | tee -a "$ROOT/DEVICE.txt"
echo "native bridge $(adb shell getprop ro.dalvik.vm.native.bridge)" | tee -a "$ROOT/DEVICE.txt"
if ! adb install "$ROOT/SendToPC-RemoteLab-ARM64-R8-RoomFixed-debug.apk" > "$ROOT/install.txt" 2>&1; then
  cat "$ROOT/install.txt"
  echo "ARM64_TRANSLATION_UNAVAILABLE_OR_INSTALL_FAILED" > "$ROOT/outcome.txt"
  exit 1
fi
adb logcat -c
adb shell am start -W -n "$APP/.MainActivity" > "$ROOT/am-start.txt" 2>&1 || true
sleep 18
adb logcat -d -v threadtime -s AndroidRuntime:E > "$ROOT/AndroidRuntime.log" 2>&1 || true
adb shell run-as "$APP" cat shared_prefs/startup_crash_guard.xml > "$ROOT/crash-guard.xml" 2>&1 || true
adb shell screencap -p /sdcard/arm64-screen.png >/dev/null 2>&1 || true
adb pull /sdcard/arm64-screen.png "$ROOT/arm64-screen.png" >/dev/null 2>&1 || true
PID="$(adb shell pidof -s "$APP" 2>/dev/null | tr -d '\r' || true)"
if grep -Fq "Process: $APP" "$ROOT/AndroidRuntime.log" || [ -z "$PID" ]; then
  echo "ROOM_FIXED_ARM64_APK_STARTUP_FAILED" | tee "$ROOT/outcome.txt"
  grep -A 30 -B 4 "Process: $APP" "$ROOT/AndroidRuntime.log" | tail -n 60 || true
  exit 1
fi
echo "ROOM_FIXED_ARM64_APK_STARTUP_PASS_ON_API35_TRANSLATED_EMULATOR" | tee "$ROOT/outcome.txt"
