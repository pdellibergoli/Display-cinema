# HUD Cinema P2P — Meta Ray-Ban Display

Streaming P2P diretto dallo smartphone agli occhiali **Meta Ray-Ban Display** (display additivo `600×600` su lente destra), composto da:

1. **Web App HUD (`index.html`)** — ottimizzata per i Meta Ray-Ban Display (`600×600`), navigabile con **Meta Neural Band**, touchpad sull'asta e comandi vocali **WebMCP**.
2. **APK Android (`android-sender/`)** — app sender nativa per smartphone con **Foreground Service** (streaming a schermo spento), controlli in **lockscreen**, server HTTP Range locale a zero copia, audio solo sugli occhiali e sottotitoli `.srt`/`.vtt`.

---

## 1. Installazione della Web App sui Meta Ray-Ban Display

1. Pubblica il repository su **GitHub Pages** (branch `main`, cartella root) per ottenere il link HTTPS:
   `https://pdellibergoli.github.io/Display-cinema/`
2. Nell'app **Meta AI** sullo smartphone:
   - Attiva la **Modalità Sviluppatore** (*Impostazioni → Info app → tocca 5 volte il numero di versione*).
   - Vai su *Impostazioni app → Connessioni app → Web Apps → Aggiungi una Web App*.
   - Incolla l'URL HTTPS della Web App.
3. Apri **HUD Cinema** dal launcher degli occhiali: rilevando automaticamente il viewport `600×600`, entrerà direttamente in modalità ricevitore HUD.

### Controlli sugli occhiali (Neural Band / Touchpad)
Durante la riproduzione a schermo intero:
- **Conferma (`Enter`)**: Play / Pausa (sincronizzato sullo smartphone)
- **Sinistra / Destra (`←` / `→`)**: `-15s` / `+15s`
- **Su (`↑`)**: Cambia Zoom (`Fit` → `125%` → `150%` → `Fill`)
- **Giù (`↓`) / Indietro**: Apri barra controlli HUD (`Play/Pausa`, `Audio`, `Zoom`, `Luminosità 100%–35%`, `Sottotitoli CC`, `Esci`)

### Comandi vocali (WebMCP con Meta AI)
Quando la Web App è aperta sugli occhiali puoi usare Meta AI per:
- *"Connetti al PIN 4821"*
- *"Metti in pausa"* / *"Riprendi il film"*
- *"Vai avanti di 30 secondi"* / *"Torna indietro di 15 secondi"*
- *"Metti lo zoom al 125%"* / *"Abbassa la luminosità al 55%"* / *"Disattiva i sottotitoli"*

---

## 2. App Android Sender (`android-sender/`)

### Funzionalità principali
- **YouTube diretto sugli occhiali (1 tocco)**: dall'app ufficiale YouTube sullo smartphone tocca **Condividi → HUD Cinema Sender** (oppure incolla un link `youtube.com`, `youtu.be`, `Shorts` o `Live`). Il video parte direttamente sul HUD `600×600` senza consumare batteria per ricodifica sul telefono, con telecomando completo (Play/Pausa, `-15s`/`+15s`, Seek, Zoom, Luminosità, CC) sia dal telefono/lockscreen sia dal Neural Band.
- **Aggiornamento automatico da GitHub**: all'avvio (o con il tasto **Aggiorna**) l'app controlla `version.json` sulla GitHub Release `latest`, scarica il nuovo APK e avvia l'aggiornamento in-place (mantenendo firma coerente e PIN salvato).
- **Streaming a schermo spento**: `ForegroundService` (`mediaPlayback`) + `PARTIAL_WAKE_LOCK` + `WifiLock` per mettere il telefono in tasca durante il film.
- **Controlli in notifica / lockscreen**: `-15s`, `Play/Pausa`, `+15s` e `Stop` direttamente dalla schermata di blocco.
- **Zero copia dei file video**: micro-server HTTP Range (`127.0.0.1`) integrato che legge direttamente dallo storage Android (`MP4`, `MKV`, `WebM`, `MOV`) con seek istantaneo.
- **Modalità 600p Occhiali**: limita risoluzione e bitrate verso gli occhiali per ridurre calore e consumo batteria sullo Snapdragon AR1.
- **Audio solo sugli occhiali**: evita il doppio audio dagli speaker dello smartphone.
- **Sottotitoli `.srt` / `.vtt`**: caricabili dal telefono e mostrati nella fascia nera inferiore dello schermo `600×600` (senza coprire il film 16:9).
- **Schermo Nero OLED**: opzione extra per tenere il display praticamente spento su smartphone OLED.

### Scaricare o compilare l'APK
- **Download diretto da GitHub Releases (Consigliato)**: apri dallo smartphone [Releases → Latest](https://github.com/pdellibergoli/Display-cinema/releases/latest) e tocca `HUD-Cinema-Sender.apk` per scaricarlo e installarlo direttamente. Gli aggiornamenti successivi verranno proposti automaticamente dentro l'app.
- **Da GitHub Actions**: in alternativa puoi scaricare l'artifact `HUD-Cinema-Sender-APK` dalla scheda **Actions → Build & Publish Android Sender APK**.
- **Compilazione locale**:
  ```bash
  cd android-sender
  ./gradlew assembleDebug
  ```
  L'APK generato si trova in `android-sender/app/build/outputs/apk/debug/app-debug.apk`.

---

## Protocollo condiviso (Web App ↔ APK Android)
Entrambi i client usano PeerJS (`hud-meta-cinema-<PIN_4_CIFRE>`) con DataChannel JSON (`serialization: "json"`):
- **Occhiali → Smartphone**: `{ type: "cmd", action: "togglePlay" | "play" | "pause" | "seek" | "seekTo" | "requestState" | "requestStream", delta?, time? }`, `{ type: "yt_state", videoId, title, currentTime, duration, paused }`, `{ type: "yt_error", code, message }`
- **Smartphone → Occhiali**: `{ type: "state", title, currentTime, duration, paused, source }`, `{ type: "subtitle", text }`, `{ type: "info", message }`, `{ type: "youtube_load", videoId, startSeconds?, title? }`, `{ type: "youtube_cmd", action, delta?, time? }`