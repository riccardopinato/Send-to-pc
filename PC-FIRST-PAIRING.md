# PC-first pairing — approved UX and implementation contract

Status: **FOUNDATION IMPLEMENTED / ONLINE RENDEZVOUS NOT DEPLOYED / NOT RELEASE READY**.

## Decision

The previous Android-generated QR is not useful for the primary scenario:
the PC user has a keyboard and browser, while the phone has a camera. The
approved destination is **PC displays QR → phone scans QR → browser connects**,
with **offline LAN address** always available as a fallback.

## Shipping behavior implemented in this branch

- Android session screen shows the complete, selectable HTTPS LAN URL clearly.
- User gets instructions to enter it in a PC browser, translated in EN/IT/ES/FR/DE/PT.
- Existing PIN, certificate fingerprint, transfer endpoints and LAN-only transport
  remain unchanged.
- The misleading Android-generated QR was removed from the active session UI.
- No fake “scan QR” action: reverse pairing is not enabled until the real
  rendezvous service and camera scanning are available and verified.

## Next implementation: zero-install PC QR

The browser opens a stable public HTTPS /connect page, which creates a random,
single-use high-entropy pairing identifier, a short expiration, and a fresh
ephemeral encryption key pair. The browser displays a QR containing the pairing
identifier, browser public key, and signed origin metadata. The Android app scans
it and, only after explicit user approval, sends the phone's local HTTPS session
URL encrypted to the browser's ephemeral public key via a rendezvous service.
The browser decrypts it, presents the local phone address and certificate trust
instructions, and navigates to the phone's HTTPS page. PIN authentication still
occurs on the phone's local server. **File payloads never transit rendezvous.**

Security and privacy conditions:

1. HTTPS-only rendezvous; no accounts and no public transfer endpoint.
2. Random >=128-bit pairing id, one-time consumption, short <=120-second TTL.
3. Ephemeral P-256 ECDH + HKDF + AES-GCM with authenticated pairing context,
   or an audited equivalent end-to-end envelope; private keys never leave devices.
4. Only encrypted session URL envelopes pass through the rendezvous service;
   no session PIN, file content, names or metadata.
5. Explicit confirmation on Android showing the pairing origin and session action.
6. Rate limiting, expiration, deletion, replay rejection and strict CORS/origin.
7. Display the exact existing Android certificate fingerprint; **never** suppress
   browser TLS errors, automatically trust unknown certificates, switch to HTTP,
   or silently bypass a certificate warning.
8. Browser local-network restrictions (including browser private-network
   access policies) must be physically tested on Chrome/Edge/Firefox.
9. If Internet or rendezvous fails, the offline LAN URL+PIN flow works unchanged.
10. No “connected” claim until the browser has actually reached the Android TLS
    server and passed local authentication.

### Dependencies and deployment blockers

A public domain, HTTPS hosting and a real, persistent rendezvous backend are
required. A static landing page alone cannot locate a phone's private LAN
address or receive an incoming connection from a browser. These resources
are not assumed to be configured; do not hardcode a domain as though live.
Phone camera scan integration and backend security tests must be completed
before an online QR switch appears in the shipping UI.

### Critical release dependency: TLS

The 1.28.0 real-world incident has **TCP PASS and Schannel TLS FAIL**, even when
TLS 1.2 is forced. The diagnostic work is in PR #38. The proposed QR flow
**cannot** bypass or fix this local TLS failure; physical Chrome/Edge and
on-device logcat evidence are mandatory. Do not merge an online pairing mode
as functional before the TLS failure is addressed.

## Acceptance matrix

- Offline PC browser URL + PIN, Android→PC file: NOT VERIFIED on device.
- Offline PC browser URL + PIN, PC→Android file: NOT VERIFIED on device.
- Online PC-generated QR + Android scanner + one-time pairing: NOT IMPLEMENTED.
- Online pairing, encrypted rendezvous and TTL/replay: NOT IMPLEMENTED.
- TLS handshake on affected 1.28.0 device: FAIL (user-provided evidence).
- In-place signed APK upgrade: NOT VERIFIED.

The offline UX change may be merged only after normal code-quality CI.
The future online mode is a separate feature gate and requires deployed
infrastructure, end-to-end verification and data-safety review.
