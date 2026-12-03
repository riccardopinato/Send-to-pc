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
- store/DATA_SAFETY.md conserva due paragrafi contraddittori (TLS v1.20 vs vecchia nota HTTP); riconciliare il documento con l'exact-artifact prima della Console.
- Non è documentato qui un punto di accesso in-app alla privacy policy pubblica (distinto dalle preferenze UMP).

## Controllo CI

Il workflow `.github/workflows/android-build.yml` esegue il validatore centrale fissato al commit `b2ccbf651e27dcd27055e1bde00853df1e972a10`.
La modalità standard valida la struttura **senza dichiarare la release pronta**; il comando
`--require-ready` deve fallire finché resta un gate applicabile NOT_VERIFIED/BLOCKED/FAIL.
CI Android/Flutter, AppLab, QA fisica e Google Play mantengono autorità separate.

Baseline del repository prima dell'adozione: `bbcf89102cebbcfc2c7d0f235349f4ab21ac70be`. Non usare tale SHA come prova di runtime o release.
