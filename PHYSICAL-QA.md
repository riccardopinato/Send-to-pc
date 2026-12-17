# Physical QA — Invia al PC

Ambito: candidato LAN esatto, telefono Android e browser Windows.
Stato iniziale: NOT VERIFIED.

Questo documento non trasforma scenari fisici in PASS sulla base della CI.

## Artifact rule

Per ogni campagna:
- registrare source SHA;
- registrare workflow run;
- registrare SHA-256 dell'APK;
- verificare package, certificato, aumento di versionCode e autorizzazione prima di qualsiasi aggiornamento in-place;
- non usare un APK debug/Slim come aggiornamento della versione firmata; nessuna disinstallazione;
- non ricostruire prima della distribuzione/certificazione.

## Protocollo unico di ripresa LAN: telefono + Windows

Prerequisito: artefatto autorizzato e compatibile identificato sopra. Senza di esso
lo stato è BLOCKED. Test solo con dati sintetici, stesso profilo browser e stessa
LAN privata. Nessun relay, cambio di firma o fallback HTTP.

1. Annotare modello/Android e versione Windows/Edge o Chrome. Aprire l’URL HTTPS
   della sessione attiva, confrontare il fingerprint e fermarsi se diverso. Usare
   il codice mostrato. Con «Ricorda questo PC», copiare il solo indirizzo
   HTTPS `/connect` e salvarlo tra i preferiti; non deve contenere il token
   `/s/…`, il PIN né codice. Avviare una nuova sessione sul telefono e aprire
   il preferito nello stesso profilo: deve collegarsi senza ridigitare il
   codice, se indirizzo e porta sono rimasti uguali. Con nuovo profilo o dopo
   revoca sul telefono, la **sessione successiva** deve richiedere il codice.
   Dopo cambio di IP/porta usare l’indirizzo nuovo dall’app; nessuna promessa
   di connessione a telefono inattivo, in background o fuori dalla LAN.
2. Scegliere una fixture sintetica di 24 MiB con nome univoco. Annotare
   `Get-FileHash .\fixture.bin -Algorithm SHA256`. Limitare la velocità dal
   pannello Network se necessario. Avviare il caricamento PC → telefono.
3. Dopo il primo chunk da 4 MiB, interrompere brevemente la connessione del PC
   (< 12 s). Premere Pausa durante la riconnessione, ripristinare la rete.
   Non deve partire un nuovo POST di chunk prima di Riprendi. Dopo Riprendi
   controllare lo stato autorevole e l’offset del primo nuovo POST: devono
   coincidere. Se il telefono ha già confermato il totale, nessun altro POST.
4. Attendere una sola copia leggibile in Download/Send to PC. Riselezionare
   il medesimo file senza modificarlo: «Già completato», nessuna copia extra.
   Reinviare dal telefono verso Windows in un’altra cartella e confrontare
   SHA-256 con quello al punto 2. Un hash diverso è FAIL.
5. Con un secondo nome univoco, annullare a metà ripresa. Nessun chunk successivo;
   la selezione si sblocca e un parziale non deve comparire tra i file conclusi.
   Se l’ultimo chunk era già confermato, la copia deve restare unica. Riprovare
   con rete assente oltre la finestra di recupero: nessun falso successo. Se la
   sessione è scaduta, autenticarsi su quella nuova e riselezionare lo stesso file.
6. Registrare esito e numero di copie per ciascun punto, offset, hash e versioni.
   Oscurare cookie, URL con token, PIN e dati privati. Una prova senza
   interruzione osservabile non convalida la ripresa. Completare la matrice
   sotto separatamente per la certificazione, senza dedurla dalla CI.

## Device matrix minima

Android:
- Android 10 / API 29 o device equivalente minSdk;
- Android 13;
- Android 16 / API 36;
- Android 17 / API 37 solo quando il progetto passerà a targetSdk 37.

PC/browser:
- Chrome stable;
- Edge stable;
- Firefox stable.

Reti:
- Wi-Fi privata con router;
- hotspot mobile del PC con telefono client;
- rete guest/client isolation per verificare recovery esplicita;
- VPN attiva per verificare recovery esplicita.

## TLS / first connection

Per ogni browser:
1. creare una nuova sessione sul telefono;
2. verificare URL https://;
3. aprire l’URL LAN attivo;
4. osservare il warning del certificato self-signed;
5. visualizzare i dettagli del certificato nel browser;
6. confrontare SHA-256 col fingerprint mostrato sul telefono;
7. procedere solo con fingerprint identico;
8. autenticare con PIN;
9. verificare che il browser mostri una connessione TLS stabilita dopo l'eccezione locale;
10. ripetere dopo riavvio app: fingerprint deve restare stabile;
11. non disinstallare né cancellare i dati per questo collaudo.

Verdetto separato:
- TLS handshake: PASS / FAIL / BLOCKED;
- fingerprint continuity: PASS / FAIL / BLOCKED;
- UX del warning: PASS / FAIL / BLOCKED.

## Phone -> PC

- file 1 KB;
- foto;
- testo;
- link;
- 100 file;
- file >1 GB;
- Range resume;
- download interrotto e ripreso;
- nomi Unicode;
- nomi molto lunghi;
- file senza MIME noto.

## PC -> phone

- drag & drop singolo;
- batch;
- testo;
- link;
- pause/resume;
- cancel;
- resume stesso file;
- hash mismatch;
- offset mismatch;
- file duplicato;
- spazio insufficiente;
- cleanup partial.

## Reliability

- schermo spento;
- app in background;
- micro perdita Wi-Fi <12 s;
- perdita >12 s;
- cambio IP;
- kill service/process osservato;
- notifica FGS;
- session expiry;
- wake lock durante file grande.

## Security smoke

- PIN errato ripetuto;
- trusted PC;
- rotazione trusted token;
- revoca singola;
- revoca totale;
- Host header non atteso -> reject;
- POST cross-site -> reject;
- duplicate Content-Length -> reject;
- Transfer-Encoding request -> reject;
- URL scheme file:/javascript:/ftp: -> reject per contenuti link;
- nomi file con CR/LF/path traversal;
- sniffing LAN: nessun file/testo/link in chiaro.

## UX / accessibility

- 360 dp;
- large phone;
- portrait;
- landscape;
- font scale 1.3x / 2.0x;
- dark mode;
- TalkBack smoke;
- gesture navigation;
- 3-button navigation;
- tastiera aperta nelle form;
- onboarding scroll;
- URL HTTPS leggibile e selezionabile;
- fingerprint selezionabile/leggibile.

## Localization smoke

Per EN / IT / ES / FR / DE / PT:
- onboarding;
- Home;
- session;
- errori rete;
- history;
- settings;
- TLS warning;
- pagina browser;
- notification;
- summary;
- AdMob/UMP privacy options.

## Evidence record

Per ogni scenario registrare:
- artifact SHA-256;
- device + Android;
- browser + versione;
- rete;
- lingua;
- risultato PASS / FAIL / BLOCKED / NOT VERIFIED;
- screenshot/video/log essenziale;
- issue/fix SHA in caso di FAIL.
