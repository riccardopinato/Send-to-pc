# Send to PC remote WebRTC — laboratory acceptance and release gates

**Status: STAGING / DEBUG ONLY. Do not equate any emulator PASS with physical WAN readiness.**
App Factory baseline: `814302aedbe1c2de8b7890b7a901ecb7211ef47e`.
Integration PR: [#58](https://github.com/riccardopinato/Send-to-pc/pull/58), base `main`.

## What is actually implemented (December 2026)

- PR #41 LAN PC-first QR workflow: PC browser generates a QR; Android
  QR scanner confirms and sends only the encrypted local HTTPS URL plus
  certificate fingerprint. This QR protocol is **distinct** from remote WebRTC.
- Browser remote QR generated **locally by the client**, never by posting
  the QR HMAC key to Node for image generation.
- Remote session id and separate ephemeral browser/phone signaling capabilities;
  an independent 256-bit QR key signs WebRTC offer/answer via HMAC-SHA256,
  binding exact SDP, DTLS SHA-256 fingerprint, session id, role and original offer.
- Android `RemoteStagingActivity` and WebRTC native peer are under `src/debug`;
  `src/main` never creates a WebRTC data channel. A runtime test must also
  prove `libjingle_peerconnection_so` is absent from the slim and release APK.
- DataChannel v1: reliable ordered binary with SHA-256 + ACK, **16 MiB** cap.
- DataChannel v2: separate opt-in browser protocol with incremental SHA-256,
  bounded chunks/backpressure, checkpoint ACKs and OPFS journal; Android debug
  native receiver uses private disk journal, versioned manifest, authoritative
  offset and final hash. A separate Android SAF sender streams source bytes
  without whole-file allocations, and the browser UI preserves a nonsecret
  transfer ID only when the user reselects an identical name/size/MIME/SHA256
  after new QR approval. CI verifies bidirectional v2 below 1 MiB; **physical
  >1-GiB uploads and real-network recovery remain NOT CERTIFIED**.

## Start the isolated local lab (only on a trusted workstation)

From the repository root:

```bash
cd pairing-service
npm install --ignore-scripts --no-audit --no-fund
PORT=18734 ENABLE_LOCAL_REMOTE_LAB=1 NODE_ENV=development node server.mjs
```

Open `http://127.0.0.1:18734/remote-connect` in Chromium.
For an Android debug device connected through USB:

```bash
adb reverse tcp:18734 tcp:18734
```

Open the app **debug** > Settings > Remote Lab and scan the browser QR.
The service is intentionally bound to loopback, and the Android app refuses
a QR advertising any other origin. This demonstrates optical QR validation
and a guarded local test configuration, **not Internet NAT traversal**.
A DataChannel may still require an approved ICE/TURN relay depending on
the actual Android ↔ PC topology.

The CLI flag is ignored in `NODE_ENV=production`; it never deploys a service.
Production must not use a public HTTP signaling endpoint.

## CI acceptance (source SHA specific)

| Gate | Expected proof | Boundaries |
| --- | --- | --- |
| Node | negative SDP/QR identity, replay, file protocol v1/v2 tests | simulated channel, not physical network |
| Chromium | v1 real browser↔browser, actual QR bitmap, no QR key POST, revocation, production 404 | browser on same host |
| Chromium v2 | RTCDataChannel↔RTCDataChannel, OPFS persisted offset, exact bytes and SHA-256 | same local runner, no real crash |
| Android build | debug and AndroidTest compile; slim/release no native libjingle | not signed Play candidate |
| Android instrumentation | QR/HMAC cross-language and v2 journal restart/tamper | emulator not real phone |
| Android ↔ Chromium | HMAC QR-bound real native/Chromium DTLS with TURN relay-only local, bidirectional v1 and v2, byte/hash/final ACK | emulated Android and private TURN on one GitHub runner |

A run whose SHA predates the last source change is historical evidence only.
Final integration verdict is **NOT VERIFIED** until exact-head workflow PASS.

## Physical readiness: issue #56 (NOT TESTED)

1. Use a real signed debug/internal artifact with SHA-256 recorded and known
   update path; separate physical Android model/API, Windows browser version.
2. Actual camera scan; verify expiry, session revocation, changed fingerprint,
   wrong origin, replay, wrong peer, changed offer and MITM rejection.
3. Two independent public networks: PC on fixed broadband, phone on LTE/5G.
4. Configure *approved* HTTPS signaling, short-lived authenticated TURN
   credentials, quotas, bandwidth cap, relay teardown, anti-abuse limits and
   clear operator billing. These resources are **not deployed by this PR**.
5. Check ICE candidate type and NAT traversal, timeouts and reconnect.
   Sanitize logs (SDP, ICE, client IP, secrets, file paths).
6. Test Android background / screen-off / battery / permission UX.
7. Test Firefox, Chrome and Edge separately; confirm HTTPS certificate trust.
8. Record exact device, source SHA, CI run, APK SHA-256, network diagram,
   final SHA-256/ACK and physical witness, including failures.

## Resumable large-file acceptance: issue #57 (NOT CERTIFIED)

- Synthetic checks at the 16-MiB boundary, 100 MiB, 1 GiB and near 32-bit
  offsets without allocating giant arrays during unit tests.
- Real 100 MiB and >1 GiB transfers each direction with stable memory,
  disk headroom, throughput, app foreground/background and thermal evidence.
- Recover from loss of network and app process restart; re-authorize the
  connection with a **new QR** while persisting only a bounded partial journal.
- Verify offset mismatch, manifest replay, hash collision/mismatch, partial
  cleanup, duplicate files, cancellation and full-disk behavior.
- Do not expose a partial as completed or ACK a file that failed to persist.

## Release boundary

No automatic merge, store publish, signed APK delivery, public TURN service,
or production-network compatibility claim is authorized by a laboratory CI
run. CI PASS, physical PASS and Play readiness are separate states.

## Remote debug QA artifacts (not a release)

The Android–Chromium CI now uploads a debug-only QR Lab APK **only when its
cross-platform test succeeds**. Its SHA-256 is recorded in the provenance
artifact. GitHub Actions artifacts expire, and the debug signing key is not
the persistent Play Store signing identity; do not install as an in-place
update over a signed production APK. Use the same exact build commit for
PC browser source, Android APK and run evidence.

After importing the lane PRs, inspect **all four** jobs on the final PR #58
head: PC QR, browser, Android checks, Android–Chromium. Only exact-head PASS
is authoritative. Do not auto-merge or claim production-grade WAN support.
