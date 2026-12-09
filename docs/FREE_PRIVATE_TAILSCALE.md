# Send to PC — collegamento privato gratuito tra reti diverse

**Modalità sperimentale, branch QA v1.28.14.** Non richiede un dominio
pubblico, un server di signaling, un server TURN o un account cloud a pagamento.
Riutilizza il server HTTPS Android, il PIN e le autorizzazioni già presenti.

## Requisiti

- Tailscale installato sul telefono Android e sul PC Windows.
- Entrambi collegati alla **stessa rete privata Tailscale (tailnet)**.
- Piano Personal, se ammesso dai suoi termini per l'uso previsto. La rete
  aziendale e il PC di lavoro devono autorizzare il software e la connessione.
- Telefono con connessione dati o Wi-Fi e Tailscale **attivo e non escluso
  dalla VPN per Send to PC**.
- PC con browser Chrome/Edge e Tailscale attivo. Se è presente una VPN
  aziendale, verificare che la convivenza sia permessa e tecnicamente
  supportata.

## Test manuale

1. Installa e accedi a Tailscale su entrambi i dispositivi:
   https://tailscale.com/download
2. Disattiva il Wi-Fi del telefono e lascia attivi dati mobili + Tailscale.
3. Controlla in Tailscale che il telefono abbia un IPv4 nell'intervallo
   **100.64.0.0/10** e che il PC veda quel dispositivo.
4. Nell'APK QA avvia **Ricevi** oppure crea una nuova sessione **Invia**.
   La URL HTTPS mostrata deve usare l'IP Tailscale del telefono
   (ad esempio `https://100.100.101.102:8734/s/...`).
5. Apri **esattamente** quell'indirizzo nel browser del PC. Il certificato
   TLS Android è autofirmato: verifica l'impronta SHA-256 visualizzata dal
   telefono prima di accettare eventuali eccezioni del browser.
6. Accedi con il PIN mostrato sul telefono. Prova un file in entrambe le
   direzioni, controllandone l'integrità e la revoca della sessione.
7. Termina la sessione sul telefono, poi verifica che la pagina non possa
   continuare a trasferire dati.

La modalità VPN funziona usando il Tailscale/IP privato *assegnato al telefono*.
**Non** basta che l'IP del gestore mobile sia in 100.64/10: viene accettato
solo se l'interfaccia Android attiva è segnalata come VPN dal sistema.

Non apre porte su Internet: il traffico passa nella tailnet privata. Se una
connessione diretta non è possibile, Tailscale può usare i propri relay DERP.
I file rimangono trasferiti via HTTPS tra i due dispositivi.

## Limiti

- Non è ancora collaudato su un telefono reale e un PC di lavoro.
- I relay gratuiti possono essere più lenti di una connessione diretta.
- L'uso personale gratuito non è automaticamente una licenza per offrire
  Tailscale come infrastruttura commerciale di un'app pubblica.
- Questo percorso non usa il QR permanente del companion LAN: usa la URL
  HTTPS di sessione e il PIN dell'app.
- Nessun servizio cloud è stato creato, nessun acquisto eseguito.
- Le VPN aziendali possono essere incompatibili con un'altra VPN.
- La build è un candidato QA, non un APK firmato Play.

## Impostazione di sicurezza

L'app seleziona un indirizzo 100.64/10 **solo** se Android segnala
`TRANSPORT_VPN`. Mantiene invariati TLS, verifica Host, PIN,
cookie di autorizzazione, scadenze e registrazione PC fidati. Non
accetta indirizzi Internet pubblici e non disabilita TLS.
