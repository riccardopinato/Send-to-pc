# Data Safety draft — Invia al PC

Base documentale: v1.19.0 — riconciliazione sorgente 1.27.3 (NON certificazione artifact)
Stato: DRAFT — da verificare nuovamente al momento della pubblicazione su Google Play.

## Confine del prodotto

Il trasferimento di file, foto, testo e link avviene direttamente tra telefono e browser del PC sulla rete locale.

L'app non dispone di un cloud proprietario per i contenuti trasferiti e il codice di trasferimento non invia ad AdMob il contenuto di file, testo o link.

La pubblicità e il consenso privacy costituiscono un canale di rete separato dal trasferimento locale.

## SDK Google Advertising / Privacy

L'app integra:
- Google Mobile Ads Next-Gen SDK;
- Google User Messaging Platform (UMP).

Secondo la documentazione Data Safety corrente di Google per il Mobile Ads SDK, il componente pubblicitario può raccogliere/condividere automaticamente categorie di dati che includono:
- indirizzo IP, utilizzabile anche per stime di localizzazione generale;
- interazioni dell'utente con il prodotto e con gli annunci;
- informazioni diagnostiche;
- identificatori del dispositivo/account.

Le finalità indicate dalla documentazione Google includono advertising, analytics e prevenzione delle frodi. Google dichiara che i dati raccolti dal GMA Next-Gen SDK sono cifrati in transito tramite TLS.

Questa pagina NON sostituisce il questionario Data Safety della Play Console. Prima della submission finale bisogna verificare:
- versione effettiva degli SDK;
- configurazione AdMob effettiva;
- eventuali servizi aggiunti dopo questa bozza;
- dichiarazioni correnti richieste dalla Play Console;
- comportamento UMP e audience/age treatment scelto per l'app.

### Evidenza manifest slim — 27 dicembre 2026

Sul candidato CI INTERNAL non produttivo `c1b74735e59ee113d34a44ded4b55f078f05c1c5` ([run 52095148562](https://github.com/riccardopinato/Send-to-pc/actions/runs/52095148562), [archivio metadati](https://github.com/riccardopinato/Send-to-pc/actions/runs/52095148562/artifacts/17969409990), SHA-256 `7f8ecfbc41bcdb4c9da29cdc5e2b288cef464caa5b2197cef010411c75faad74`), il manifest risultante include `android.permission.READ_BASIC_PHONE_STATE` e `com.google.android.gms.permission.AD_ID`. Il manifest merger attribuisce il primo a Google Mobile Ads Next-Gen SDK (`com.google.android.libraries.ads.mobile.sdk:ads-mobile-sdk:1.5.0`); per il secondo registra anche `play-services-ads-identifier:18.0.0`. Il report delle dipendenze conferma UMP 4.0.0. Nessuno dei due permessi è dichiarato direttamente dal manifest applicativo.

La presenza dei permessi non prova da sola accessi effettivi, raccolta o condivisione di dati: riconciliare manifest, SDK, configurazione e comportamento con l'esatto AAB Store. L'archivio contiene solo metadati di una build CI con firma debug, non un AAB commerciale né attestazione Data Safety; gate invariati.

## Dati applicativi locali

Sono salvati localmente:
- cronologia dei trasferimenti;
- metadati per resume dei caricamenti quando necessari;
- elenco/hash delle credenziali dei PC fidati;
- preferenze lingua/tema;
- stato di monetizzazione/frequency cap non sensibile.

L'utente può cancellare cronologia e PC fidati dall'app.

## Dati che non devono essere dichiarati come cloud dell'app

Non attribuire al backend dell'app:
- file trasferiti;
- testo trasferito;
- link trasferiti;
- foto trasferite.

Restano comunque da distinguere le connessioni esterne degli SDK Google.

## Sicurezza del trasporto core

Dalla v1.20 il trasferimento telefono ↔ browser usa TLS 1.2/1.3 sulla LAN.

- private key persistente nell'Android Keystore;
- certificato self-signed;
- fingerprint SHA-256 visibile sul telefono;
- cookie session/trusted Secure;
- nessun endpoint di trasferimento intenzionalmente HTTP.

Stato: **IMPLEMENTED / PHYSICAL VALIDATION PENDING**.

La dichiarazione Data Safety finale deve essere basata sull'esatto artifact e sulla verifica reale del trust flow browser/fingerprint.

Riferimento:
https://support.google.com/googleplay/android-developer/answer/18258653

## Nota storica — trasporto HTTP pre-v1.20

Le versioni precedenti alla v1.20 utilizzavano trasporto HTTP sulla LAN. La descrizione non è applicabile al comportamento previsto dalla sorgente attuale, che implementa TLS 1.2/1.3. La modifica di questo documento elimina solo una contraddizione storica, **non** dimostra che l'APK/AAB finale sia privo di percorsi HTTP o che la cifratura funzioni su ogni dispositivo/browser.

**Gate ancora aperto:** verifica del protocollo, fingerprint/certificato e traffico LAN sull'esatto artifact produttivo e su device/browser reali. Fino a tale verifica, Data Safety e release Store restano NOT VERIFIED / NO-GO.

## Gate finale

Prima di Store Ready:

[ ] ricontrollare la documentazione Data Safety Google corrente;
[ ] verificare la versione SDK realmente inclusa nell'AAB;
[ ] verificare UMP/consenso su device fisico;
[ ] dichiarare audience/age treatment;
[ ] completare il questionario Play Console in modo coerente;
[ ] verificare Privacy Policy pubblicata e raggiungibile;
[ ] conservare evidence della configurazione finale;
[ ] validare fisicamente TLS/fingerprint sui browser target;
[ ] confermare sull'artifact finale che nessun payload di trasferimento usa HTTP LAN;

CI GREEN != DATA SAFETY VERIFIED.
