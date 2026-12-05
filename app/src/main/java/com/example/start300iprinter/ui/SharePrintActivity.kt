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
        val logo = repo.getLogo()

        val mime = intent.type.orEmpty()
        printable = when {
            mime == "text/plain" || intent.getStringExtra(android.content.Intent.EXTRA_TEXT) != null -> {
                val text = intent.getStringExtra(android.content.Intent.EXTRA_TEXT).orEmpty()
                PrintFormatter.renderText(
                    text,
                    PrintFormatter.TextStyle(),
                    logo
                )
            }
            mime.startsWith("image/") -> {
                val uri =
                    intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, Uri::class.java)
                if (uri == null) null else loadBitmap(uri)?.let { src ->
                    val strip = PrintFormatter.fitImage(src)
                    // Prepend logo header se presente
                    if (logo != null) {
                        val combined = android.graphics.Bitmap.createBitmap(
                            PrintFormatter.WIDTH, logo.height + strip.height + 8,
                            android.graphics.Bitmap.Config.ARGB_8888
                        )
                        val canvas = android.graphics.Canvas(combined)
                        canvas.drawColor(android.graphics.Color.WHITE)
                        canvas.drawBitmap(logo, (PrintFormatter.WIDTH - logo.width) / 2f, 4f, null)
                        canvas.drawBitmap(strip, 0f, logo.height + 4f, null)
                        strip.recycle()
                        combined
                    } else strip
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
                helper.printBitmaps(listOf(bmp), withLogo = false) // logo già nell'anteprima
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
