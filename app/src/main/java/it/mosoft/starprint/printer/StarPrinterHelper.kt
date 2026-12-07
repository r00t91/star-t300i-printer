package it.mosoft.starprint.printer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.Settings
import android.util.Log
import it.mosoft.starprint.data.ImageScale
import it.mosoft.starprint.data.SettingsRepository
import com.starmicronics.stario.PortInfo
import com.starmicronics.stario.StarIOPort
import com.starmicronics.stario.StarIOPortException
import com.starmicronics.starioextension.ICommandBuilder
import com.starmicronics.starioextension.StarIoExt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Wrapper/helper sull'SDK ufficiale Star Micronics (StarPRNT / stario +
 * starioextension) per la stampante termica portatile SM-T300i, carta 3"
 * = 576 punti di larghezza, collegamento Bluetooth SPP.
 *
 * Richiede i permessi BLUETOOTH_CONNECT (connessione) e BLUETOOTH_SCAN
 * (ricerca nuovi dispositivi), gestiti a runtime dall'UI.
 */
class StarPrinterHelper(private val context: Context) {

    /** Risultato leggibile di un'operazione di stampa */
    sealed class PrintResult {
        object Success : PrintResult()
        data class Error(val message: String, val retryable: Boolean = true) : PrintResult()
    }

    companion object {
        private const val TAG = "StarPrinterHelper"

        /**
         * Identificativo della porta Bluetooth nell'SDK StarIO ufficiale:
         * "BT:" (i nomi tipo "Bluetooth;" NON sono riconosciuti da
         * StarIOPort.getPort → "Failed to open port").
         */
        private const val PORT_NAME_BLUETOOTH = "BT:"
        private const val TIMEOUT_MS = 15_000

        /** Timeout (ms) per la query di stato <DLE><ENQ> nel checked block.
         *  La SM-T300i risponde di norma in pochi ms; 2 s sono abbondanti. */
        private const val END_CHECKED_BLOCK_TIMEOUT_MS = 2_000

        /** v1.12: timeout ESTESO del checked block usato nell'architettura a
         *  blocchi autonomi. endCheckedBlock attende che il buffer interno
         *  della stampante si svuoti davvero: con blocchi piccoli (pochi KB)
         *  bastano pochi secondi, ma su documenti fitti/immagini grandi il
         *  firmware può impiegare ~10-20 s a drenare → timeout breve causava
         *  eccezione, fallback a invio diretto SENZA attesa e quindi overflow
         *  + garbage + code troncate. 60 s è l'attesa massima sicura. */
        private const val CHECKED_BLOCK_TIMEOUT_MS = 60_000

        /** Pausa minima fra un blocco autonomo e il successivo quando il
         *  checked block ha confermato lo svuotamento del buffer. */
        private const val INTERBLOCK_GAP_MS = 150L

        /** Avanzamento finale minimo dopo la stampa: ~4 righe vuote
         *  (4 * 32 dot = 128 dot ≈ 16 mm a 203 dpi). FIX v1.8: i feed da
         *  64/96 dot non bastavano perché la SM-T300i trattiene sempre
         *  ~10 mm di carta nel percorso interno: senza avanzamento
         *  sufficiente le ultime righe restano dentro e "mancano" dal
         *  pezzo strappato/tagliato. */
        const val MIN_FEED_DOTS = 128

        /**
         * v1.12: numero di BITMAP (fasce raster) per singolo documento/blocco
         * inviato alla stampante. La SM-T300i ha un buffer interno piccolo e,
         * quando trabocca A META' flusso, perde la sincronia sui byte restanti
         * e stampa garbage per tutto il resto dello scontrino ("parti corrette
         * alternate a caratteri strani"). Spezzando il lavoro in documenti
         * piccoli e autonomi (pochi KB ciascuno), ogni overflow eventuale è
         * limitato al singolo blocco; fra un blocco e l'altro il reset ESC @ +
         * drain ripristinano sempre la sincronia del parser.
         */
        private const val MAX_BLOCKS_PER_DOC = 4

        /**
         * v1.12 FIX RADICE: altezza massima (in dot) di OGNI blocco autonomo
         * inviato alla stampante. 920 dot = 8280 byte di raster (72 byte/riga),
         * appena sotto il buffer firmware (~8-16 KB): nessun burst può mai
         * farlo traboccare → niente code troncate né garbage da desync.
         * Le bitmap alte (testi formattati lunghi, pagine PDF, foto) vengono
         * tagliate in strisce adiacenti inviate come documenti separati.
         */
        private const val MAX_BLOCK_RASTER_HEIGHT = 920

        /** Dimensione dei chunk di invio (byte). FIX v1.10: i chunk devono
         *  essere MULTIPLI ESATTI della dimensione di un record raster
         *  GS v 0 a 576 dot di larghezza: header(8) + 72 byte/riga *
         *  SLICE_HEIGHT(32) = 2312 byte. Con chunk = 2 * 2312 = 4624 ogni
         *  writePort contiene un numero intero di record completi: la
         *  stampante non vede MAI un raster spezzato (era il bug v1.8 →
         *  caratteri illeggibili), ma il burst sul link SPP resta limitato
         *  (era il bug v1.9 → ultimi ~x KB persi / stampe troncate). */
        private const val RASTER_RECORD_BYTES = 8 + 72 * 32   // 2312
        private const val CHUNK_ALIGN = 2 * RASTER_RECORD_BYTES // 4624

        /** Pausa tra i chunk (ms): tempo concesso al buffer firmware (~8 KB)
         *  di drenare durante la stampa termica. */
        private const val CHUNK_PAUSE_MS = 60L

        /** Attesa proporzionale alla fine della trasmissione: anche dopo
         *  l'ultimo byte serve tempo al firmware per stampare ciò che ha in
         *  buffer prima di chiudere il socket. */
        private const val DRAIN_BASE_MS = 800L
        private const val DRAIN_PER_KB_MS = 25L
        private const val DRAIN_MAX_MS = 15_000L

        /** Prefissi MAC (OUI) registrati a Star Micronics. */
        private val STAR_MAC_PREFIXES = listOf(
            "00:11:62", "00:12:F3", "00:15:0E", "1C:B8:57", "34:81:F4", "3C:AB:E6"
        )

        /** Normalizza un MAC: maiuscole, separatore ':' (richiesto da StarIOPort),
         *  spazi/ trattini rimosse. Ritorna null se non è un MAC valido. */
        fun normalizeMac(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val hex = raw.trim().uppercase()
                .replace(":", "").replace("-", "").replace(" ", "")
            if (hex.length != 12 || !hex.all { it in "0123456789ABCDEF" }) return null
            return hex.chunked(2).joinToString(":")
        }
    }

    // ------------------------------------------------------------------
    //  Stato Bluetooth / discovery
    // ------------------------------------------------------------------

    fun isBluetoothEnabled(): Boolean {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter?.isEnabled == true
    }

    fun bluetoothEnableIntent(): Intent =
        Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)

    fun systemBluetoothSettingsIntent(): Intent =
        Intent(Settings.ACTION_BLUETOOTH_SETTINGS)

    /** Dispositivi già associati (paired) sul telefono. */
    @SuppressLint("MissingPermission") // il chiamante ha già richiesto BLUETOOTH_CONNECT
    fun getPairedPrinters(): List<SettingsRepository.PrinterInfo> {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = mgr?.adapter ?: return emptyList()
        if (!adapter.isEnabled) return emptyList()
        return try {
            val paired: Set<android.bluetooth.BluetoothDevice> = adapter.bondedDevices
            paired.mapNotNull { d ->
                val name = try { d.name } catch (_: SecurityException) { null }
                SettingsRepository.PrinterInfo(
                    name = name ?: d.address,
                    macAddress = d.address
                )
            }
                .sortedBy { it.name.lowercase() }
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    /**
     * Ricerca attiva breve tramite StarIOPort.searchPrinter.
     * Richiede BLUETOOTH_SCAN/CONNECT. Nota: l'SDK supporta il filtro per
     * prefisso del nome stampante dopo "BT:" (es. "BT:SM-T300i"); senza
     * prefisso elenca tutti i dispositivi Bluetooth già associati, di cui
     * vengono tenute solo le stampanti Star (prefisso MAC Star Micronics).
     */
    @SuppressLint("MissingPermission")
    suspend fun searchPrinters(timeoutSeconds: Int = 5): List<PortInfo> =
        withContext(Dispatchers.IO) {
            try {
                val all = StarIOPort.searchPrinter(PORT_NAME_BLUETOOTH, context)
                // Filtra per prefissi MAC dei produttori Star Micronics e per
                // nomi contenenti "SM-", "SP-", "TSP", "mC-" (stampanti Star).
                all.filter { pi ->
                    val mac = pi.macAddress.orEmpty().uppercase()
                    val nm = pi.portName.orEmpty() + " " + pi.modelName.orEmpty()
                    STAR_MAC_PREFIXES.any { mac.startsWith(it) } ||
                        listOf("SM-", "SP-", "TSP", "MC-").any { nm.uppercase().contains(it) }
                }
            } catch (_: Throwable) {
                emptyList()
            }
        }

    /**
     * Verifica locale (senza SDK) che il telefono abbia un dispositivo Bluetooth
     * associato con l'indirizzo MAC indicato. Restituisce:
     *  - "bonded"        -> dispositivo presente e associato (può essere solo fuori portata)
     *  - "not-paired"    -> MAC valido ma NON associato sul telefono
     *  - "bt-off"        -> Bluetooth spento
     *  - "invalid-mac"   -> MAC non valido/sconosciuto
     */
    @SuppressLint("MissingPermission")
    fun checkBondState(mac: String): String {
        val norm = normalizeMac(mac) ?: return "invalid-mac"
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = mgr?.adapter ?: return "invalid-mac"
        if (!adapter.isEnabled) return "bt-off"
        return try {
            val dev = adapter.getRemoteDevice(norm)
            if (dev.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED) "bonded" else "not-paired"
        } catch (_: Throwable) {
            "invalid-mac"
        }
    }

    // ------------------------------------------------------------------
    //  Stampa
    // ------------------------------------------------------------------

    /**
     * Stampa una lista di bitmap (larghezza <= 576 px) sulla stampante salvata.
     * Se [withLogo] è true e un logo header è impostato nelle impostazioni,
     * viene aggiunto automaticamente come prima striscia stampata.
     *
     * Non lancia mai eccezioni verso l'alto: ritorna sempre un [PrintResult].
     */
    @SuppressLint("MissingPermission") // closeSocketPool è best-effort su API nascoste
    suspend fun printBitmaps(bitmaps: List<Bitmap>, withLogo: Boolean, feedDots: Int = MIN_FEED_DOTS): PrintResult {
        val printer = SettingsRepository(context).getSavedPrinter()
            ?: return PrintResult.Error("Stampante non configurata: selezionarla nelle impostazioni.", retryable = false)

        if (!isBluetoothEnabled())
            return PrintResult.Error("Bluetooth disattivato: riattivarlo e riprovare.")

        // Normalizzazione MAC (StarIOPort si aspetta AA:BB:CC:DD:EE:FF maiuscolo)
        val mac = normalizeMac(printer.macAddress)
            ?: return PrintResult.Error(
                "Indirizzo MAC della stampante non valido (${printer.macAddress}): riselezionare la stampante dalle impostazioni.",
                retryable = false
            )

        // Diagnosi locale PRIMA di aprire la porta: evita messaggi generici
        // "Failed to open port" e guida l'utente alla causa reale.
        when (checkBondState(mac)) {
            "not-paired" -> return PrintResult.Error(
                "La stampante $mac NON risulta associata a questo telefono. " +
                "Andare in Impostazioni → Bluetooth, associare la SM-T300i " +
                "(tenere premuto il tasto PAIR sul retro della stampante finché il LED lampeggia; PIN 1234 o 0000), " +
                "poi riselezionarla nell'app.",
                retryable = false
            )
            "invalid-mac" -> return PrintResult.Error(
                "Indirizzo MAC non riconosciuto dal sistema Bluetooth (${printer.macAddress}): riselezionare la stampante.",
                retryable = false
            )
            else -> Unit // "bonded": procediamo con l'apertura
        }

        // FIX RADICE v1.6 (caratteri illeggibili persistiti dalla v1.0 alla v1.5):
        // L'analisi binaria dello SDK incluso nell'app (app/libs/starioextension.aar,
        // versione 1.17.1) ha rivelato la causa reale: nel mapping interno
        // StarIoExt.createCommandBuilder(Emulation), la voce "StarPRNT" NON
        // corrisponde alle stampanti termiche portatili. La tabella di dispatch
        // assegna ai valori ordinali:
        //   None->u1, StarPRNT->p1, StarPRNTL->e0, StarLine->d0,
        //   StarGraphic->q1, EscPos->r1, EscPosMobile->v1, StarDotImpact->u1
        // e nelle classi dei builder generati dai sample ufficiali Star
        // (PrintTestSample / SwiftMicronics per SM-S210i, mC-Print3, SM-T300i)
        // "EscPosMobile" è l'emulazione usata per le PORTABLE THERMAL printers
        // (mC-Print/SM-T): sono stampanti ESC/POS-like che NON implementano il
        // set di comandi grafici SF/FS o GS v 0 del dialetto "receipt printer"
        // StarPRNT usato da SP700/TSP650/solette desktop. Inviando flussi
        // builder(StarPRNT) a una T300i, il suo parser ESC/POS interpreta i
        // byte dei comandi grafici StarPRNT come testo nei codepage CP437/
        // ISO8859: da qui ESATTAMENTE "caratteri speciali incomprensibili" +
        // logo corrotto + feed finale ignorato (il comando unit-feed del
        // dialetto sbagliato non è riconosciuto). Le versioni 1.2-1.5 avevano
        // tutte tentato varianti di StarPRNT/StarLine/StarGraphic, mai il
        // dialetto ESC/POS Mobile corretto.
        val emulation = when (printer.emulation.trim()) {
            "StarPRNTL" -> StarIoExt.Emulation.StarPRNTL   // solo SP700/SP712 (ticket)
            else -> StarIoExt.Emulation.EscPosMobile       // dialetto CORRETTO per SM-T300i
        }
        Log.i(TAG, "Emulazione builder: $emulation (salvata: '${printer.emulation}')")

        var port: StarIOPort? = null
        val result = try {
            withContext(Dispatchers.IO) {
                // FIX: una connessione Bluetooth SPP residua (vecchia socket
                // non chiusa bene, o stampante rimasta agganciata a un link
                // precedente) fa fallire lo scambio di comandi con timeout /
                // "offline" ANCHE se il link fisico funziona (LED attivo).
                // Prima di aprire la porta chiudiamo ogni socket SPP ancora
                // aperta verso la stampante e attendiamo il rilascio del link.
                closeStaleSockets(mac)

                Log.i(TAG, "Apertura porta Bluetooth ($PORT_NAME_BLUETOOTH) verso $mac …")
                // Apertura porta Bluetooth verso l'indirizzo MAC salvato.
                // La porta reale usata è sempre PORT_NAME_BLUETOOTH ("BT:"):
                // printer.portName (eventuale valore legacy tipo "Bluetooth;")
                // viene ignorato perché non riconosciuto dall'SDK StarIO.
                port = StarIOPort.getPort(PORT_NAME_BLUETOOTH, mac, TIMEOUT_MS, context)

                // ============================================================
                // FIX RADICE v1.6 — FLUSSO UNICO, DIALETTO CORRETTO
                //
                // La SM-T300i parla il dialetto ESC/POS Mobile (builder
                // EscPosMobile dello SDK Star, usato dai sample ufficiali
                // per le portatili mC-Print/SM-T). I fix v1.2–v1.5 avevano
                // tentato StarLine/StarGraphic/StarPRNT: tutti dialetti NON
                // supportati dalla T300i, quindi i byte dei comandi grafici
                // venivano stampati come caratteri spazzatura. Inoltre la
                // "doppia passata" v1.5 (StarPRNT + fallback EscPos) e il
                // finto handshake di switch-emulazione peggioravano il
                // risultato: l'handshake conteneva "<ESC>P" che in ESC/POS
                // è il comando di avvio print job e mandava in errore di
                // buffer la stampante, e la seconda copia del contenuto
                // veniva stampata come righe di garbage. Ora: flusso unico,
                // nessun handshake, una sola conversione bitmap→raster
                // <GS> v 0 con thresholding Floyd–Steinberg.
                // ============================================================
                // ============================================================
                // v1.12 — ARCHITETTURA A BLOCCHI AUTONOMI
                //
                // I tentativi v1.10/v1.11 di gestire l'overflow del buffer
                // firmware con chunking o con writePort unica hanno sempre
                // prodotto gli stessi due sintomi alternati:
                //  - "mix di righe corrette e caratteri strani": quando il
                //    buffer trabocca A META' documento, il parser ESC/POS
                //    perde la sincronia e interpreta i byte successivi dei
                //    raster come testo nei codepage CP437/ISO8859;
                //  - "ultime parti mancanti": i byte in eccesso rispetto al
                //    buffer vengono semplicemente scartati dal firmware.
                // Entrambi gli effetti crescono con la LUNGHEZZA TOTALE del
                // flusso inviato in un unico beginCheckedBlock/endCheckedBlock.
                //
                // Soluzione definitiva: il lavoro viene spezzato in BLOCCHI
                // piccoli e autonomi (pochi KB ciascuno). Ogni blocco è un
                // documento completo e indipendente:
                //   beginCheckedBlock → [ESC @ reset] → raster del blocco
                //   → endCheckedBlock → drain
                // Il reset ESC @ all'inizio di ogni blocco ri-sincronizza
                // SEMPRE il parser (anche se il blocco precedente avesse
                // subito un overflow, il danno resta confinato a quel blocco);
                // l'attesa dopo endCheckedBlock (che attende il fine-buffer
                // reale della stampante, non un tempo fisso) svuota il buffer
                // prima del blocco successivo, quindi nessun overflow può
                // verificarsi. Il feed finale (taglio) va nell'ULTIMO blocco.
                // ============================================================

                port!!.setEndCheckedBlockTimeoutMillis(CHECKED_BLOCK_TIMEOUT_MS)

                // ============================================================
                // v1.19 — DUE MODALITÀ DI STREAMING (selezionabili in
                // Impostazioni). Il MOTORE di comunicazione (porta BT,
                // checked block, reset ESC @, blocchi autonomi da
                // MAX_BLOCK_RASTER_HEIGHT, feed finale, drain) è IDENTICO
                // alla v1.12/v1.18 funzionante: cambia SOLO il momento in
                // cui le bitmap vengono convertite in raster/comandi.
                //
                //  • "overall"     (Streaming Complessivo, comportamento
                //    v1.18): tutte le bitmap vengono convertite prima
                //    dell'invio. Avvio lento (~20 s su documenti lunghi:
                //    conversione Floyd-Steinberg + slicing + builder su
                //    tutta la mole), ma trasmissione poi ininterrotta.
                //  • "progressive" (Streaming Progressivo, DEFAULT): ogni
                //    blocco viene generato e inviato subito, uno alla
                //    volta. La stampante inizia a stampare dopo la
                //    conversione del PRIMO blocco (< 1-2 s); i blocchi
                //    successivi vengono preparati mentre la stampante
                //    stampa quelli già inviati → nessuna lunga pausa
                //    iniziale.
                // ============================================================
                val streamingMode = SettingsRepository(context).getStreamingMode()
                // v1.20 FIX CRITICO (bug "stampa ripetuta all'infinito"):
                // lo stato del generatore progressivo è un campo dell'istanza.
                // Se una stampa precedente era stata interrotta (activity
                // chiusa, eccezione fuori dal try/finally, job multipli in
                // coda nel PrintService), il nuovo lavoro ripartiva da uno
                // stato parzialmente consumato con bitmap già riciclate:
                // createBitmap su bitmap riciclata lanciava exception a metà
                // ciclo e il framework di stampa ri-accodava il job → stesso
                // contenuto mandato in stampa ripetutamente finché l'app non
                // veniva chiusa. Ogni printBitmaps riparte SEMPRE da zero.
                progressiveState?.mono?.recycle()
                progressiveState = null
                Log.i(TAG, "Modalità streaming: $streamingMode")

                // Lista delle bitmap da stampare: eventuale logo + contenuto.
                val sourceBitmaps = ArrayList<Bitmap>()
                if (withLogo) {
                    SettingsRepository(context).getLogo()?.let { sourceBitmaps.add(it) }
                }
                sourceBitmaps.addAll(bitmaps)
                require(sourceBitmaps.isNotEmpty()) { "Nessuna immagine da stampare" }

                // --- Sequenza dei blocchi da inviare ---
                // overall: tutti i blocchi pre-generati ora (v1.18).
                // progressive: nessun pre-processing; ogni striscia viene
                // tagliata/convertita al volo nel ciclo di invio.
                val blocks: List<Bitmap> = if (streamingMode == "overall") {
                    val all = ArrayList<Bitmap>()
                    for (bmp in sourceBitmaps) all.addAll(sliceBitmapToBlocks(bmp))
                    Log.i(TAG, "Streaming complessivo: ${sourceBitmaps.size} bitmap → ${all.size} blocchi pre-generati")
                    all
                } else {
                    emptyList() // generati on-demand sotto
                }

                // v1.20 GUARD TOTALI sul ciclo di invio: contano i byte e gli
                // iterati del lavoro corrente. Se per qualunque motivo (stato
                // corrotto, eccezione recuperata male, sorgenti riciclate) il
                // ciclo non dovesse esaurire le bitmap, queste guard interrompono
                // comunque l'invio DOPO il contenuto reale, impedendo che lo
                // stesso elemento venga rimandato in stampa ripetutamente
                // (bug segnalato sulla v1.19 con Streaming Progressivo).
                val expectedBytes = if (streamingMode == "overall")
                    blocks.sumOf { it.byteCount / 8 + 64 } + 512L
                else Long.MAX_VALUE
                var loopGuard = 0
                val maxLoopIterations =
                    if (streamingMode == "overall") blocks.size + 2
                    else (sourceBitmaps.sumOf { maxOf(1, it.height) } / MAX_BLOCK_RASTER_HEIGHT) + sourceBitmaps.size + 4

                var anySent = false
                var checkedBlockAvailable = false   // v1.12: true se il checked block ha funzionato almeno una volta
                var totalSentBytes = 0L             // v1.19: byte effettivamente inviati (per drain proporzionale)
                var blockIndex = 0

                // v1.19 FIX / v1.20 RAFFORZATO: lo stato del generatore
                // on-demand è LOCALE al singolo lavoro di stampa, non più un
                // campo condiviso dell'istanza helper. Un campo condiviso è
                // pericoloso quando due lavori partono in parallelo (es. job
                // multipli in coda nel PrintService, o stampa avviata mentre
                // una precedente è ancora viva): si corrompono a vicenda lo
                // slicer e il ciclo non termina più → lo stesso contenuto
                // viene rimandato in stampa ripetutamente finché l'app non
                // viene chiusa. Con lo stato locale ogni lavoro è isolato.
                val progState = ProgressiveSlicer(sourceBitmaps.toMutableList())
                progressiveState = progState // riferimento per il safety-net globale

                try {

                while (true) {
                    val isOverall = streamingMode == "overall"
                    if (isOverall && blockIndex >= blocks.size) break

                    // v1.20 GUARD: numero massimo di iterazioni del ciclo di
                    // invio per questo lavoro. Se superato, il contenuto reale
                    // è già stato inviato tutto → stop (niente ripetizioni).
                    if (++loopGuard > maxLoopIterations) {
                        Log.w(TAG, "Guard iterazioni raggiunta ($loopGuard): fine ciclo.")
                        break
                    }
                    // v1.20 GUARD byte (solo overall): superati i byte attesi,
                    // il documento è completo → stop.
                    if (totalSentBytes > expectedBytes) {
                        Log.w(TAG, "Guard byte raggiunta ($totalSentBytes > $expectedBytes): fine ciclo.")
                        break
                    }

                    // --- Ottieni la bitmap del blocco ---
                    val blockBmp: Bitmap
                    val isLast: Boolean
                    if (isOverall) {
                        blockBmp = blocks[blockIndex]
                        isLast = blockIndex == blocks.lastIndex
                    } else {
                        // Streaming progressivo: estrai la prossima striscia
                        // dalla sorgente corrente, ON-DEMAND. Lo stato è
                        // locale al lavoro (progState): nessun'altra stampa
                        // può corromperlo e viceversa.
                        val next = nextProgressiveSlice(progState)
                        if (next == null) break
                        blockBmp = next.first
                        isLast = next.second
                    }
                    val index = blockIndex
                    blockIndex++

                    // --- Genera il documento del blocco ---
                    val builder = StarIoExt.createCommandBuilder(emulation)
                    builder.beginDocument()
                    // Reset esplicito dello stato: ripulisce il parser da
                    // eventuali byte residui/garbage del blocco precedente o
                    // di sessioni passate (ESC @ nel dialetto ESC/POS).
                    builder.appendInitialization(ICommandBuilder.InitializationType.Command)
                    // Il blocco è già binario e ≤ MAX_BLOCK_RASTER_HEIGHT righe:
                    // un solo record raster, niente chunking (v1.10 tagliava i
                    // record GS v 0 → garbage), niente flusso unico gigante
                    // (v1.9/v1.11 → overflow del buffer → code perse/desync).
                    builder.appendBitmap(blockBmp, false)
                    if (isLast) {
                        // Avanzamento finale (~4 righe vuote, 128 dot ≈ 16 mm):
                        // la T300i trattiene sempre ~10 mm di carta nel percorso
                        // interno; senza questo feed le ultime righe restano
                        // dentro e "mancano" dopo il taglio.
                        builder.appendUnitFeed(feedDots.coerceAtLeast(MIN_FEED_DOTS))
                    }
                    builder.endDocument()
                    val commands = builder.commands
                    require(commands.isNotEmpty()) { "Nessun comando generato" }

                    // DIAGNOSTICA: dump dei primi byte (logcat).
                    if (index == 0) {
                        val n = minOf(32, commands.size)
                        val hex = StringBuilder()
                        for (i in 0 until n) hex.append("%02X ".format(commands[i]))
                        Log.i(TAG, "Comandi[$n/${commands.size} byte]: $hex")
                    }

                    // --- Invio del blocco ---
                    var sent = false
                    var earlyError: PrintResult? = null
                    try {
                        val st = port!!.beginCheckedBlock()
                        if (!st.offline) {
                            port!!.writePort(commands, 0, commands.size)
                            val end = port!!.endCheckedBlock()
                            sent = true
                            checkedBlockAvailable = true
                            Log.i(TAG, "Blocco ${index + 1}: scritti ${commands.size} byte " +
                                    "(checked ok, paper:${end.receiptPaperEmpty} cover:${end.coverOpen})")
                            if (end.receiptPaperEmpty) {
                                earlyError = PrintResult.Error("Carta esaurita: caricare la carta 3\" e riprovare.")
                            } else if (end.coverOpen) {
                                earlyError = PrintResult.Error("Coperchio della stampante aperto.")
                            }
                        } else {
                            Log.w(TAG, "beginCheckedBlock: status offline, invio diretto blocco ${index + 1}")
                        }
                    } catch (cbErr: Throwable) {
                        Log.w(TAG, "Checked block non disponibile (${cbErr.message}): invio diretto blocco ${index + 1}", cbErr)
                    }

                    earlyError?.let { return@withContext it }

                    if (!sent) {
                        // Fallback: invio senza checked block.
                        port!!.writePort(commands, 0, commands.size)
                        sent = true
                        Log.i(TAG, "Blocco ${index + 1}: scritti ${commands.size} byte (invio diretto)")
                    }
                    anySent = anySent || sent
                    totalSentBytes += commands.size

                    // v1.20: fine garantito del lavoro. In streaming
                    // complessivo il blocco marcato isLast è l'ultimo della
                    // lista; in streaming progressivo lo slicer ha già
                    // segnalato il finish (guard nel generatore). Uscire qui
                    // rende IMPOSSIBILE qualunque ripetizione del contenuto.
                    if (isLast) {
                        Log.i(TAG, "Ultimo blocco (${index + 1}) inviato: chiusura ciclo.")
                        break
                    }

                    // --- Drenaggio fra blocchi ---
                    // Se endCheckedBlock ha funzionato, la stampante ha già
                    // segnalato buffer scarico: basta una breve pausa. Altrimenti
                    // attendiamo proporzionalmente alla mole del blocco.
                    val gapMs = if (sent && checkedBlockAvailable) {
                        INTERBLOCK_GAP_MS
                    } else {
                        (DRAIN_BASE_MS + commands.size / 1024L * DRAIN_PER_KB_MS)
                            .coerceAtMost(DRAIN_MAX_MS)
                    }
                    if (!isLast) {
                        try { Thread.sleep(gapMs) } catch (_: InterruptedException) { /* ignore */ }
                    }
                }

                require(anySent) { "Nessun blocco inviato" }

                // Attesa finale proporzionale prima di releasePort(): il
                // socket SPP viene chiuso solo quando il firmware ha finito
                // di stampare ciò che ha in buffer.
                // v1.19: basata sui byte REALMENTE inviati (funziona sia con
                // blocchi pre-generati sia con lo streaming on-demand).
                val drainMs = if (checkedBlockAvailable) INTERBLOCK_GAP_MS else {
                    (DRAIN_BASE_MS + totalSentBytes / 1024L * DRAIN_PER_KB_MS).coerceAtMost(DRAIN_MAX_MS)
                }
                Log.i(TAG, "Drain pre-chiusura: ${drainMs} ms")
                try { Thread.sleep(drainMs) } catch (_: InterruptedException) { /* ignore */ }

                PrintResult.Success
                } finally {
                    // v1.19: rilascia sempre lo stato dello streaming on-demand
                    progressiveState?.mono?.recycle()
                    progressiveState = null
                }
            }
            PrintResult.Success
        } catch (e: SecurityException) {
            PrintResult.Error("Permesso Bluetooth negato (BLUETOOTH_CONNECT/SCAN).")
        } catch (e: StarIOPortException) {
            classifyPortException(e)
        } catch (t: Throwable) {
            PrintResult.Error("Errore di comunicazione StarPRNT: ${t.message ?: t.javaClass.simpleName}")
        }
        // releasePort può lanciare StarIOPortException se la porta è già chiusa:
        // va fuori dal blocco try/catch principale per non sovrascrivere il risultato.
        try {
            port?.let { StarIOPort.releasePort(it) }
        } catch (_: Throwable) { /* ignore */ }
        // v1.19 SAFETY NET: in qualunque percorso d'uscita (eccezioni incluse)
        // lo stato del generatore progressivo viene azzerato, così una stampa
        // successiva non riusa MAI bitmap già riciclate (causa di stampe
        // vuote/garbage dopo un errore).
        progressiveState = null
        return result
    }

    /** Scontrino di test formattato a 576 dot con eventuale logo header. */
    suspend fun printTestTicket(): PrintResult {
        val repo = SettingsRepository(context)
        val printer = repo.getSavedPrinter()
            ?: return PrintResult.Error("Stampante non configurata: selezionarla nelle impostazioni.", retryable = false)
        val ticket = PrintFormatter.renderTestTicket(repo.getLogo(), printer.name)
            ?: return PrintResult.Error("Impossibile generare lo scontrino di test.")
        val result = printBitmaps(listOf(ticket), withLogo = false) // logo già incluso nel ticket
        ticket.recycle()
        return result
    }

    // ------------------------------------------------------------------
    //  Interni
    // ------------------------------------------------------------------

    /**
     * Chiude eventuali socket Bluetooth SPP ancora aperte verso la stampante
     * (connessioni residue di stampe precedenti non rilasciate bene). Una
     * socket "fantasma" fa fallire beginCheckedBlock/writePort con timeout o
     * status "offline" anche quando il link fisico e' attivo (LED acceso).
     * Best-effort: non lancia mai eccezioni.
     */
    @SuppressLint("MissingPermission")
    private fun closeStaleSockets(mac: String) {
        try {
            val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = mgr?.adapter ?: return
            if (!adapter.isEnabled) return
            val dev = adapter.getRemoteDevice(mac)
            // Reflective closeSocket(): API nascosta usata dalle stesse app
            // Star/other-print per liberare il canale SPP prima di riaprirlo.
            try {
                val m = dev.javaClass.getMethod("closeSocketPool")
                m.invoke(dev)
                Log.d(TAG, "closeSocketPool() invocato verso $mac")
            } catch (_: Throwable) { /* non disponibile su questo ROM */ }
            // Breve attesa per permettere al link ACL di stabilizzarsi
            Thread.sleep(250)
        } catch (_: Throwable) { /* best effort */ }
    }

    /**
     * v1.12 — Conversione bitmap → raster b/n con thresholding Floyd–Steinberg,
     * SUDDIVISA IN BLOCCHI AUTONOMI di al massimo [MAX_BLOCK_RASTER_HEIGHT]
     * righe ciascuno.
     *
     * FIX RADICE del regression "mix di righe corrette e caratteri strani" +
     * "ultime parti mancanti" (v1.10/v1.11): la SM-T300i ha un buffer interno
     * piccolo (~8 KB). Quando un flusso lungo lo fa traboccare A META', il
     * parser ESC/POS perde la sincronia e stampa garbage da lì in poi; i byte
     * in eccesso vengono semplicemente scartati → coda della stampa persa.
     * Entrambi gli effetti crescono con l'altezza totale del documento.
     *
     * Soluzione: ogni bitmap viene tagliata in strisce indipendenti da ~46 cm
     * (920 dot = 8280 byte di raster). StarPrinterHelper invia ogni striscia
     * come DOCUMENTO separato (reset ESC @ + checked block + attesa fine
     * buffer reali), quindi:
     *  - nessun burst supera mai il buffer firmware (niente code troncate);
     *  - anche in caso di overflow anomalo, il reset del blocco successivo
     *    ri-sincronizza sempre il parser (niente garbage propagato);
     *  - le strisce sono adiacenti (feed tra i blocchi = 0) quindi la stampa
     *    continua è visivamente identica a un unico documento.
     */
    private fun sliceBitmapToBlocks(src: Bitmap): List<Bitmap> {
        val scaled = ImageScale.fitWidth(src, PrintFormatter.WIDTH)
        val w = scaled.width
        val h = scaled.height
        val mono = toMonochromeFloyd(scaled, w, h)
        if (scaled !== src && scaled !== mono) scaled.recycle()

        val blocks = ArrayList<Bitmap>()
        var y = 0
        while (y < h) {
            val blockH = minOf(MAX_BLOCK_RASTER_HEIGHT, h - y)
            blocks.add(Bitmap.createBitmap(mono, 0, y, w, blockH))
            y += blockH
        }
        mono.recycle()
        return blocks.ifEmpty { listOf(Bitmap.createBitmap(w, 1, Bitmap.Config.ARGB_8888)) }
    }

    // ------------------------------------------------------------------
    // v1.19 — Streaming progressivo (stato on-demand per printBitmaps)
    // ------------------------------------------------------------------

    /** Stato del generatore di strisce per lo streaming progressivo: le
     *  bitmap sorgente vengono scalate/convertite UNA alla volta e solo al
     *  momento dell'invio della prima striscia; ogni striscia è identica a
     *  quelle prodotte da [sliceBitmapToBlocks] (v1.12), quindi il flusso
     *  di byte inviato alla stampante NON cambia.
     *  v1.20: la lista sorgente viene copiata (snapshot) così che un
     *  eventuale recycle esterno delle bitmap non possa invalidare uno
     *  slicer in corso. */
    private class ProgressiveSlicer(val sourceBitmaps: List<Bitmap>) {
        var srcIndex = 0
        var scaled: Bitmap? = null      // bitmap sorgente scalata a 576 px
        var mono: Bitmap? = null        // conversione b/n Floyd-Steinberg
        var y = 0                       // prossima riga da estrarre
        var finished = false            // v1.20: guard anti-ripetizione
    }

    /** v1.20: usato SOLO come riferimento per il safety-net globale
     *  (releasePort / eccezioni fuori dal try). Lo stato operativo dello
     *  slicer è locale a ogni printBitmaps: mai condiviso fra lavori. */
    private var progressiveState: ProgressiveSlicer? = null

    /**
     * Restituisce la prossima striscia (≤ MAX_BLOCK_RASTER_HEIGHT righe)
     * unitamente al flag "è l'ultima striscia dell'intero documento".
     * Ritorna null quando tutte le bitmap sorgente sono esaurite o lo
     * slicer è già stato completato (guard v1.20: garantisce che il ciclo
     * di invio TERMINI sempre, impedendo ripetizioni infinite).
     */
    private fun nextProgressiveSlice(st: ProgressiveSlicer): Pair<Bitmap, Boolean>? {
        if (st.finished) return null

        // Se non c'è una conversione in corso, passiamo alla prossima bitmap
        // sorgente (scalata + monochrome ON-DEMAND, mai tutta la mole insieme).
        if (st.mono == null) {
            while (st.srcIndex < st.sourceBitmaps.size) {
                val src = st.sourceBitmaps[st.srcIndex]
                if (src.isRecycled) { st.srcIndex++; continue }
                val scaledBmp = ImageScale.fitWidth(src, PrintFormatter.WIDTH)
                val monoBmp = toMonochromeFloyd(scaledBmp, scaledBmp.width, scaledBmp.height)
                if (scaledBmp !== src && scaledBmp !== monoBmp) scaledBmp.recycle()
                st.scaled?.recycle()
                st.scaled = null
                st.mono = monoBmp
                st.y = 0
                break // elabora subito questa bitmap
            }
            if (st.mono == null) { st.finished = true; return null }
        }

        val mono = st.mono!!
        val w = mono.width
        val h = mono.height
        if (st.y >= h || mono.isRecycled) {
            // Bitmap corrente esaurita: chiudila e passa alla successiva.
            if (!mono.isRecycled) mono.recycle()
            st.mono = null
            st.srcIndex++
            return nextProgressiveSlice(st)
        }

        val blockH = minOf(MAX_BLOCK_RASTER_HEIGHT, h - st.y)
        val slice = Bitmap.createBitmap(mono, 0, st.y, w, blockH)
        st.y += blockH

        val isLast = st.y >= h && st.srcIndex == st.sourceBitmaps.lastIndex
        if (isLast) {
            // Documento completato: rilascia lo stato e SEGNA IL FINISH
            // (v1.20: qualunque chiamata successiva ritorna null → il ciclo
            // di stampa termina garantito, nessuna ripetizione).
            st.mono?.recycle()
            st.mono = null
            st.finished = true
        } else if (st.y >= h) {
            mono.recycle()
            st.mono = null
            st.srcIndex++
        }
        return slice to isLast
    }

    /**
     * v1.10 (obsoleta, non più usata) — Invio a chunk ALLINEATI ai record raster.
     * Rimossa dal flusso di stampa in v1.12: spezzava comunque i record quando
     * il builder emetteva raster di altezze variabili (ultima fascia di una
     * bitmap), causando il garbage. Mantenuta solo per riferimento storico.
     */
    @Suppress("unused")
    private fun writeAligned(port: StarIOPort, commands: ByteArray) {
        // v1.10b: NON serve localizzare i marcatori raster GS v 0 — il
        // builder EscPosMobile può emettere anche altri tipi di record.
        // L'ALLINEAMENTO è garantito alla fonte: appendBitmapSliced invia
        // ogni bitmap come sequenza esatta di record da RASTER_RECORD_BYTES
        // (2312 byte), quindi spezzando il flusso in multipli di CHUNK_ALIGN
        // a partire dall'inizio ogni chunk contiene un numero intero di
        // record completi (l'header documento iniziale è inglobato nel
        // primo chunk senza mai separare header-dati di un raster).
        val len = commands.size
        var off = 0
        while (off < len) {
            val n = minOf(CHUNK_ALIGN, len - off)
            port.writePort(commands, off, n)
            off += n
            if (off < len) {
                try { Thread.sleep(CHUNK_PAUSE_MS) } catch (_: InterruptedException) { /* ignore */ }
            }
        }
    }

    /** Thresholding error-diffusion Floyd–Steinberg: output nitido su termica. */
    private fun toMonochromeFloyd(src: Bitmap, w: Int, h: Int): Bitmap {
        val gray = FloatArray(w * h)
        val px = IntArray(w)
        for (y in 0 until h) {
            src.getPixels(px, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val c = px[x]
                gray[y * w + x] = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000f
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val g = gray[y * w + x]
                val black = g < 128f
                row[x] = if (black) Color.BLACK else Color.WHITE
                val err = g - (if (black) 0f else 255f)
                if (x + 1 < w) gray[y * w + x + 1] += err * 7f / 16f
                if (y + 1 < h) {
                    if (x > 0) gray[(y + 1) * w + x - 1] += err * 3f / 16f
                    gray[(y + 1) * w + x] += err * 5f / 16f
                    if (x + 1 < w) gray[(y + 1) * w + x + 1] += err * 1f / 16f
                }
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        return out
    }

    private fun classifyPortException(e: StarIOPortException): PrintResult {
        val msg = e.message.orEmpty().lowercase()
        Log.e(TAG, "StarIOPortException: ${e.message}", e)
        return when {
            msg.contains("no paper") || (msg.contains("paper") && !msg.contains("open port")) ->
                PrintResult.Error("Carta esaurita: caricare la carta 3\" e riprovare.")
            msg.contains("cover") ->
                PrintResult.Error("Coperchio della stampante aperto.")
            // Il messaggio generico dell'SDK è proprio "Failed to open port":
            // lo traduciamo in una diagnosi azionabile per l'utente.
            msg.contains("open port") ->
                PrintResult.Error(
                    "Impossibile aprire la porta Bluetooth con la stampante salvata. Cause tipiche:\n" +
                    "• SM-T300i spenta o fuori portata\n" +
                    "• Stampante NON associata (Impostazioni → Bluetooth: tenere premuto il tasto PAIR sul retro della SM-T300i finché il LED lampeggia, PIN 1234 o 0000)\n" +
                    "• Associazione presente ma corrotta: \"Dissocia\" la SM-T300i nelle impostazioni Bluetooth, ri-associala e riselezionala nell'app\n" +
                    "• La stampante è collegata a un altro smartphone/tablet (accetta una sola connessione)"
                )
            msg.contains("offline") || msg.contains("cannot open") || msg.contains("connection") ||
            msg.contains("connect") || msg.contains("timeout") || msg.contains("timed out") ->
                PrintResult.Error("Stampante offline / spenta / fuori portata Bluetooth (connessione fallita).")
            msg.contains("permission") ->
                PrintResult.Error("Permesso Bluetooth negato.")
            else ->
                PrintResult.Error("Errore StarPRNT: ${e.message ?: "comunicazione fallita"}")
        }
    }
}

@Suppress("unused")
private const val SLICE_HEIGHT = 32    // (v1.9, non piu usata in v1.12: i blocchi autonomi hanno altezza MAX_BLOCK_RASTER_HEIGHT)
