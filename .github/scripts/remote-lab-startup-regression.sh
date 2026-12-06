#!/usr/bin/env bash
# Real emulator launch gate: reproduces the problem the file-size CI missed.
# Ephemeral emulator only; no physical-phone certification claims.
set -euo pipefail

PACKAGE="com.riccardopinato.inviaalpc"
OUT="build/remote-lab-startup/results"
mkdir -p "$OUT"
FAILED=0

echo "Testing Android emulator (ABI: $(adb shell getprop ro.product.cpu.abi), API $(adb shell getprop ro.build.version.sdk))"

for VARIANT in standard compact native-only native-and-dex; do
  APK="build/remote-lab-startup/apks/${VARIANT}.apk"
  echo "===== BEGIN STARTUP TEST $VARIANT ====="
  test -s "$APK"
  adb uninstall "$PACKAGE" >/dev/null 2>&1 || true
  adb install "$APK" > "$OUT/${VARIANT}-install.txt" 2>&1
  adb logcat -c
  adb shell am start -W -n "$PACKAGE/.MainActivity" > "$OUT/${VARIANT}-am-start.txt" 2>&1 || true
  sleep 16
  adb logcat -d -v threadtime -s AndroidRuntime:E > "$OUT/${VARIANT}-AndroidRuntime.log" 2>&1 || true
  adb shell dumpsys activity activities > "$OUT/${VARIANT}-activities.txt" 2>&1 || true
  adb shell run-as "$PACKAGE" cat shared_prefs/startup_crash_guard.xml > "$OUT/${VARIANT}-crash-guard.xml" 2>&1 || true
  adb shell uiautomator dump /sdcard/remote-lab-ui.xml > "$OUT/${VARIANT}-ui-dump-status.txt" 2>&1 || true
  adb pull /sdcard/remote-lab-ui.xml "$OUT/${VARIANT}-ui.xml" >/dev/null 2>&1 || true
  adb shell screencap -p /sdcard/remote-lab-screen.png >/dev/null 2>&1 || true
  adb pull /sdcard/remote-lab-screen.png "$OUT/${VARIANT}-screen.png" >/dev/null 2>&1 || true
  PID="$(adb shell pidof -s "$PACKAGE" 2>/dev/null | tr -d '\r' || true)"
  if grep -Fq "Process: $PACKAGE" "$OUT/${VARIANT}-AndroidRuntime.log"; then
    echo "$VARIANT FAIL: FATAL_EXCEPTION" | tee "$OUT/${VARIANT}-outcome.txt"
    grep -A 30 -B 5 "Process: $PACKAGE" "$OUT/${VARIANT}-AndroidRuntime.log" | tail -n 65 || true
    FAILED=1
  elif [ -z "$PID" ]; then
    echo "$VARIANT FAIL: APPLICATION_PROCESS_NOT_RUNNING" | tee "$OUT/${VARIANT}-outcome.txt"
    FAILED=1
  else
    echo "$VARIANT PASS: app process $PID remains running after 16s" | tee "$OUT/${VARIANT}-outcome.txt"
  fi
  adb shell am force-stop "$PACKAGE" >/dev/null 2>&1 || true
done

{
  echo "SOURCE_SHA=$(git rev-parse HEAD)"
  echo "ANDROID_EMULATOR_API=33"
  echo "ANDROID_EMULATOR_ABI=x86_64"
  echo "ARM64_REAL_PHONE=NOT_TESTED"
  echo "PLAY_RELEASE=UNCHANGED"
  echo "FURTHER_RUNTIME_INTEROP=NOT_TESTED_BY_THIS_GATE"
  cat "$OUT"/*-outcome.txt
} | tee "$OUT/SUMMARY.txt"

if [ "$FAILED" -ne 0 ]; then
  echo "Startup regression gate failed; inspect AndroidRuntime log + crash-guard XML."
  exit 1
fi
