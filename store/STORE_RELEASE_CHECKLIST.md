# Store release checklist — Send to PC

**Source proposal reconciliation:** 2026-12-30 (historical evidence below retained). **STORE READY: BLOCKED.** Release Kit v1 remains declaration-only.

| Identity | Source evidence |
| --- | --- |
| Canonical repo | `riccardopinato/Send-to-pc` |
| Source proposal base (current reviewed main) | `b43000275ac503ad14acecfb3119c5399b9f3629` |
| Android package | `com.riccardopinato.inviaalpc` |
| Proposed source reservation, not signed/frozen | `versionName=1.28.5`, `versionCode=49`, `targetSdk=36`; conditional on confirmed maximum distributed/reserved code |
| Source manifest | `release-kit/manifest.json`: 12 NOT_VERIFIED, 2 NOT_APPLICABLE |
| Latest signed QA branch | `qa-signed/1284-consolidated-no-physical`: **v1.28.4 / code 48**, source `43adf38b087d847235210f1dadbeb86dbb056d88`, Android release run `47346848904` SUCCESS; QA/test ads only, no physical proof |
| Current Store candidate | **NOT SELECTED**: proposed source 1.28.5 is not a signed/admitted release, and historical signed QA 1.28.4 is not Play-ready |

## Historical release evidence — do not transfer the verdict to current source

- v1.27.0 / code 33: production-signed RC, run `38247324555`; **real-device startup crash reported**, so this release is excluded.
- v1.27.1 / code 34: signed replacement RC, run `38254139820`, but physical/device and Store checks remained open.
- v1.27.3 / code 36: reviewed main source baseline `b43000275ac503ad14acecfb3119c5399b9f3629`, before proposed reservation; not latest signed version across branches.
- v1.28.2 / code 46: signed QA source `88196d7f504b4a41d9a617fd7f9a59dd43075b15`, successful release run `47225012390`.
- v1.28.3 / code 47: signed QA source `78eb2869cddb7090ac1deb8ac20306d4d95a7310`, successful release run `47229260004`.
- **v1.28.4 / code 48:** latest signed QA branch `qa-signed/1284-consolidated-no-physical` source `43adf38b087d847235210f1dadbeb86dbb056d88`, successful [Android release run 47346848904](https://github.com/riccardopinato/Send-to-pc/actions/runs/47346848904). The branch is deliberately **QA**, with `store_candidate=false`, not a Play-signed production candidate; its physical status is NOT VERIFIED. Do not misrepresent 1.27.3 as the latest developed build, or 1.28.4 as merged to main.
- None of these exact SHA identities automatically authorizes a Store release. Select and build a **new immutable candidate** only after reconciling approved feature branches and the final main source.
- Production AdMob IDs and persistent signing have historical evidence in `RELEASE.md`; their presence in the **new** candidate must be proved again. Internal/slim APKs with debug signing/test ads are not Play candidates.

## P0 — source freeze and build identity

- [ ] Reconcile the numerous open feature, browser-companion, transfer/security and R8 PRs; decide exactly which features are admitted into the candidate. Unmerged PR behavior must not be advertised as shipped.
- [ ] Confirm the actual maximum distributed/reserved code and Console state before finalizing the proposed 1.28.5 / code 49 reservation (known signed QA floor 48); record final `main` commit SHA, package ID, `versionName`, `versionCode`, release build variant and manifest-merger/permission report.
- [ ] Run exact-head unit, lint, dependency/security and relevant Android runtime tests; classify unrun device tests NOT_VERIFIED.
- [ ] Use a separately authorized qualified **private** signing/artifact delivery path with the existing `store_candidate=true` contract after release authorization and configuration; record exact run/source evidence. The current public-repository `Android release` workflow publishes APK/AAB artifacts and must not be triggered (including its push branch prefixes) for private Internal delivery. This is not a waiver of signing or production AdMob checks.
- [ ] Verify actual APK and AAB SHA-256, permanent upload certificate fingerprint, `store_candidate=true`, `admob_production_configured=true`; no demo ad IDs or debug signing.
- [ ] Freeze **one** signed artifact identity for physical QA, Internal Testing and potential distribution. Rebuild invalidates physical evidence unless exact bytes/provenance are proved.

## P0 — trust, security and physical acceptance on exact bytes

- [ ] Verify first-launch on device (historical v1.27.0 startup regression), upgrade in place from the prior stable-signed candidate, cold start and process restart.
- [ ] On real Android phones and target PC browsers, verify bidirectional file, photo, text and link transfers on the same local network; test large batches, interrupted resume, cancel, storage cleanup and error recovery.
- [ ] Verify TLS 1.2/1.3, expected phone/browser certificate fingerprint, self-signed warning instructions, Secure cookies and packet capture showing no cleartext transfer payload.
- [ ] Test background/screen-off, wake lock, dataSync foreground service, notification permission and Android OEM behavior; reconcile `app/src/main/AndroidManifest.xml` with the final merged manifest.
- [ ] Record every physical scenario with device model, Android version, browser/version, observed outcome, exact APK SHA-256 and evidence links. No emulator PASS substitutes for physical PASS.

## P0 — privacy, ads and external Store gates

- [ ] Publish and independently verify a reachable public HTTPS privacy URL; `docs/privacy.html` in Git is **not** evidence of deployment. Keep `release-kit/manifest.json.links.privacy_policy=null` until verified.
- [ ] Audit runtime data flows and SDK versions (current Gradle source includes GMA Next-Gen `ads-mobile-sdk:1.5.0` and UMP `4.0.0`); reconcile `store/DATA_SAFETY.md` and final Play Console Data Safety on the exact artifact.
- [ ] Confirm in-app privacy policy access and support contact. UMP privacy options alone are not necessarily an app Privacy Policy entry point.
- [ ] Validate UMP consent/update/withdrawal, banner and interstitial placement/frequency, no-fill/offline/error, and proper age/audience treatment on actual devices; live ad IDs require controlled QA.
- [ ] Publish actual `/app-ads.txt` on the correct verified developer site using **your** AdMob publisher line; verify its status in AdMob, not from placeholder `store/app-ads.txt.example`.
- [ ] Verify AdMob readiness/eligibility and the developer/Play account-side configuration. Do not equate configured production IDs with approved ad serving.
- [ ] Complete Play app content, ads, content rating, intended audience, foreground-service disclosures and reviewer access instructions. No account is required; reviewer needs a real Android phone plus a PC/browser on the same LAN.
- [ ] Finalize/store-validate icon (512×512), feature graphic (1024×500), screenshots from the tested UI, localized listing (EN/IT/ES/FR/DE/PT) and accurate support address/site.
- [ ] Install/test the exact signed candidate through Play Internal Testing; reconcile Play-distributed signature and availability. Production rollout remains a separate explicit decision.

## Release Kit v1 / AppLab authority

The repository already has `release-kit/manifest.json`, validated structurally through `.github/workflows/android-build.yml` using a pinned Factory Core checker. Do **not** add a second manifest. The 14 declaration gates are not trusted evidence; the AppLab Store Readiness view is advisory and must retain NOT_VERIFIED until proof exists. `--require-ready` is a completeness preflight, not certification.

**GO/NO-GO:** NO-GO until each applicable Store, security, physical and account-side gate has source/artifact-bound evidence. Update this checklist **per new release SHA**; do not copy old checked boxes into a newer candidate.

## Quick Launch differential checkpoint — 2026-12-15

Source baseline `4c7a6dddf1f541b849174932f3310e4dc83b6269`: Android checks and AdMob production preflight PASS on main; no physical acceptance inherited. Prioritize existing LAN startup, TLS and transfer integrity regressions before remote feature work. Keep remote/QR/companion experiments and dependency bumps separate until exact candidate selection, review and appropriate runtime evidence. Historical signed QA branches are not main or Store certification. Added HTTP Range and transfer boundary regression coverage; exact-head CI pending. No runtime changes, publication or Console activity in this change.
