# Send to PC — Smart Connection Engine v1

Factory baseline: `riccardopinato/App-Factory-Core@814302aedbe1c2de8b7890b7a901ecb7211ef47e`.
Master: v27 selected by `CURRENT.yaml`. Transfer Golden: resumable-local-transfer **DRAFT** (not physically certified).
Source implementation: `SmartConnectionEngine.kt` and `SmartConnectivityInspector.kt`.

## Product invariants

- Existing LAN HTTPS + Quick Connect, file-transfer API, identity and user data remain unchanged.
- No mandatory PC installation. No account or cloud is silently enabled.
- New radio detection is passive (capability reading only), requiring no Bluetooth/Wi-Fi Direct permissions or scanning.
- A local IP is **not proof** of PC reachability. An Internet connection is **not proof** of remote transfer.
- No migration, Keystore alias rotation, signing/versionCode change, monetization change or production release in this phase.
- No user-visible control may advertise working Wi-Fi Direct, Bluetooth transfer, remote WebRTC or multipath until the corresponding secure adapter and runtime tests exist.

## Phase 1 — implemented in this branch

1. Read-only Android inventory of local LAN IPv4, validated default Internet, meteredness and default VPN.
2. Hardware feature flags for Wi-Fi Direct and Bluetooth LE.
3. User-facing Settings card with truthful readiness in EN/IT/ES/FR/DE/PT and manual refresh.
4. Transport policy distinguishing session-ready LAN from hardware-only, unsupported or setup-required alternatives.
5. Fail-closed path selection *for future adapters*: `live`, `authenticated`, `encrypted`, exact session and peer identity, network ID and explicit metered opt-in.
6. Multipath selection only if the user opts in and two verified paths use different underlying networks and transports. This is **pure planning code**; it does not transmit a byte or modify the existing chunk protocol.
7. Deterministic unit tests and exact-head CI for source, app test compilation, lint and internal build.

Current functional data path: **LAN HTTPS only**, unchanged.
The new readiness UI is informational, not the live connection establishment UI.

## Phase 2 — neighboring devices

### Wi-Fi Direct
- Android can discover/connect through `WifiP2pManager`, but Android hardware support does not prove that the *Windows PC* exposes a compatible peer/adapter.
- Request `NEARBY_WIFI_DEVICES` (target >= 33) only in the feature branch when a real connection UX exists. Older Android variants require version-appropriate permissions.
- Prefer OS-managed association and explicit user selection. Do not autoconnect or advertise a transfer link solely on discovery.
- Reuse the current TLS/fingerprint/peer identity and verify IP/port binding on the actual Wi-Fi Direct interface.
- Physical Windows compatibility gate mandatory.

### Bluetooth LE
- Use only for ephemeral, privacy-preserving discovery/association; **never bulk-file payload** in this design.
- An optional Windows companion is likely needed for consistent BLE discovery. Browser Web Bluetooth is limited availability and requires a secure context/user action.
- Add Android 12+ `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT` only with actual BLE features and disclosure; no silent background scan. Bluetooth feature flag alone does not grant permission.
- No identifiable filenames, PINs, session tokens or public IP exposed in advertisement.

## Phase 3 — different networks / Internet

- WebRTC DataChannel for browser-compatible remote transfers, DTLS protected.
- A secure pairing/signaling provider must exist for candidate ICE exchange; STUN may facilitate direct P2P, TURN relay may be required.
- Signaling service, deployment, privacy/storage policy, abuse limits, TURN credentials, bandwidth costs and operational owner require explicit separate approval before external activation.
- No assumption that the receiver can open a direct TCP port across different NATs.
- Never store plaintext file payload on signaling infrastructure.
- Remote route must be authenticated to the same trusted PC/session, not simply discovered on the Internet.
- Phone transfer service must support the remote adapter and browser pairing without downgrading LAN TLS.

## Phase 4 — continuity and multipath

- Use the Golden's authoritative received offset and final SHA-256 integrity as source of truth.
- Current resumable upload uses **sequential authoritative offsets**; it cannot safely receive two out-of-order network chunks without a new staging protocol and bitmap/commit strategy.
- First add *failover and resume*, then optional parallel multi-route writing with per-chunk IDs/hashes and deterministic reassembly.
- Require explicit metered-network and multipath opt-in, clear byte-cost reporting, concurrency caps and resource bounds.
- Never claim Wi-Fi+5G bandwidth is additive; same physical network must not count twice.
- Zero-risk fallback: single LAN path remains available when new adapters are missing or fail.

## Validation gates

| Feature | Unit | Android emulator | Physical phone/PC | External infrastructure |
|---|---|---|---|---|
| Phase 1 inventory/planner | required | app compile | status/compatibility pending | none |
| Existing LAN TLS | existing 36/36 API matrix | verified | still pending | none |
| Wi-Fi Direct | policy + adapter tests | subset | mandatory Windows/device | none |
| BLE discovery | permissions + behavior | subset | mandatory device and PC | optional PC agent |
| WebRTC remote | signaling + channel | required | mandatory 2-network test | explicit provider approval |
| Failover/multipath | offset/hash/integrity | required | mandatory interruption tests | TURN if selected |

### References
- Android: https://developer.android.com/develop/connectivity/wifi/wifip2p
- Android Bluetooth permissions: https://developer.android.com/develop/connectivity/bluetooth/bt-permissions
- Android capabilities: https://developer.android.com/reference/android/net/NetworkCapabilities
- MDN WebRTC signaling: https://developer.mozilla.org/en-US/docs/Web/API/WebRTC_API/Signaling_and_video_calling
- MDN Web Bluetooth: https://developer.mozilla.org/en-US/docs/Web/API/Web_Bluetooth_API

No third-party source code has been copied. These are architectural and platform references.
