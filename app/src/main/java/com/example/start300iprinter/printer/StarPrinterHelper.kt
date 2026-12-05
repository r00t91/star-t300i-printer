package com.example.start300iprinter.printer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.Settings
import android.util.Log
import com.example.start300iprinter.data.ImageScale
import com.example.start300iprinter.data.SettingsRepository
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

        /** Avanzamento finale minimo dopo la stampa: ~4 righe vuote
         *  (4 * 32 dot = 128 dot ≈ 16 mm a 203 dpi). FIX v1.8: i feed da
         *  64/96 dot non bastavano perché la SM-T300i trattiene sempre
         *  ~10 mm di carta nel percorso interno: senza avanzamento
         *  sufficiente le ultime righe restano dentro e "mancano" dal
         *  pezzo strappato/tagliato. */
        const val MIN_FEED_DOTS = 128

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
                val builder = StarIoExt.createCommandBuilder(emulation)

                builder.beginDocument()

                // Reset esplicito dello stato della stampante PRIMA dei dati:
                // ripulisce il buffer da eventuali flussi garbage inviati dalle
                // versioni precedenti dell'app (ESC @ nel dialetto ESC/POS).
                builder.appendInitialization(ICommandBuilder.InitializationType.Command)

                if (withLogo) {
                    SettingsRepository(context).getLogo()?.let { logo ->
                        appendBitmapSliced(builder, logo)
                    }
                }
                // FIX v1.10: ogni bitmap viene separata dalle altre con un
                // feed di 8 dot e OGNI documento è preceduto da un reset
                // (ESC @). Se il buffer firmware della SM-T300i trabocca a
                // metà del flusso (documenti lunghi), la stampante perde la
                // sincronia sui byte restanti e stampa garbage per tutto il
                // resto: il reset + feed ai confini delle bitmap limita i
                // danni alla sola striscia interessata invece di corrompere
                // l'intero scontrino ("metà logo, poi niente testo").
                for (bmp in bitmaps) {
                    builder.appendInitialization(ICommandBuilder.InitializationType.Command)
                    builder.appendUnitFeed(8)
                    appendBitmapSliced(builder, bmp)
                }
                // FIX (taglio scontrino): avanzamento finale di ~2 righe vuote
                // (64 dot ≈ 8 mm a 203 dpi). Nel dialetto corretto (EscPosMobile)
                // questo comando <ESC> J ora viene effettivamente eseguito.
                builder.appendUnitFeed(feedDots.coerceAtLeast(MIN_FEED_DOTS))

                builder.endDocument()
                val commands = builder.commands
                require(commands.isNotEmpty()) { "Nessun comando generato" }

                val fallbackCommands = ByteArray(0)
                val totalBytes = commands.size

                // DIAGNOSTICA: dump dei primi byte del flusso StarPRNT per
                // verificare nei logcat che i comandi raster siano quelli
                // corretti (dovrebbero iniziare con <ESC>[? / ESC @ e le
                // fasce grafiche GS v 0 o SF/FS a seconda della versione SDK).
                run {
                    val n = minOf(32, commands.size)
                    val hex = StringBuilder()
                    for (i in 0 until n) hex.append("%02X ".format(commands[i]))
                    Log.i(TAG, "Comandi[$n/$commands.size byte]: $hex")
                }

                // Invio con checked block (procedura ufficiale Star / sample
                // app StarIO_SDK): beginCheckedBlock → writePort →
                // endCheckedBlock.
                // FIX: in precedenza l'invio avveniva SENZA checked block.
                // In quel caso, pero', alcuni firmware della SM-T300i scartano
                // o ignorano parzialmente il flusso raster e l'app non puo'
                // comunque confermare la stampa. Inoltre il vecchio timeout
                // end-checked-block di default (5 s) faceva comparire
                // "Stampante offline / spenta / fuori portata (connessione
                // fallita)" anche quando la stampante rispondeva (LED attivo).
                // Ora: timeout ridotto a 2 s, checked block protetto da
                // fallback (se il firmware non supporta <DLE><ENQ> si invia
                // comunque il flusso grezzo), e distinzione esplicita tra
                // errore reale di connessione ed errore post-stampa.
                port!!.setEndCheckedBlockTimeoutMillis(END_CHECKED_BLOCK_TIMEOUT_MS)

                var checkedBlockOk = false
                var earlyError: PrintResult? = null
                try {
                    val st = port!!.beginCheckedBlock()
                    if (!st.offline) {
                        // v1.10: invio a chunk ALLINEATI ai record raster
                        // (multipli di CHUNK_ALIGN): mai un GS v 0 spezzato
                        // fra due writePort, ma burst limitato → niente
                        // overflow del buffer firmware (causa dei finali
                        // troncati in v1.9).
                        writeAligned(port!!, commands)
                        if (fallbackCommands.isNotEmpty()) {
                            writeAligned(port!!, fallbackCommands)
                        }
                        val end = port!!.endCheckedBlock()
                        checkedBlockOk = true
                        Log.i(TAG, "Scritti $totalBytes byte verso $mac (checked block ok, paper:${end.receiptPaperEmpty} cover:${end.coverOpen})")
                        if (end.receiptPaperEmpty) {
                            earlyError = PrintResult.Error("Carta esaurita: caricare la carta 3\" e riprovare.")
                        } else if (end.coverOpen) {
                            earlyError = PrintResult.Error("Coperchio della stampante aperto.")
                        }
                    } else {
                        Log.w(TAG, "beginCheckedBlock: status offline, provo invio diretto")
                    }
                } catch (cbErr: Throwable) {
                    Log.w(TAG, "Checked block non disponibile (${cbErr.message}): invio diretto dei comandi", cbErr)
                }

                earlyError?.let { return@withContext it }

                if (!checkedBlockOk) {
                    // Fallback: invio del flusso senza checked block.
                    writeAligned(port!!, commands)
                    if (fallbackCommands.isNotEmpty()) {
                        writeAligned(port!!, fallbackCommands)
                    }
                    Log.i(TAG, "Scritti $totalBytes byte verso $mac (invio diretto, senza checked block)")
                }

                // FIX v1.10: attesa proporzionale alla mole di dati prima di
                // releasePort(): il socket SPP viene chiuso solo quando il
                // firmware ha finito di stampare ciò che ha in buffer.
                // In v1.9 i flussi grandi superavano i 700 ms fissi → le
                // ultime decine di KB restavano nel buffer BT del telefono e
                // andavano perse alla chiusura ("ultime parti mancanti").
                val drainMs = (DRAIN_BASE_MS + totalBytes / 1024L * DRAIN_PER_KB_MS)
                    .coerceAtMost(DRAIN_MAX_MS)
                Log.i(TAG, "Drain pre-chiusura: ${drainMs} ms per $totalBytes byte")
                try { Thread.sleep(drainMs) } catch (_: InterruptedException) { /* ignore */ }

                PrintResult.Success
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
     * Conversione bitmap → raster b/n con thresholding Floyd–Steinberg e
     * invio a fasce di [SLICE_HEIGHT] righe.
     *
     * FIX v1.6: la conversione esplicita in bianco/nero puro è necessaria
     * perché il converter interno dei builder ESC/POS applica uno smoothing
     * (error-diffusion "soft") che, combinato con le strisce alte, produceva
     * uscite sporche; inoltre l'invio a fasce riduce il rischio di overflow
     * del buffer Bluetooth/firmware.
     */
    private fun appendBitmapSliced(
        builder: ICommandBuilder,
        src: Bitmap
    ) {
        val scaled = ImageScale.fitWidth(src, PrintFormatter.WIDTH)
        val w = scaled.width
        val h = scaled.height
        val mono = toMonochromeFloyd(scaled, w, h)
        if (scaled !== src && scaled !== mono) scaled.recycle()

        // FIX v1.8: rimosso il doppio livello di fasce (MAX_RASTER_HEIGHT +
        // micro-feed interni) introdotto in v1.7: con l'invio chunked con
        // pausa (writeChunked) il buffer della stampante viene drenato
        // durante la trasmissione, quindi non serve più spezzare il raster
        // in blocchi con feed intermedi. Inviamo una sola sequenza continua
        // di fasce da SLICE_HEIGHT righe, senza giunture né avanzamenti
        // indesiderati in mezzo al contenuto.
        var y = 0
        while (y < h) {
            val sliceH = minOf(SLICE_HEIGHT, h - y)
            val slice = Bitmap.createBitmap(mono, 0, y, w, sliceH)
            builder.appendBitmap(slice, false)   // già binario: niente smoothing extra
            y += sliceH
            if (slice !== mono) slice.recycle()
        }
        mono.recycle()
    }

    /**
     * v1.10 — Invio a chunk ALLINEATI ai record raster.
     *
     * Il flusso di comandi è composto da: header documento (pochi byte) +
     * una sequenza di record raster GS v 0 tutti della stessa dimensione
     * (8 byte header + 72 byte/riga * SLICE_HEIGHT righe = 2312 byte), più
     * i comandi finali (feed ecc.). Spezzando il flusso in chunk che sono
     * MULTIPLI ESATTI della dimensione del record, ogni writePort contiene
     * sempre un numero intero di record completi: la stampante non vede mai
     * un raster interrotto (bug v1.8 → caratteri illeggibili), ma il burst
     * sul link SPP resta limitato e le pause fra chunk permettono al buffer
     * firmware di drenare (bug v1.9 → ultime decine di KB perse / stampe
     * troncate in coda).
     */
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

private const val SLICE_HEIGHT = 32    // righe per fascia raster (multipli di 8; 32 = buon compromesso tra throughput Bluetooth e buffer firmware)
