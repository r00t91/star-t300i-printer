package com.example.start300iprinter.ui

import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.start300iprinter.R
import com.example.start300iprinter.data.SettingsRepository
import com.example.start300iprinter.databinding.ActivitySharePrintBinding
import com.example.start300iprinter.printer.PrintFormatter
import com.example.start300iprinter.printer.StarPrinterHelper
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
        printable = when {
            mime == "text/plain" || intent.getStringExtra(android.content.Intent.EXTRA_TEXT) != null -> {
                val text = intent.getStringExtra(android.content.Intent.EXTRA_TEXT).orEmpty()
                // FIX v1.16: anteprima SENZA logo; l'header viene aggiunto dal
                // motore di stampa (withLogo = true), stesso percorso delle
                // stampe funzionanti. Evita duplicazioni del logo e flussi
                // senza header quando il seed del default non è ancora avvenuto.
                PrintFormatter.renderText(
                    text,
                    PrintFormatter.TextStyle(),
                    null
                )
            }
            mime.startsWith("image/") -> {
                val uri =
                    intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, Uri::class.java)
                if (uri == null) null else loadBitmap(uri)?.let { src ->
                    // Anteprima solo l'immagine adattata; il logo di testata è
                    // gestito centralmente da StarPrinterHelper in fase di stampa.
                    PrintFormatter.fitImage(src)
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
                // FIX v1.16: prima qui c'era printBitmaps(withLogo = false) e il
                // logo veniva incorporato solo se repo.getLogo() != null. Se il
                // seed del default non era ancora avvenuto (condivisione arrivata
                // prima del primo avvio completo dell'app), il flusso senza header
                // partiva comunque ma in alcuni casi la stampa non veniva emessa.
                // Ora l'anteprima è sempre generata SENZA logo e la striscia viene
                // passata al motore di stampa con withLogo = true: è il motore
                // (invariato, same codepath delle stampe funzionanti) ad anteporre
                // l'header quando presente, esattamente come per il testo formattato.
                helper.printBitmaps(listOf(bmp), withLogo = true)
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
