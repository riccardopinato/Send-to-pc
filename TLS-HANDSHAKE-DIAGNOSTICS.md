# TLS handshake diagnostics — Send to PC 1.28.0 field failure

## Observed evidence (Windows PC, phone at 10.0.0.26)

- `Test-NetConnection 10.0.0.26 -Port 8734`: `TcpTestSucceeded: True`.
- `curl.exe -vk https://10.0.0.26:8734/`: Schannel `failed to receive handshake`, curl (35).
- `curl.exe -vk --tlsv1.2 --tls-max 1.2 https://10.0.0.26:8734/`: same failure.

This establishes TCP reachability and a failed HTTPS handshake; it **does not**
identify whether the server key, certificate, cipher negotiation or an intermediate
network device caused the failure. No plaintext HTTP fallback is acceptable.

## Code change

- The accepted `SSLSocket` now calls `startHandshake()` explicitly before any HTTP I/O.
- Handshake failure is logged with the actual exception and returns without trying
  to write an HTTP error across a failed TLS session.
- Post-handshake SSL and request exceptions are logged separately.
- An on-device instrumentation test performs TLS 1.2 using the actual
  AndroidKeyStore identity, then verifies the peer certificate SHA-256.

## How to identify the actual root cause on the affected phone

1. Install an artifact containing this branch **only after normal build/signature gates**.
   Preserve existing application data; don't uninstall a production installation just
   to try the diagnostic build.
2. Keep the phone's local session active and the PC on the same LAN.
3. On the host with Android platform tools: `adb logcat -c`.
4. Reproduce in Chrome or: `curl.exe -vk https://10.0.0.26:8734/`.
5. Collect: `adb logcat -d -s SendToPcTLS:E AndroidRuntime:E`.
6. Inspect the nested SSL/Keystore exception. Avoid sharing session URLs,
   session tokens, PINs or unrelated personal log content.
7. Run `connectedDebugAndroidTest` on an Android device/emulator to test the
   TLS 1.2 handshake and certificate identity (not run by normal JVM CI).

An HTTP 404 from the root path is a **valid indication that TLS works**. The
session page is `/s/<token>`, and requires separate authentication.

## Release gate

- Existing Windows Schannel reproduction: FAIL.
- Android TLS instrumentation test: ADDED, NOT EXECUTED ON DEVICE.
- Browser session/PIN/transfer: NOT VERIFIED.
- Signed update APK and in-place upgrade: NOT BUILT/NOT VERIFIED.

Do not claim this patch fixes the handshake until the Android exception is
identified and a physical browser session is demonstrated.
