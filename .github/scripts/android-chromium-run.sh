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

# Validate exact WebCrypto / Android proof compatibility before attempting
# the network transfer. No QR secrets, SDP or local addresses are logged.
qr_test_output="$(adb shell am instrument -w \
  -e class com.riccardopinato.inviaalpc.transfer.RemoteDtlsQrBindingInstrumentedTest \
  com.riccardopinato.inviaalpc.test/androidx.test.runner.AndroidJUnitRunner)"
if ! grep -Eq '^OK \\(3 tests\\)
if [[ "${CI_USE_LOCAL_TURN:-0}" == "1" ]]; then
  runner_ip="$(ip -4 route get 1.1.1.1 | sed -n 's/.* src \([^ ]*\).*/\1/p' | head -n 1)"
  if ! python3 -c 'import ipaddress,sys; address=ipaddress.ip_address(sys.argv[1]); assert address.is_private and not address.is_loopback' "$runner_ip"; then
    echo "::error::Refusing to bind CI TURN outside a private runner address"
    exit 1
  fi
  export CI_TURN_USERNAME="staging-ci"
  export CI_TURN_CREDENTIAL="$(openssl rand -hex 24)"
  export CI_TURN_URL_BROWSER="turn:${runner_ip}:3478"
  export CI_TURN_URL_ANDROID="turn:10.0.2.2:3478"
  turn_log="$(mktemp)"
  turnserver -n --no-cli --no-tls --no-dtls --no-tcp-relay \
    --fingerprint --lt-cred-mech --realm="send-to-pc-ci.invalid" \
    --user="${CI_TURN_USERNAME}:${CI_TURN_CREDENTIAL}" \
    --listening-ip=127.0.0.1 --listening-ip="$runner_ip" \
    --relay-ip="$runner_ip" --listening-port=3478 \
    --min-port=49160 --max-port=49200 --user-quota=4 --total-quota=8 \
    --no-multicast-peers --log-file=stdout >"$turn_log" 2>&1 &
  turn_pid="$!"
  trap 'kill "$turn_pid" 2>/dev/null || true; wait "$turn_pid" 2>/dev/null || true; rm -f "$turn_log"' EXIT
  for attempt in $(seq 1 20); do
    if ! kill -0 "$turn_pid" 2>/dev/null; then
      echo "::error::CI TURN relay failed to start"
      sed -e "s/${CI_TURN_CREDENTIAL}/[REDACTED_SECRET]/g" \
          -e "s/${runner_ip}/[PRIVATE_RUNNER_ADDRESS]/g" "$turn_log" | tail -n 25
      exit 1
    fi
    if ss -lunH | grep -q ':3478'; then break; fi
    sleep 1
  done
  if ! ss -lunH | grep -q ':3478'; then
    echo "::error::CI TURN listener never became ready"
    exit 1
  fi
  echo "Ephemeral private CI TURN listener ready; no external relay deployed"
fi

node remote-browser-src/pairing-service/test/android-chromium-interop.playwright.mjs
 <<< "$qr_test_output"; then
  echo "::error::Android QR-DTLS authentication tests did not pass"
  printf '%s\\n' "$qr_test_output" | tail -n 35
  exit 1
fi
echo "PASS: Android QR-bound DTLS HMAC compatibility and tamper rejection (3 tests)"

# The optional TURN path is temporary, local to this CI runner and
# relay-only on both peers. No public/provider TURN service is configured.
if [[ "${CI_USE_LOCAL_TURN:-0}" == "1" ]]; then
  runner_ip="$(ip -4 route get 1.1.1.1 | sed -n 's/.* src \([^ ]*\).*/\1/p' | head -n 1)"
  if ! python3 -c 'import ipaddress,sys; address=ipaddress.ip_address(sys.argv[1]); assert address.is_private and not address.is_loopback' "$runner_ip"; then
    echo "::error::Refusing to bind CI TURN outside a private runner address"
    exit 1
  fi
  export CI_TURN_USERNAME="staging-ci"
  export CI_TURN_CREDENTIAL="$(openssl rand -hex 24)"
  export CI_TURN_URL_BROWSER="turn:${runner_ip}:3478"
  export CI_TURN_URL_ANDROID="turn:10.0.2.2:3478"
  turn_log="$(mktemp)"
  turnserver -n --no-cli --no-tls --no-dtls --no-tcp-relay \
    --fingerprint --lt-cred-mech --realm="send-to-pc-ci.invalid" \
    --user="${CI_TURN_USERNAME}:${CI_TURN_CREDENTIAL}" \
    --listening-ip=127.0.0.1 --listening-ip="$runner_ip" \
    --relay-ip="$runner_ip" --listening-port=3478 \
    --min-port=49160 --max-port=49200 --user-quota=4 --total-quota=8 \
    --no-multicast-peers --log-file=stdout >"$turn_log" 2>&1 &
  turn_pid="$!"
  trap 'kill "$turn_pid" 2>/dev/null || true; wait "$turn_pid" 2>/dev/null || true; rm -f "$turn_log"' EXIT
  for attempt in $(seq 1 20); do
    if ! kill -0 "$turn_pid" 2>/dev/null; then
      echo "::error::CI TURN relay failed to start"
      sed -e "s/${CI_TURN_CREDENTIAL}/[REDACTED_SECRET]/g" \
          -e "s/${runner_ip}/[PRIVATE_RUNNER_ADDRESS]/g" "$turn_log" | tail -n 25
      exit 1
    fi
    if ss -lunH | grep -q ':3478'; then break; fi
    sleep 1
  done
  if ! ss -lunH | grep -q ':3478'; then
    echo "::error::CI TURN listener never became ready"
    exit 1
  fi
  echo "Ephemeral private CI TURN listener ready; no external relay deployed"
fi

node remote-browser-src/pairing-service/test/android-chromium-interop.playwright.mjs
