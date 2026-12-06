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
                val uri =
                    intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, Uri::class.java)
                if (uri == null) null else loadBitmap(uri)?.let { src ->
                    composeWithLogo(PrintFormatter.fitImage(src), logo)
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

    private fun loadBitmap(uri: Uri): android.graphics.Bitmap? = try {
        contentResolver.openInputStream(uri)?.use { ins ->
            BitmapFactory.decodeStream(ins)
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * v1.18: compone logo (se presente) sopra l'immagine adattata in un unico
     * bitmap 576px, con la stessa tecnica di PrintFormatter.renderText: così
     * anteprima e stampa usano lo stesso identico bitmap (withLogo=false).
     */
    private fun composeWithLogo(image: android.graphics.Bitmap, logo: android.graphics.Bitmap?): android.graphics.Bitmap {
        if (logo == null) return image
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
