# Send to PC — PC-first QR rendezvous (pre-release)

**Implementation status:** browser QR page + short-lived relay API + encrypted
Android scanner client are committed. **No production deployment has been
verified.** Local HTTPS on the phone and physical transfer remain separate gates.

## Architecture

1. A PC browser opens `https://<your-controlled-host>/connect`.
2. WebCrypto generates a fresh P-256 ECDH key pair, and the service creates a
   192-bit random pairing ID and a browser-only 256-bit read secret.
3. The server generates a QR with service origin, ID and public key.
4. The Android app scans the PC QR and asks for explicit approval.
5. The phone generates an ephemeral P-256 key, derives an AES-256-GCM key via
   ECDH + HKDF-SHA256 (salt = ASCII pairing ID, info =
   `send-to-pc-pair-v1`), authenticates the ID as AES-GCM AAD, and uploads
   **only the encrypted local HTTPS URL and TLS certificate fingerprint**.
6. Only the PC browser holding the read secret can retrieve the envelope,
   at most once and within 120 seconds. It decrypts locally, validates a
   private IPv4 HTTPS session URL, and shows the URL and fingerprint for
   manual inspection. The browser does **not** silently skip TLS warnings.
7. Actual transfers still use the original phone-local HTTPS server and PIN.
   No file data or PIN is sent to the rendezvous service.

## Required infrastructure (not provided by this repo)

A single Node.js 20+ process behind a trusted HTTPS reverse proxy and a
stable public domain controlled by the developer. The service listens on
127.0.0.1:8080 by default; terminate TLS at the proxy and set
`X-Forwarded-Proto: https` based on the proxy connection, never trust
client-provided forwarding headers. Keep the upstream private. There is
**no shared persistent store**: use ONE instance only; sessions intentionally
disappear on restart. Do not autoscale this in-memory version.

In `pairing-service/`: `npm install --ignore-scripts`, then `npm test`,
then `npm start`. Set `NODE_ENV=production` for the HTTPS-proxied
service. A DNS name, TLS certificate, reverse-proxy config, monitoring and
rate limiting at the edge are prerequisites for Internet exposure.
Do not place this service into public production without independent
security review, abuse protection and test of expiration/replay.

## Android build gate

Set `PC_QR_PAIRING_ORIGIN=https://<your-controlled-host>` for builds intended
to use the online flow. When absent, the new scanner control is **hidden**
and the existing LAN URL+PIN flow still works offline. This build setting
does not declare any service as already deployed. Camera permission and the
new scanner library must be included in the eventual Play permission review.

## Not verified

- Service deployment on a public HTTPS origin: NOT VERIFIED.
- Node pairing-service tests on CI: PENDING.
- Android compilation / scanner on real device: NOT VERIFIED.
- Browser ↔ Android ciphertext interop: NOT VERIFIED.
- Browser private-network access and certificate trust: NOT VERIFIED.
- TLS failure diagnosed in 1.28.0: STILL OPEN (PR #38).
- User-data retention, Data Safety and secure abuse protection: REVIEW REQUIRED.
- Signed update APK: NOT BUILT.

This code is an **experimental guarded branch**, not a shipping feature.
