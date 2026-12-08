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

The static QR contains no credential and must never authorize file transfer by itself. A future Android client must discover the Windows service on the local network, generate a fresh random challenge, verify the signature against the public key from the scanned QR, and require explicit user consent before establishing an authenticated transfer channel. LAN discovery and Android challenge verification exist as experimental code and still need physical end-to-end testing. Pairing persistence, Windows service installation/autostart, and actual companion-driven file transfer are **not implemented**. This responder uses plaintext HTTP only to return a publicly verifiable signature, never for confidential file payloads. Future file transfer requires a separate authenticated encrypted channel.

A Windows GitHub Actions smoke workflow exercises QR generation, DPAPI, the HTTP responder, ECDSA verification and tampered-response rejection. This does not substitute for testing on the user's actual Windows PC and phone. Android CI does not execute the PowerShell scripts. This is a development foundation, **not** a production-ready background companion.


## Continuous integration (December 2026)

- `windows-companion/Test-Companion.ps1` runs on a Windows GitHub Actions runner in `.github/workflows/windows-companion-smoke.yml`. It uses a disposable test identity and does not modify existing users' keys.
- TCP 8735 exposes challenge verification **only**; UDP 8736 is an unauthenticated discovery hint that Android verifies with the signed challenge.
- The prototype listens while the user runs the foreground PowerShell process. It is not a Windows service or an auto-start companion.
- Browser QR login now requires explicit Android approval and a browser-bound temporary cookie.
- There is **no** file-transfer authorization granted by the permanent QR alone. Release integration must implement the authenticated encrypted session and revocation tests first.


## Trusted HTTPS browser handoff (experimental)

The companion can now accept a user-triggered LAN browser-open request **only from the same phone IP**. It does not expose a transfer endpoint or accept arbitrary URLs. The Windows user must approve a visible confirmation prompt, after which the default browser opens `https://<phoneIP>:<phonePort>/connect`. This preserves the existing Android HTTPS transfer protocol.

First-time trust is still done by opening the phone's displayed session URL, entering the PIN and choosing **Remember this PC** in that same browser. After that, the stable `/connect` route can reuse the browser's revocable trusted cookie. This is **not zero-touch first-time pairing**; the HTTP 202 status reports only that Windows approval was requested.

The Windows companion optionally runs at login under the current user:

- `pwsh -File ./windows-companion/Set-CompanionStartup.ps1` — register per-user startup
- `pwsh -File ./windows-companion/Set-CompanionStartup.ps1 -StartNow` — register and start now
- `pwsh -File ./windows-companion/Set-CompanionStartup.ps1 -Disable` — remove startup registration

No admin privileges or system-wide service installation are requested. Existing running processes are not terminated by disabling startup. No private identity keys or file data are passed to the HTTP browser-open request.

### Validation limits

The Windows CI exercises the signed identity and validates the browser-open endpoint in **test mode**, without showing interactive consent or opening a real browser. Android QA builds do not prove a real phone-to-Windows connection; manual acceptance must confirm browser cookies, certificate trust, Windows approval and transfers.
