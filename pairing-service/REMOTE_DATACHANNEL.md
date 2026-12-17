# Remote DataChannel v1 — STAGING ONLY

**This is not yet a browser-to-Android, two-network or public-release feature.**

## Current implementation

- [Remote signaling PR #50](https://github.com/riccardopinato/Send-to-pc/pull/50):
  ephemeral 10-minute offer/answer/ICE rendezvous. Two distinct random
  bearer capabilities. Accessible only through an explicit staging flag
  on a non-production Node process.
- Browser RTCPeerConnection and an ordered reliable SCTP DataChannel
  `send-to-pc-file-v1`, no configured STUN/TURN providers.
- The transport is DTLS protected by WebRTC. This does **not** substitute
  for verifying the peer's identity against the approved QR session.
- File framing `v=1`:
  1. UTF-8 JSON text `{v:1,type:"begin",id,name,size,sha256,mime}`.
  2. Ordered binary ArrayBuffer frames, each 1–16384 bytes.
  3. UTF-8 JSON text `{v:1,type:"end",id}`.
  4. Receiver verifies exact byte count and SHA-256, then sends
     `{v:1,type:"ack",id,size,sha256}`; on mismatch sends `error`.
- Backpressure: pause sending when `bufferedAmount` exceeds 256 KiB and
  resume at 64 KiB; ACK timeout and flow-control timeout both 20 seconds.
- Staging limits: one in-flight file per direction, 16 MiB per file,
  2048-character control frame. Received payload stays in memory and is
  never written to disk or auto-downloaded by the demonstration.
- Sanitized file names; no arbitrary paths, persistent file deletion, or
  external analytics. No file payload passes through the signaling service.

## Automated evidence

- Node simulated-channel tests: binary chunks, positive ACK, SHA-256,
  oversized request and tampering rejection.
- Chromium headless **real browser-browser** RTCPeerConnection:
  [GitHub Actions run 47348503535](https://github.com/riccardopinato/Send-to-pc/actions/runs/47348503535)
  confirms a **98,343-byte** file transferred over SCTP in seven chunks,
  with exact payload and SHA-256 equality.
- Exact source of original Chromium test: `3467ad2d6a22426ebbd474135b625e4b4ee11c0f`.
- Android native adapter is an independent **DEBUG-only** development PR #52,
  with its own emulator compilation and DataChannel runtime gate.
  Passing browser-browser and Android-Android separately is **not proof**
  of interoperability across operating systems.

## Production gates not yet met

1. Bind remote WebRTC SDP/DTLS fingerprint to QR-approved, cryptographically
   authenticated browser and Android peer; revoke/rotate capabilities.
2. Actual browser ↔ native Android WebRTC DataChannel interop with exact
   byte and hash verification, including both directions.
3. Deploy or securely configure signaling HTTPS only after approval;
   STUN/TURN, NAT traversal and server bandwidth cannot be assumed free.
4. Implement streaming-to-disk with resumability and safe file lifecycle.
   In-memory 16-MiB staging is not the final product design.
5. Native UI, permissions, background behavior, metered-network opt-in,
   privacy/ICE-address disclosure and two-real-network physical QA.
6. Re-run security, APK size, browser compatibility, anti-replay, protocol
   fuzzing and signed release checks before any release.

For the existing local LAN functionality, keep the 1.28.3 physical
acceptance gate open and the HTTP reliability fix in the consolidated QA PR.
