# Factory Release Kit v1 — Send to PC

Stato: ADOTTATO COME INVENTARIO / NON STORE READY. Contratto centrale: https://github.com/riccardopinato/App-Factory-Core/tree/b2ccbf651e27dcd27055e1bde00853df1e972a10/release-kit/v1

Questo modulo descrive lo stato della pubblicazione, non installa SDK, non modifica permessi, firme, backend o flussi dati. Le dichiarazioni del manifest devono essere riesaminate per l'esatto AAB produttivo, il merged manifest, le dipendenze/SDK e i comportamenti osservati.

## Risorse riutilizzate

- privacy_in_app: NON DISPONIBILE / da collegare (null)
- data_inventory: `store/DATA_SAFETY.md`
- release_checklist: `store/STORE_RELEASE_CHECKLIST.md`
- store_listing: `store/PLAY_LISTING.md`
- Privacy policy esterna HTTPS: NON VERIFICATA (null)
- Canale supporto esterno verificato: NON VERIFICATO (null)

## Rischi e attività specifiche

- La policy HTML esiste in docs/privacy.html ma non è provato un URL HTTPS pubblico; non introdurre un URL GitHub Pages senza verifica.
- Privacy/consensi SDK AdMob+UMP, app-ads.txt, test LAN/TLS e stabilità sui dispositivi restano da verificare.
- `store/DATA_SAFETY.md` distingue ora TLS v1.20+ dalla nota storica HTTP pre-v1.20. La riconciliazione su codice/SDK/trasporto dell'exact-artifact resta NOT_VERIFIED.
- Non è documentato qui un punto di accesso in-app alla privacy policy pubblica (distinto dalle preferenze UMP).

## Controllo CI

Il workflow `.github/workflows/android-build.yml` esegue il validatore centrale fissato al commit `b2ccbf651e27dcd27055e1bde00853df1e972a10`.
La modalità standard valida la struttura **senza dichiarare la release pronta**; il comando
`--require-ready` deve fallire finché resta un gate applicabile NOT_VERIFIED/BLOCKED/FAIL.
CI Android/Flutter, AppLab, QA fisica e Google Play mantengono autorità separate.

Baseline del repository prima dell'adozione: `bbcf89102cebbcfc2c7d0f235349f4ab21ac70be`. Non usare tale SHA come prova di runtime o release.

## Checkpoint Store candidate — 09/12/2026

Il Gradle su `main@eeab25b52dfe963938d02df6b424c22f77738c46` dichiara **1.27.3 / code 36**. Il lavoro QA è più avanzato: **1.28.4 / code 48** su `qa-signed/1284-consolidated-no-physical`, source `43adf38b087d847235210f1dadbeb86dbb056d88`, [Android release run 47346848904 PASS](https://github.com/riccardopinato/Send-to-pc/actions/runs/47346848904), **non Store candidate** (`store_candidate=false`), senza prova fisica. I vecchi run firmati v1.27.0 e v1.27.1 non certificano la sorgente corrente né la 1.28.4. La v1.27.0 ebbe un crash immediato in Physical QA. Il manifest mantiene 12 gate NOT_VERIFIED e 2 NOT_APPLICABLE; non elevare le dichiarazioni ad AppLab PASS. L'ordine di chiusura dei P0 e l'evidence ladder sono in [store/STORE_RELEASE_CHECKLIST.md](../store/STORE_RELEASE_CHECKLIST.md). Prima di aggiornare gli stati servono nuovo artifact e SHA, QA reale, policy/supporto HTTPS, app-ads.txt verificato, UMP/AdMob, Store/Console.

Il validator SHA pinned `b2ccbf6...` nel workflow è una versione storica scelta dal repository, non l'attuale Factory baseline. Il baseline centrale risolto per questa PR è `App-Factory-Core@24971bfc4913d4d9be399c138185fb089e30c970` (Golden Index v32). Nessun upgrade del validator è incluso in questa riconciliazione documentale.

## Proposta source Internal — 30/12/2026

La proposta di versione sul main verificato `b43000275ac503ad14acecfb3119c5399b9f3629` è **1.28.5 / code 49**, condizionata alla conferma del massimo distribuito/riservato e dello stato Console (floor documentato 48). Nessun gate del manifest cambia; non è un candidato firmato o congelato. Per la consegna privata Internal occorre un percorso di firma e artefatti qualificato separatamente, senza avviare il workflow pubblico di firma. Vedere [store/STORE_RELEASE_CHECKLIST.md](../store/STORE_RELEASE_CHECKLIST.md).
