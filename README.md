# Star T300i Printer — Android (Kotlin)

App di stampa per stampante termica portatile **Star Micronics SM-T300i**
(carta 3" = **576 punti**, 203 dpi) tramite **Bluetooth**, basata sull'**SDK
ufficiale StarPRNT** (`stario.aar` + `starioextension.aar`, in `app/libs/`).

## Caratteristiche
- **Servizio di stampa di sistema** (`android.printservice.PrintService`):
  l'app compare tra le stampanti quando si stampa da altre app (browser, PDF…).
  Il PDF viene convertito in raster a 576 px di larghezza mantenendo le proporzioni.
- **Condivisione** (`ACTION_SEND` testo/immagine) verso `SharePrintActivity`.
- **Logo header opzionale**: scegli/sostituisci/rimuovi un logo dalle impostazioni;
  se presente viene stampato in testa a ogni lavoro (ridimensionato a 576 px).
- **Selezione stampante Bluetooth**: mostra i dispositivi già associati, con
  scansione/associazione guidata; la scelta è persistita in SharedPreferences.
- **Test connessione / scontrino di prova** formattato a 576 punti.
- **Stampa testo libero formattato**: font (Sans/Serif/Monospace), dimensione
  (Piccola/Normale/Grande/Molto grande), grassetto/corsivo/sottolineato,
  allineamento SX/CX/DX, anteprima live e stampa via bitmap a 576 px.
- **Gestione errori**: stampante spenta/fuori portata/BT disattivato/carta finita
  → nessun crash; `PrintJob` segnato come fallito con messaggio leggibile e
  "Riprova" nel pannello di stampa, più notifica di stato.

## Requisiti
- minSdk **31** (Android 12), targetSdk **34**, compileSdk 34, JDK 17.
- Permessi runtime gestiti: `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`
  (`neverForLocation`), `POST_NOTIFICATIONS` (Android 13+).

## Build degli APK
```bash
./gradlew assembleDebug     # -> app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease   # -> app/build/outputs/apk/release/app-release.apk (firmato con debug key)
```
Nota: per una release di produzione sostituire in `app/build.gradle.kts` la
`signingConfig = signingConfigs.getByName("debug")` con un keystore proprio.

### StarPRNT SDK
Gli `.aar` ufficiali sono già in `app/libs/` e inclusi con:
```kotlin
implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))
```
Per aggiornarli: scaricare lo StarPRNT SDK da
https://www.starmicronics.com/support/sdkdocumentation.aspx e sostituire
`stario.aar` / `starioextension.aar` in `app/libs/`.
Regole ProGuard/R8 per l'SDK in `app/proguard-rules.pro`.

## Installazione e configurazione passo-passo

### 1. Installare l'APK
```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```
(o copia l'APK sul telefono e installalo consentendo "origini sconosciute").

### 2. Associare la SM-T300i al telefono
1. Accendi la stampante; tieni premuto il tasto **PAIR/Feed** finché non lampeggia
   (modalità pairing; su SM-T300i premi il tasto PAIR sul lato).
2. Android → **Impostazioni → Dispositivi collegati → Dispositivi Bluetooth → Abbina dispositivo**.
3. Seleziona **SM-T300i_xxxxxx** (PIN predefinito **1234** o **0000**).

### 3. Abilitare il servizio di stampa dell'app
1. Android → **Impostazioni → Connessione/dispositivi → Stampa → Servizio di stampa predefinito**
   (oppure cerca "Stampa" nelle impostazioni).
2. Apri **Tutti i servizi di stampa** e attiva **"Star T300i Printer"**.
   In alternativa: apri l'app → la prima schermata mostra un pulsante che porta
   direttamente alla pagina di abilitazione.
3. Ora, da qualsiasi app (Chrome, Reader PDF, Galleria…), scegli
   **Condividi/Stampa → seleziona la stampante "Star T300i Printer"** dal menu
   del selettore di stampa.

### 4. Configurare l'app
1. Avvia **Star T300i Printer** e concedi i permessi Bluetooth/notifiche.
2. **Seleziona stampante** → scegli la SM-T300i associata (o "Aggiungi
   stampante" per scansionare/associarne una nuova).
3. **(Opzionale) Logo header** → Scegli immagine dalla galleria; l'anteprima
   mostra il ridimensionamento a 576 px. Puoi sostituirlo o rimuoverlo.
4. **Test connessione / Stampa test** → stampa uno scontrino di prova; esito
   mostrato a schermo (successo/errore con causa: BT off, offline, no carta…).
5. **Stampa testo libero** → scrivi il testo, imposta font/dimensione/stile/
   allineamento, verifica l'anteprima e premi **Stampa**.

### 5. Stampare da altre app
Menu dell'app sorgente → **Stampa** → nel selettore scegli **Star T300i Printer**
→ Stampa. Il documento viene scalato a 576 punti; eventuale logo stampato in testa.
Se la stampante è offline il lavoro appare **fallito** nel pannello notifiche di
stampa con messaggio e pulsante **Riprova**.

## Struttura del progetto
```
app/src/main/java/com/example/start300iprinter/
├── data/SettingsRepository.kt      # prefs stampante + logo (persistenza)
├── data/ImageScale.kt              # util bitmap -> 576 px, dithering
├── printer/StarPrinterHelper.kt    # wrapper StarPRNT (StarIOPort, comandi raster)
├── printer/PrintFormatter.kt       # renderer testo formattato/logo su canvas 576px
├── printservice/StarPrintService.kt        # android.printservice.PrintService
├── printservice/StarPrintDocumentAdapter.kt# PDF -> bitmap 576 dot
└── ui/MainActivity.kt, SharePrintActivity.kt
app/src/main/res/xml/{printservice.xml,device_filter.xml}
app/libs/{stario.aar,starioextension.aar}
```
