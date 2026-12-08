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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySharePrintBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = SettingsRepository(this)
        helper = StarPrinterHelper(this)

        buildPreviewFromIntent()

        binding.btnSharePrint.setOnClickListener { sendToPrinter() }
    }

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
                val uris = ArrayList<Uri>()
                intent.getParcelableArrayExtra(android.content.Intent.EXTRA_STREAM)?.forEach { p ->
                    (p as? Uri)?.let { uris.add(it) }
                }
                if (uris.isEmpty()) {
                    intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, Uri::class.java)
                        ?.let { uris.add(it) }
                }
                if (uris.isEmpty()) {
                    intent.getStringArrayExtra(android.content.Intent.EXTRA_STREAM)?.forEach { s ->
                        Uri.parse(s).let { uris.add(it) }
                    }
                }
                if (uris.isEmpty()) null else {
                    // Compone tutte le foto caricate (una sotto l'altra) e poi
                    // applica l'eventuale logo header in testa, come per il testo.
                    val images = uris.mapNotNull { u -> loadBitmap(u)?.let { PrintFormatter.fitImage(it) } }
                    if (images.isEmpty()) null
                    else if (images.size == 1) composeWithLogo(images[0], logo)
                    else composeWithLogo(stackVertically(images), logo)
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
        }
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
        val bmp = printable ?: run { toast("Nessun contenuto da stampare"); return }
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
                helper.printBitmaps(listOf(bmp), withLogo = false)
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
