# Google Play Console pack — Send to PC

Target preparation (9 December 2026): `main@eeab25b52dfe963938d02df6b424c22f77738c46` is **v1.27.3 / code 36**, while latest **signed QA** is **v1.28.4 / code 48** on separate branch `qa-signed/1284-consolidated-no-physical` ([run 47346848904](https://github.com/riccardopinato/Send-to-pc/actions/runs/47346848904)). **Neither version is Store Ready; final candidate not frozen.**
Package: `com.riccardopinato.inviaalpc`
Current targetSdk: 36.

The former v1.27.0 store-signed artifact failed physical startup; v1.27.1 replaced it. The newer v1.28.4 signed QA artifact has `store_candidate=false` and no physical certification, so cannot prove Store readiness for a future merged release. See `store/STORE_RELEASE_CHECKLIST.md` for current P0 gates. Do not claim features from unmerged browser/companion PRs in the production listing.

Internal-first source proposal (30 December 2026): reviewed main baseline `b43000275ac503ad14acecfb3119c5399b9f3629`, version-only proposed **1.28.5 / code 49**, conditioned on confirming the maximum distributed/reserved code (known signed QA floor 48) and actual Console state. Not signed, uploaded or frozen. Start Internal testing only with an admitted exact privately delivered AAB and accepted upload identity; current public signed-artifact workflow must not be triggered for that private delivery. Source-only reservation does not certify features or permit production. See the updated checklist for scope and signing boundaries.

## App access

- No account required.
- No login credentials required for reviewer.
- Core transfer requires phone and PC/browser on the same local network.
- PC authenticates with the PIN shown on the phone.
- The first local TLS connection uses a self-signed certificate: provide reviewer instructions for comparing its fingerprint to the phone display and browser trust UX; do not assume the browser will trust it silently.
- The reviewer test must cover both send and receive, local-network isolation/VPN failure recovery, and a real supported browser. Any Windows-companion feature still on an unmerged PR must be excluded from this release's claims.

## Ads

- Contains ads: YES for the monetized Store build.
- Google AdMob + UMP.
- Store Candidate workflow fails closed unless production AdMob IDs are configured and are not Google demo IDs.

## Data safety

Use `store/DATA_SAFETY.md` as engineering evidence, then complete the Play Console form against the exact final AAB.

Important boundaries:
- transferred files/photos/text/links stay on the local LAN and are not uploaded to an app-owned cloud;
- LAN transfer is TLS 1.2/1.3 from v1.20;
- GMA/UMP are separate external SDK network channels;
- review Google's current Mobile Ads disclosure at submission time.

## Privacy Policy

Publish `docs/privacy.html` on a stable HTTPS developer URL before submission.

Candidate GitHub Pages path if Pages is enabled from `/docs`:
`https://riccardopinato.github.io/Send-to-pc/privacy.html`

Do not put this candidate URL in Play Console until it is actually reachable.

## Target audience

Decision required before submission:
- choose the intended age groups in Play Console;
- configure UMP/AdMob age treatment consistently;
- do not claim child-directed treatment unless the product/configuration is intentionally designed for it.

## Content rating

Complete the questionnaire from the final product behavior. The transfer utility itself does not supply a content catalog; users choose their own local files/text/links.

## Permissions / foreground service

Document:
- INTERNET / network connectivity;
- foreground service dataSync for active local transfer;
- notification permission on supported Android versions;
- `READ_BASIC_PHONE_STATE` and `AD_ID` are dependency-contributed in the merged slim CI manifest (GMA Next-Gen 1.5.0, with ads identifier 18.0.0 also contributing `AD_ID`); see `store/DATA_SAFETY.md` for exact receipt. Reconcile both against the final signed Store AAB; presence alone does not establish data collection.
- ACCESS_LOCAL_NETWORK only when/if targetSdk reaches 37 and the runtime permission is actually introduced.

## Release evidence

Before production:
- final versionName/versionCode;
- final source SHA;
- signed AAB;
- signer fingerprint;
- AAB SHA-256;
- Store Candidate workflow run;
- production AdMob configured=true;
- Physical QA;
- update-in-place;
- app-ads.txt VERIFIED;
- AdMob readiness known;
- Data Safety final review.

## External gates

The repository cannot close these by itself:
- Play Console app creation/submission;
- AdMob app/ad units;
- GitHub Pages or another public website activation if not already enabled;
- publisher-specific app-ads.txt line;
- Play content rating / target audience submission;
- final rollout.
