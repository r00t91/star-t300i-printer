package com.example.start300iprinter.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.start300iprinter.R
import com.example.start300iprinter.data.SettingsRepository
import com.example.start300iprinter.databinding.ActivityMainBinding
import com.example.start300iprinter.printer.PrintFormatter
import com.example.start300iprinter.printer.StarPrinterHelper
import kotlinx.coroutines.launch

/**
 * Pagina principale moderna: editor di testo formattato + anteprima di stampa.
 * Selezione stampante, test e logo header vivono nella SettingsActivity dedicata.
 * Il motore di comunicazione (StarPrinterHelper) NON è stato modificato.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: SettingsRepository
    private lateinit var helper: StarPrinterHelper

    private val fonts = PrintFormatter.FontFamily.entries.toTypedArray()
    private val sizes = PrintFormatter.SizeScale.entries.toTypedArray()

    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refreshPrinterStatus() }

    private val requiredPermissions = arrayOf(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.POST_NOTIFICATIONS
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.filterValues { !it }.keys.isNotEmpty()) toast(getString(R.string.err_no_perm))
        else refreshPrinterStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = SettingsRepository(this)
        helper = StarPrinterHelper(this)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.title = getString(R.string.app_name)

        requestNeededPermissions()

        setupSpinner(binding.spFont, fonts.map { getStringForFont(it) })
        setupSpinner(binding.spSize, sizes.map { getStringForSize(it) })

        // ----- Impostazioni (stampante + test + logo) -----
        binding.btnSettings.setOnClickListener {
            settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
        }
        binding.tvPrinterStatus.setOnClickListener {
            settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
        }

        // ----- Anteprima / Stampa testo -----
        binding.btnPreview.setOnClickListener { renderPreview() }
        binding.btnPrint.setOnClickListener { printFormattedText() }

        refreshPrinterStatus()
    }

    // ==================================================================
    //  Permessi
    // ==================================================================

    private fun hasBluetoothPermissions(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED

    private fun requestNeededPermissions() {
        if (!hasBluetoothPermissions()) permissionLauncher.launch(requiredPermissions)
    }

    // ==================================================================
    //  Stato stampante (banner)
    // ==================================================================

    private fun refreshPrinterStatus() {
        val printer = repo.getSavedPrinter()
        binding.tvPrinterStatus.text = if (printer == null) {
            getString(R.string.no_printer_selected)
        } else {
            val state = when (helper.checkBondState(printer.macAddress)) {
                "bonded" -> "✔ associata"
                "not-paired" -> "⚠ NON ASSOCIATA: aprirò le impostazioni Bluetooth!"
                "bt-off" -> "⚠ Bluetooth spento"
                else -> "⚠ MAC non valido: riselezionare la stampante"
            }
            "${printer.name} · $state"
        }
    }

    // ==================================================================
    //  Testo formattato: stile, anteprima, stampa
    // ==================================================================

    private fun currentStyle(): PrintFormatter.TextStyle {
        val align = when (binding.rgAlign.checkedRadioButtonId) {
            R.id.rbCenter -> PrintFormatter.Align.CENTER
            R.id.rbRight -> PrintFormatter.Align.RIGHT
            else -> PrintFormatter.Align.LEFT
        }
        return PrintFormatter.TextStyle(
            family = fonts[binding.spFont.selectedItemPosition.coerceAtLeast(0)],
            size = sizes[binding.spSize.selectedItemPosition.coerceAtLeast(0)],
            bold = binding.tbBold.isChecked,
            italic = binding.tbItalic.isChecked,
            underline = binding.tbUnderline.isChecked,
            align = align
        )
    }

    /** Rigenera l'anteprima: stesso renderer usato per la resa termica. */
    private fun renderPreview(): Bitmap? {
        val text = binding.etText.text.toString()
        val bmp = try {
            PrintFormatter.renderText(text, currentStyle(), repo.getLogo())
        } catch (t: Throwable) {
            toast("Errore anteprima: ${t.message}")
            null
        }
        if (bmp == null) {
            binding.svPreview.visibility = View.GONE
            if (text.isNotBlank()) toast("Nessun contenuto da anteprimere")
        } else {
            binding.ivPreview.setImageBitmap(bmp)
            binding.svPreview.visibility = View.VISIBLE
        }
        return bmp
    }

    private fun printFormattedText() {
        val bmp = renderPreview() ?: return
        runPrint(busyText = getString(R.string.printing)) {
            val result = helper.printBitmaps(listOf(bmp), withLogo = false) // logo già nell'anteprima
            bmp.recycle()
            result
        }
    }

    // ==================================================================
    //  Esecuzione stampe con gestione errori centralizzata
    // ==================================================================

    private fun runPrint(busyText: String, block: suspend () -> StarPrinterHelper.PrintResult) {
        if (repo.getSavedPrinter() == null) {
            toast(getString(R.string.err_no_printer))
            openSettings()
            return
        }
        if (!hasBluetoothPermissions()) {
            requestNeededPermissions()
            return
        }
        binding.progress.visibility = View.VISIBLE
        binding.tvBusy.text = busyText
        binding.tvBusy.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = try {
                block()
            } catch (t: Throwable) {
                StarPrinterHelper.PrintResult.Error("Errore imprevisto: ${t.message ?: t.javaClass.simpleName}")
            }
            binding.progress.visibility = View.GONE
            binding.tvBusy.visibility = View.GONE
            when (result) {
                is StarPrinterHelper.PrintResult.Success ->
                    toast(getString(R.string.status_ok))
                is StarPrinterHelper.PrintResult.Error -> showError(result.message, result.retryable)
            }
        }
    }

    private fun showError(message: String, retryable: Boolean) {
        if (!retryable) {
            toast(message)
            openSettings()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.print_failed_notify_title)
            .setMessage("$message\n\nVuoi riprovare?")
            .setPositiveButton("Riprova") { _, _ -> binding.btnPrint.callOnClick() }
            .setNegativeButton("Apri impostazioni") { _, _ -> openSettings() }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    private fun openSettings() {
        settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
    }

    // ==================================================================
    //  Utility
    // ==================================================================

    private fun setupSpinner(spinner: android.widget.Spinner, items: List<String>) {
        // v1.15/v1.16: adapter custom con testo scuro leggibile su sfondo bianco
        // (l'adapter di sistema usava un grigio quasi illeggibile).
        val adapter = object : ArrayAdapter<String>(this, R.layout.item_spinner, items) {
            override fun getDropDownView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                val v = super.getDropDownView(position, convertView, parent)
                (v as? android.widget.TextView)?.setTextColor(0xFF1A2433.toInt())
                return v
            }
        }
        spinner.adapter = adapter
    }

    private fun getStringForFont(f: PrintFormatter.FontFamily): String = when (f) {
        PrintFormatter.FontFamily.SANS -> getString(R.string.font_sans)
        PrintFormatter.FontFamily.SERIF -> getString(R.string.font_serif)
        PrintFormatter.FontFamily.MONO -> getString(R.string.font_mono)
    }

    private fun getStringForSize(s: PrintFormatter.SizeScale): String = when (s) {
        PrintFormatter.SizeScale.SMALL -> getString(R.string.size_small)
        PrintFormatter.SizeScale.NORMAL -> getString(R.string.size_normal)
        PrintFormatter.SizeScale.LARGE -> getString(R.string.size_large)
        PrintFormatter.SizeScale.XLARGE -> getString(R.string.size_xlarge)
    }

    private fun toast(msg: String) = android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
}

private typealias ArrayAdapter = android.widget.ArrayAdapter<String>
