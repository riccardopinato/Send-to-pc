# Internet / WAN pilot — WebRTC with QR-bound DTLS (DEBUG ONLY)

**Status:** source implementation; **not deployed, not release-certified**.
This pilot reuses the already tested Android ↔ Chromium WebRTC v1/v2
DataChannels from the remote lab. It is an alternative to the existing
phone-hosted HTTPS LAN transfer. The Windows Companion static QR and its
LAN discovery do **not** by themselves provide an Internet relay.

## Required infrastructure (not created by this repository)

1. A stable, trusted **HTTPS public origin**, e.g. `https://files.example.org`,
   terminating TLS at an operator-controlled reverse proxy.
2. **One** persistent Node 20+ process running `pairing-service/server.mjs`,
   listening on **127.0.0.1:8080** behind the proxy. This implementation keeps
   10-minute signaling sessions in memory and MUST NOT be auto-scaled.
3. An operator-controlled **Coturn** server reachable from PC and mobile data,
   ideally supporting TLS/TCP for corporate network restrictions as well as UDP.
4. An operator-controlled **shared secret** configured identically in Coturn
   (`use-auth-secret` and `static-auth-secret`) and Node. Never expose it
   to browsers, Android builds, QR codes, GitHub logs or a public repository.

No paid services, DNS names, TURN credentials or cloud resources have been
provisioned in this project. A corporate firewall may block TURN, and hosting a
relay may involve bandwidth/transfer costs.

## Service configuration (example placeholders only)

The Node process must be isolated behind a trusted proxy. Use runtime secrets,
**not** a committed .env file:

```bash
export NODE_ENV=production
export ENABLE_REMOTE_WAN_PILOT=1
export REMOTE_PUBLIC_ORIGIN=https://files.example.org
export REMOTE_TURN_URLS='turn:turn.example.org:3478?transport=udp,turns:turn.example.org:5349?transport=tcp'
export REMOTE_TURN_SHARED_SECRET='<secret of at least 32 UTF-8 bytes>'
export PORT=8080
cd pairing-service
npm install --ignore-scripts --no-audit --no-fund
node server.mjs
```

The proxy MUST:
- Terminate valid public HTTPS and preserve the original requested `Host`.
- **Overwrite**, rather than trust client-submitted, `X-Forwarded-Proto`
  with `https` only for authenticated TLS requests.
- Reach Node over loopback ONLY; never expose Node port 8080 to the Internet.
- Implement IP/request quotas, request-size limits, monitoring, abuse detection
  and strict permissions. This prototype's in-memory limits are not enough
  for a general public service.

The server refuses WAN routes unless the **explicit** launch flag and HTTPS
origin and TURN configuration are present. The old staging switch alone does
not enable these endpoints in `NODE_ENV=production`.

### TURN credentials

`GET /api/remote/:session/ice` requires the existing 256-bit bearer
capability of the relevant browser/phone role. It issues separate short-lived
TURN REST credentials per role, limited to 20 minutes, signed by Node with the
Coturn secret. The shared secret stays on the server. Both clients use
`iceTransportPolicy=relay` in WAN mode. The signaling service exchanges
SDP/ICE only, **not file bytes**.

## How to build and test Android

This is available **only in debug**: the remote scanner Activity already
resides in `app/src/debug` and the standard release remains unaffected.

Build with an explicit HTTPS authority matching the PC's origin:

```bash
REMOTE_WAN_ORIGIN=https://files.example.org ./gradlew :app:assembleDebug
```

On Windows, open `https://files.example.org/remote-connect` in a recent
Chromium/Edge browser. Press **Crea QR temporaneo**, then in the Android debug
app open Settings → Remote Lab, scan the QR with the camera and approve.

The QR cryptographically binds both SDP/DTLS fingerprints to the one-time
pairing secret. Each side downloads separate TURN credentials over HTTPS
using its session capability. Once the DataChannel is authenticated, the
existing browser/Android v1/v2 send/receive workflow is available in the
pilot. Expired/revoked QR sessions cannot be used to create new sessions.

**No physical cross-network test has yet been performed.** A passing CI build
tests the source and local emulated interoperability, not real PC↔mobile-data
NAT traversal or enterprise firewall acceptance.

## Acceptance gates before public launch

- Managed HTTPS domain/proxy and TURN with short-lived credentials/quotas.
- Physical Windows PC on a separate network from Android LTE/5G; optical QR
  scan, bidirectional files, exact SHA-256, >16 MiB streaming, interruption,
  reconnection with a NEW QR, revocation and expiry.
- Corporate firewall/HTTPS proxy and TLS/TCP 443 fallback where approved.
- Explicit user controls for metered usage and data transfer charges.
- Threat model for signaling origin, rate limits, credential exhaustion,
  logged metadata, TURN relay abuse and secure credential rotation.
- CI exact-head Android ↔ Chromium relay tests plus user-device validation.
- Production UI, settings, documented privacy handling, signed release,
  and integration of the upstream draft PR chain.

Do not enter company-confidential files into this experimental pilot or attempt
to bypass the workplace's network/security policies.
