# Windows Companion — implementation status

## Implemented (experimental)

- `Initialize-SendToPC.ps1` (PowerShell 7): creates a reusable ECDSA P-256 identity. Its private key is encrypted with Windows DPAPI for the current user, stored under `%LOCALAPPDATA%\SendToPC\Companion\identity.json`. Generates `Send to PC - QR permanente.html` on the desktop with only the **public** identity and a vendored, offline QR renderer.
- `Start-SendToPC.ps1`: manually starts a TCP listener on port 8735, accepting only `POST /v1/challenge` with a fresh base64url nonce (32–128 chars). Returns a domain-separated ECDSA/SHA-256 DER signature. No upload/download/file/command endpoints.
- Android scanner recognizes the static public-identity QR but deliberately **does not** treat it as an authorization token.

## Run locally (developer preview only)

1. Install PowerShell 7 on Windows 10/11.
2. Check out the repository (the bootstrap script needs `pairing-service/public/vendor/qrcode.js`).
3. From PowerShell 7, run `./windows-companion/Initialize-SendToPC.ps1` and open the generated desktop HTML locally. The HTML embeds the QR generator, so it does not depend on an external QR service.
4. Optionally run `./windows-companion/Start-SendToPC.ps1`. The process is foreground-only and stops with Ctrl+C. Windows Firewall may block LAN access; **do not** open this port on the public internet.

## Security / remaining work

The static QR contains no credential and must never authorize file transfer by itself. A future Android client must discover the Windows service on the local network, generate a fresh random challenge, verify the signature against the public key from the scanned QR, and require explicit user consent before establishing an authenticated transfer channel. LAN discovery, Android challenge verification, pairing persistence, Windows service installation/autostart, and actual file transfer are **not implemented**. This responder uses plaintext HTTP only to return a publicly verifiable signature, never for confidential file payloads. Future file transfer requires a separate authenticated encrypted channel.

The Windows scripts have not yet been executed on a Windows machine; Android CI does not test PowerShell. This is a development foundation, **not** a production-ready background companion.
