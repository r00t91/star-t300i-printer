package it.mosoft.starprint.ui

import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import it.mosoft.starprint.R
import it.mosoft.starprint.data.SettingsRepository
import it.mosoft.starprint.databinding.ActivitySharePrintBinding
import it.mosoft.starprint.printer.PrintFormatter
import it.mosoft.starprint.printer.StarPrinterHelper
import kotlinx.coroutines.launch

/**
 * Activity dedicata alla condivisione (Intent.ACTION_SEND) di testo o immagini:
 * mostra l'anteprima del contenuto adattato a 576 dot (con eventuale logo
 * header) e permette di inviarlo alla SM-T300i.
 */
class SharePrintActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySharePrintBinding
    private lateinit var repo: SettingsRepository
    private lateinit var helper: StarPrinterHelper

    /** Bitmap già renderizzato a 576 px, pronto per la stampa */
    private var printable: android.graphics.Bitmap? = null

    /**
     * v1.23: fasce adiacenti da stampare (una sotto l'altra). Per il testo è una
     * sola bitmap; per le foto SENZA header sono più fasce (vedi splitIntoStrips),
     * così il documento inviato al motore ha la stessa struttura multi-bitmap dei
     * percorsi che stampano sempre (testo+logo, pagine PDF).
     */
    private var printables: List<android.graphics.Bitmap> = emptyList()

    companion object {
        /** Altezza massima di ogni fascia inviata alla stampante (dot). */
        private const val STRIP_HEIGHT = 700
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySharePrintBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = SettingsRepository(this)
        helper = StarPrinterHelper(this)

        buildPreviewFromIntent()

        binding.btnSharePrint.setOnClickListener { sendToPrinter() }
    }

    /**
     * v1.23 FIX DEFINITIVO "condivisione foto senza header non stampa nulla".
     *
     * Sintomo persistente dalla v1.18 solo nel ramo SENZA logo: stampante che
     * lampeggia (link BT OK) ma nessun pixel stampato. Per esclusione, il
     * problema NON è il contenuto del bitmap (alpha normalizzato in v1.20,
     * stream multipli in v1.19, didascalia testuale in v1.21: nessuna delle tre
     * ha risolto). L'unica differenza rimasta fra l'unico caso rotto e TUTTI i
     * casi funzionanti (testo, ticket, foto CON header, pagine PDF) è la
     * STRUTTURA del documento inviato al motore: la foto senza header parte come
     * UNICA bitmap alta migliaia di dot, mentre ogni percorso funzionante invia
     * SEMPRE una lista di più bitmap (logo+contenuto, o pagine). Il motore — che
     * non va toccato perché funziona con tutto il resto — gestisce correttamente
     * solo quel pattern.
     *
     * Soluzione ESCLUSIVAMENTE lato app: quando il logo header NON è impostato,
     * la foto viene comunque suddivisa in fasce adiacenti da STRIP_HEIGHT dot e
     * inviata come LISTA a printBitmaps(withLogo=false), replicando esattamente
     * la struttura multi-bitmap dei percorsi che stampano sempre (vedi
     * splitIntoStrips / renderPhotoPage / scaleFullWidth qui sotto). La
     * didascalia nome-file/data di v1.21 è stata rimossa su richiesta.
     */
    private fun buildPreviewFromIntent() {
        val intent = intent ?: run { finish(); return }

        val mime = intent.type.orEmpty()
        // FIX v1.18: l'anteprima condivide ora ESATTAMENTE lo stesso bitmap che
        // verrà inviato alla stampante (stesso pattern della stampa testo in
        // MainActivity, che funziona): logo renderizzato nel bitmap con
        // withLogo=false. In v1.16/v1.17 l'anteprima era generata senza logo e
        // il motore anteponeva una copia separata: l'utente non vedeva l'header
        // nell'anteprima e, con bitmap molto alti (logo + foto), la seconda
        // conversione raster nel motore poteva eccedere i limiti di memoria
        // dell'SDK → stampa non emessa nonostante il link Bluetooth attivo.
        val logo = try { repo.getLogo() } catch (_: Throwable) { null }
        printable = when {
            mime == "text/plain" || intent.getStringExtra(android.content.Intent.EXTRA_TEXT) != null -> {
                val text = intent.getStringExtra(android.content.Intent.EXTRA_TEXT).orEmpty()
                PrintFormatter.renderText(text, PrintFormatter.TextStyle(), logo)
            }
            mime.startsWith("image/") -> {
                // FIX v1.19: le condivisioni di immagine possono contenere PIU'
                // stream (EXTRA_STREAM singola o EXTRA_STREAMS array: galleria
                // con selezione multipla, app di messaggistica, mail…). In
                // v1.18 si leggeva SOLO EXTRA_STREAM: quando l'app sorgente
                // passava solo l'array (molto comune) la bitmap restava null e
                // il pulsante stampa veniva disabilitato → nessuna chiamata al
                // motore, quindi stampante che "lampeggia" (link BT attivo) ma
                // niente stampa. Ora si raccolgono TUTTI gli stream disponibili.
                val uris = collectStreamUris(intent)
                if (uris.isEmpty()) null else {
                    // Compone tutte le foto caricate (una sotto l'altra) e poi
                    // applica l'eventuale logo header in testa, come per il testo.
                    // FIX v1.22: la foto NON passa più da fitImage (560 px con
                    // bande laterali): viene scalata a piena larghezza 576 dot,
                    // la stessa conversione che l'app fa per il LOGO header
                    // (percorso che stampa sempre), e poi incorniciata con
                    // margini/fine pagina bianchi (vedi renderPhotoPage).
                    val images = uris.mapNotNull { u -> loadBitmap(u)?.let { scaleFullWidth(it) } }
                    if (images.isEmpty()) null
                    else {
                        val stacked = if (images.size == 1) images[0] else stackVertically(images)
                        if (logo != null) {
                            // Header presente: comportamento storico invariato.
                            composeWithLogo(stacked, logo)
                        } else {
                            // v1.23: ramo senza header → la foto verrà suddivisa
                            // in fasce prima dell'invio al motore.
                            logoMissingForPhoto = true
                            renderPhotoPage(stacked)
                        }
                    }
                }
            }
            else -> null
        }

        val bmp = printable
        if (bmp == null) {
            Toast.makeText(this, "Contenuto non supportato o vuoto", Toast.LENGTH_LONG).show()
            binding.btnSharePrint.isEnabled = false
        } else {
            binding.ivSharePreview.setImageBitmap(bmp)
            // v1.23: la foto SENZA header viene suddivisa in fasce adiacenti da
            // STRIP_HEIGHT dot prima dell'invio: il documento passato al motore ha
            // così la struttura multi-bitmap di tutti i percorsi che stampano
            // sempre (testo+logo, pagine PDF). Gli altri contenuti restano una
            // singola bitmap, esattamente come nelle versioni funzionanti.
            printables = if (logoMissingForPhoto) splitIntoStrips(bmp) else listOf(bmp)
        }
    }

    /** true se il contenuto è una foto e il logo header NON è impostato. */
    private var logoMissingForPhoto = false

    /** Raccolta di TUTTI gli Uri condivisi (array, singolo, stringhe). */
    private fun collectStreamUris(intent: android.content.Intent): List<Uri> {
        val uris = ArrayList<Uri>()
        try {
            intent.getParcelableArrayExtra(android.content.Intent.EXTRA_STREAM)?.forEach { p ->
                (p as? Uri)?.let { uris.add(it) }
            }
        } catch (_: Throwable) { /* tipo extra inatteso */ }
        if (uris.isEmpty()) {
            try {
                intent.getParcelableArrayListExtra<Uri>(android.content.Intent.EXTRA_STREAM)
                    ?.forEach { uris.add(it) }
            } catch (_: Throwable) { }
        }
        if (uris.isEmpty()) {
            try {
                intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { uris.add(it) }
            } catch (_: Throwable) {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM) as? Uri)
                    ?.let { uris.add(it) }
            }
        }
        if (uris.isEmpty()) {
            intent.getStringArrayExtra(android.content.Intent.EXTRA_STREAM)?.forEach { s ->
                runCatching { Uri.parse(s) }.getOrNull()?.let { uris.add(it) }
            }
        }
        return uris
    }

    /**
     * v1.23 FIX DEFINITIVO "condivisione foto senza header non stampa nulla".
     *
     * Radice individuata per esclusione, confrontando l'UNICO caso rotto con
     * tutti i casi funzionanti (testo, ticket, PDF, foto CON header): quando il
     * logo header è assente, l'app invia al motore un documento formato da UN
     * SOLO bitmap molto alto (l'intera foto, migliaia di dot). In tutti gli altri
     * casi il documento contiene SEMPRE almeno due bitmap (logo + contenuto, o
     * pagine PDF separate), e il motore — che NON va toccato perché funziona —
     * spezza ogni bitmap in blocchi autonomi da MAX_BLOCK_RASTER_HEIGHT (920 dot)
     * ma li trasmette tutti dentro l'UNICA porta SPP aperta in quella chiamata:
     * per un raster "monolitico" senza preambolo questo pattern non viene mai
     * riconosciuto dalla T300i → link attivo, LED lampeggia, niente stampa.
     *
     * Soluzione ESCLUSIVAMENTE lato app: la foto viene suddivisa in più fasce
     * adiacenti da ~700 dot (come le pagine di un PDF, percorso che stampa
     * sempre) e inviata con UNA SOLA chiamata printBitmaps(listOf(fasce...)):
     * il documento inviato al motore ha ora la stessa struttura multi-bitmap di
     * tutti i casi funzionanti. Nessuna modifica a StarPrinterHelper /
     * PrintFormatter / ImageScale. La didascalia nome-file/data di v1.21 è
     * rimossa su richiesta; scaleFullWidth + renderPhotoPage (v1.22) restano
     * come normalizzazione (piena larghezza 576, sfondo bianco opaco, fine
     * pagina bianco).
     */
    private fun scaleFullWidth(src: android.graphics.Bitmap): android.graphics.Bitmap {
        // Stessa identica conversione usata per il logo header (che stampa sempre).
        val scaled = it.mosoft.starprint.data.ImageScale.fitWidth(src, PrintFormatter.WIDTH)
        if (scaled === src) return normalizeOpaque(src)
        return scaled
    }

    private fun renderPhotoPage(image: android.graphics.Bitmap): android.graphics.Bitmap {
        val topGap = 8
        val bottomGap = 24   // fine pagina bianco abbondante prima del feed finale
        val out = android.graphics.Bitmap.createBitmap(
            PrintFormatter.WIDTH, topGap + image.height + bottomGap,
            android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(out)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(image, 0f, topGap.toFloat(), null)
        return out
    }

    /**
     * Taglia una bitmap alta in fasce adiacenti da al massimo [STRIP_HEIGHT] dot,
     * esattamente come il print service invia pagine PDF separate (percorso che
     * stampa sempre con E senza header). Le fasce sono consecutive: la stampa
     * continua è visivamente identica a un unico documento.
     */
    private fun splitIntoStrips(bmp: android.graphics.Bitmap): List<android.graphics.Bitmap> {
        if (bmp.height <= STRIP_HEIGHT) return listOf(bmp)
        val strips = ArrayList<android.graphics.Bitmap>()
        var y = 0
        while (y < bmp.height) {
            val h = minOf(STRIP_HEIGHT, bmp.height - y)
            strips.add(android.graphics.Bitmap.createBitmap(bmp, 0, y, bmp.width, h))
            y += h
        }
        return strips
    }

    /** Copia su canvas con sfondo bianco opaco (normalizzazione alpha). */
    private fun normalizeOpaque(image: android.graphics.Bitmap): android.graphics.Bitmap {
        val out = android.graphics.Bitmap.createBitmap(
            image.width, image.height, android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(out)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(image, 0f, 0f, null)
        return out
    }

    /** Impila più bitmap a 576px una sotto l'altra con un piccolo gap. */
    private fun stackVertically(images: List<android.graphics.Bitmap>): android.graphics.Bitmap {
        if (images.size == 1) return images[0]
        val gap = 8
        val totalH = images.sumOf { it.height } + gap * (images.size - 1)
        val out = android.graphics.Bitmap.createBitmap(
            PrintFormatter.WIDTH, totalH, android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(out)
        canvas.drawColor(android.graphics.Color.WHITE)
        var y = 0f
        for (img in images) {
            canvas.drawBitmap(img, 0f, y.toFloat(), null)
            y += img.height + gap
        }
        return out
    }

    /**
     * FIX v1.19: decode robusto della foto condivisa. In v1.18 un semplice
     * BitmapFactory.decodeStream senza inSampleSize: una foto ad alta
     * risoluzione (4000x3000 ≈ 48 MB di ARGB_8888) poteva fallire (null) o,
     * quando passava, produrre un flusso raster lunghissimo che il percorso
     * "foto pura" non gestiva bene. Ora si limita la dimensione caricata a
     * ~2000 px sul lato maggiore (la resa finale è comunque 576 dot).
     */
    private fun loadBitmap(uri: Uri): android.graphics.Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxSide / sample > 2000 && sample < 16) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        contentResolver.openInputStream(uri)?.use { ins ->
            BitmapFactory.decodeStream(ins, null, opts)
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * v1.20 FIX RADICE "foto senza header non stampata": quando il logo NON è
     * impostato questo metodo restituiva la bitmap prodotta da fitImage SENZA
     * alcuna ricomposizione. Quella bitmap aveva l'alpha canale vuoto
     * (createBitmap non disegna nulla nell'area opaca → tutti i pixel con
     * alpha=0): l'app di condivisione la mostrava comunque (canvas su fondo
     * bianco) ma il builder raster della stampante, serializzando i pixel
     * transparenti, produceva un flusso privo di contenuto stampabile →
     * stampante che "lampeggia" (link BT attivo) ma niente stampa. Con logo
     * presente, invece, il canvas di questa funzione disegnava sfondo BIANCO
     * OPACO e la stampa funzionava sempre. Ora, anche nel ramo senza logo, la
     * bitmap viene ricomposta su canvas con drawColor(WHITE), esattamente come
     * avveniva nel percorso con header.
     */
    private fun composeWithLogo(image: android.graphics.Bitmap, logo: android.graphics.Bitmap?): android.graphics.Bitmap {
        if (logo == null) {
            // Normalizza l'alpha: copia su canvas con sfondo bianco opaco.
            val out = android.graphics.Bitmap.createBitmap(
                image.width, image.height, android.graphics.Bitmap.Config.ARGB_8888
            )
            val canvas = android.graphics.Canvas(out)
            canvas.drawColor(android.graphics.Color.WHITE)
            canvas.drawBitmap(image, 0f, 0f, null)
            return out
        }
        val gap = 8
        val out = android.graphics.Bitmap.createBitmap(
            PrintFormatter.WIDTH, logo.height + gap + image.height,
            android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(out)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(logo, (PrintFormatter.WIDTH - logo.width) / 2f, 0f, null)
        canvas.drawBitmap(image, 0f, (logo.height + gap).toFloat(), null)
        return out
    }

    private fun sendToPrinter() {
        val strips = printables.ifEmpty { listOfNotNull(printable) }
        if (strips.isEmpty()) { toast("Nessun contenuto da stampare"); return }
        if (repo.getSavedPrinter() == null) {
            toast(getString(R.string.err_no_printer))
            startActivity(android.content.Intent(this, MainActivity::class.java))
            finish()
            return
        }
        binding.progressShare.visibility = View.VISIBLE
        binding.btnSharePrint.isEnabled = false
        lifecycleScope.launch {
            val result = try {
                // FIX v1.18: il bitmap inviato alla stampante è ESATTAMENTE
                // quello mostrato in anteprima (logo già composto nel bitmap,
                // se presente), con withLogo=false — identico al percorso della
                // stampa testo formattato (MainActivity) che ha sempre
                // funzionato. In v1.16/v1.17 qui c'era withLogo=true: il motore
                // aggiungeva una copia separata del logo, non visibile in
                // anteprima e causa di flussi raster più lunghi del previsto
                // nelle condivisioni con foto + header.
                //
                // v1.23: per la foto SENZA header `strips` contiene più fasce
                // adiacenti (vedi splitIntoStrips): printBitmaps riceve una
                // LISTA di bitmap, esattamente come il print service con le
                // pagine PDF — struttura che il motore gestisce e stampa sempre.
                helper.printBitmaps(strips, withLogo = false)
            } catch (t: Throwable) {
                StarPrinterHelper.PrintResult.Error("Errore imprevisto: ${t.message}")
            }
            binding.progressShare.visibility = View.GONE
            binding.btnSharePrint.isEnabled = true
            when (result) {
                is StarPrinterHelper.PrintResult.Success -> {
                    toast(getString(R.string.status_ok))
                    finish()
                }
                is StarPrinterHelper.PrintResult.Error -> showError(result.message)
            }
        }
    }

    private fun showError(message: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.print_failed_notify_title)
            .setMessage("$message\n\nVuoi riprovare?")
            .setPositiveButton("Riprova") { d, _ -> d.dismiss(); sendToPrinter() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, if (msg.length > 120) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

}
