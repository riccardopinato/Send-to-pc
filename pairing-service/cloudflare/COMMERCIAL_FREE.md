# Send to PC — WAN commerciale con avvio gratuito

**Stato:** codice implementato, non ancora distribuito su un account Cloudflare.
La modalità commerciale non richiede Tailscale Personal né Railway.

## Architettura

- Cloudflare Workers **Free**: HTTPS su un sottodominio `*.workers.dev`,
  pagine HTML/JavaScript già presenti in `pairing-service/public`.
- SQLite-backed Durable Objects **Free**: brevi sessioni (10 minuti),
  due bearer token separati per browser e telefono, messaggi SDP/ICE
  con payload e numero limitati, revoca e scadenza.
- Cloudflare STUN `stun.cloudflare.com:3478`: gratuito, senza relay.
  I file passano direttamente tra Android e PC su WebRTC DTLS,
  se le due reti permettono la connessione P2P.
- TURN **disabilitato di default** (`ENABLE_METERED_TURN=false`):
  il sistema non genera credenziali TURN, evitando addebiti per relay.

I limiti di Workers Free (100.000 richieste/giorno) e Durable Objects Free
(100.000 richieste/giorno) causano il rifiuto delle richieste oltre quota;
non aprono automaticamente una fatturazione pay-as-you-go.
I client utilizzano polling HTTPS ogni 1,2 s (in luogo dei 200–300 ms
del laboratorio locale) per contenere il consumo di richieste.
Verificare sempre i termini e i limiti Cloudflare applicabili all'account.

### Condizione tecnica importante

**STUN gratuito non garantisce il collegamento tra tutte le reti.**
Su alcuni NAT simmetrici, firewall aziendali o reti che bloccano
UDP il trasferimento P2P potrebbe non riuscire. Per quei casi serve
TURN, che Cloudflare Realtime offre con una franchigia gratuita condivisa
di 1.000 GB/mese, **poi addebita 0,05 USD/GB**. Non lo abbiamo abilitato,
perché non esiste nel codice un limite contabile in grado di garantire
spesa massima pari a zero.

## Deploy gratuito — azione richiesta al proprietario dell'account

1. Crea/accedi a un account Cloudflare Free (nessun dominio da acquistare):
   https://dash.cloudflare.com/
2. Apri una copia del repository GitHub e, su PC con Node.js, esegui:
   
   ```bash
   cd pairing-service
   npx wrangler@4 login
   npx wrangler@4 deploy --config cloudflare/wrangler.toml
   ```

3. Cloudflare fornisce un indirizzo tipo
   `https://sendtopc-free-signal.<account>.workers.dev`.
   Conservalo: è il valore esatto di `REMOTE_WAN_ORIGIN`.
4. Crea una **build Android di test** con quell'origine:
   
   ```bash
   REMOTE_WAN_ORIGIN=https://sendtopc-free-signal.<account>.workers.dev \
     ./gradlew :app:assembleDebug
   ```

   Su Windows PowerShell, imposta la variabile ambiente e usa `gradlew.bat`
   secondo la normale pipeline del progetto. Non modificare la release Play.

5. Sul PC apri `https://<worker-address>/remote-connect`; genera il QR.
   Sul telefono apri l'app **debug**, Impostazioni → Remote Lab, scansiona
   il QR, conferma. Puoi usare PC aziendale ed LTE/5G **se la policy
   aziendale consente il collegamento e la rete permette WebRTC P2P**.
6. Verifica una prova in entrambe le direzioni, hash e revoca prima di
   usare dati reali. Non caricare file aziendali riservati in una build non
   certificata.

## Abilitazione TURN in futuro (NON ESEGUIRE ora)

Solo dopo decisione informata sui costi e con un piano di monitoraggio,
aggiungere su Cloudflare le credenziali come **secrets**, mai nel repo,
e impostare `ENABLE_METERED_TURN=true`:

- `CF_TURN_KEY_ID`: identificatore della chiave TURN Cloudflare
- `CF_TURN_API_TOKEN`: token API autorizzato

Il Worker richiede credenziali limitate a 900 secondi al servizio Realtime
e usa ICE relay-only se la generazione riesce. La chiave non arriva mai
nell'APK o nel browser. Questa opzione ha un potenziale costo a consumo
oltre la franchigia gratuita; non attivarla automaticamente.

## QA e limiti

- Node tests `npm test`: include test di isolamento, scadenza,
  revoca, limiti, assenza file nel signaling e STUN gratuito.
- Android e Chromium: test di compilazione/WebRTC su GitHub Actions.
- Mancano account Cloudflare collegato, deployment esterno effettivo e
  test su due reti fisiche differenti.
- Nel prototipo la prima associazione WAN usa QR temporaneo, non il QR
  permanente Windows del companion LAN.
- È una funzionalità sperimentale di sviluppo, non una release Play.

Riferimenti Cloudflare ufficiali (verificati dicembre 2026):
- https://developers.cloudflare.com/workers/platform/pricing/
- https://developers.cloudflare.com/durable-objects/platform/pricing/
- https://developers.cloudflare.com/realtime/turn/faq/
- https://developers.cloudflare.com/realtime/turn/generate-credentials/
