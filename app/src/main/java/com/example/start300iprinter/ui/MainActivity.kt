package com.example.start300iprinter.ui

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.start300iprinter.R
import com.example.start300iprinter.data.SettingsRepository
import com.example.start300iprinter.databinding.ActivityMainBinding
import com.example.start300iprinter.databinding.DialogPrinterSelectionBinding
import com.example.start300iprinter.printer.PrintFormatter
import com.example.start300iprinter.printer.StarPrinterHelper
import kotlinx.coroutines.launch

/**
 * Schermata principale:
 *  - selezione/salvataggio stampante Bluetooth (paired + scansione)
 *  - gestione logo header (scegli / sostituisci / rimuovi, anteprima)
 *  - test connessione con scontrino di prova a 576 dot
 *  - stampa di testo libero formattato (font, dimensione, grassetto,
 *    corsivo, sottolineato, allineamento) con anteprima raster a 576 px
 *
 * Tutti gli errori (BT spento, stampante offline, carta esaurita, permessi
 * negati) vengono mostrati come Toast/dialoghi chiari senza mai crashare.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: SettingsRepository
    private lateinit var helper: StarPrinterHelper

    private val fonts = PrintFormatter.FontFamily.entries.toTypedArray()
    private val sizes = PrintFormatter.SizeScale.entries.toTypedArray()

    // ---------- Permesso runtime ----------
    private val requiredPermissions = arrayOf(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.POST_NOTIFICATIONS
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val denied = grants.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            toast(getString(R.string.err_no_perm))
        } else {
            refreshPrinterStatus()
        }
    }

    // ---------- Picker logo dalla galleria ----------
    private val logoPicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) importLogo(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = SettingsRepository(this)
        helper = StarPrinterHelper(this)

        requestNeededPermissions()

        setupSpinner(binding.spFont, fonts.map { getStringForFont(it) })
        setupSpinner(binding.spSize, sizes.map { getStringForSize(it) })

        // ----- Stampante -----
        binding.btnSelectPrinter.setOnClickListener { showPrinterSelectionDialog() }

        // ----- Logo -----
        binding.btnChooseLogo.setOnClickListener { logoPicker.launch("image/*") }
        binding.btnRemoveLogo.setOnClickListener {
            repo.deleteLogo()
            refreshLogoPreview()
            toast("Logo rimosso")
        }
        // v1.13: ripristina il logo header di default distribuito nell'APK
        binding.btnRestoreDefaultLogo.setOnClickListener {
            repo.restoreDefaultLogo()
            refreshLogoPreview()
            toast("Logo di default ripristinato")
        }

        // ----- Test -----
        binding.btnTestPrint.setOnClickListener { runPrint(busyText = "Test in corso…") { helper.printTestTicket() } }

        // ----- Anteprima / Stampa testo -----
        binding.btnPreview.setOnClickListener { renderPreview() }
        binding.btnPrint.setOnClickListener { printFormattedText() }

        refreshPrinterStatus()
        refreshLogoPreview()
    }

    // ==================================================================
    //  Permessi
    // ==================================================================

    private fun hasBluetoothPermissions(): Boolean =
        requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        } || (
            // POST_NOTIFICATIONS opzionale: non blocca la stampa
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        )

    private fun requestNeededPermissions() {
        if (!hasBluetoothPermissions()) {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    // ==================================================================
    //  Selezione stampante
    // ==================================================================

    private fun refreshPrinterStatus() {
        val printer = repo.getSavedPrinter()
        binding.tvPrinterStatus.text = if (printer == null) {
            getString(R.string.no_printer_selected)
        } else {
            // Mostra anche lo stato di associazione Bluetooth per diagnosticare
            // subito un eventuale "Failed to open port" (stampante non associata).
            val state = when (helper.checkBondState(printer.macAddress)) {
                "bonded" -> "✔ associata"
                "not-paired" -> "⚠ NON ASSOCIATA: associarla nelle impostazioni Bluetooth!"
                "bt-off" -> "⚠ Bluetooth spento"
                else -> "⚠ MAC non valido: riselezionare la stampante"
            }
            "${getString(R.string.printer_saved, printer.name, printer.macAddress)}\n Stato: $state"
        }
    }

    private fun showPrinterSelectionDialog() {
        if (!helper.isBluetoothEnabled()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.err_bt_off)
                .setMessage("Attivare il Bluetooth per cercare e connettere la SM-T300i.")
                .setPositiveButton("Attiva Bluetooth") { _, _ ->
                    startActivity(helper.bluetoothEnableIntent())
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        if (!hasBluetoothPermissions()) {
            requestNeededPermissions()
            return
        }

        val dlgBinding = DialogPrinterSelectionBinding.inflate(LayoutInflater.from(this))
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_select_printer)
            .setView(dlgBinding.root)
            .create()

        // Dispositivi già associati (paired) — mostrati di default
        val paired = helper.getPairedPrinters()
        // v1.15: testo scuro leggibile su sfondo bianco del dialog
        val pairedAdapter = object : ArrayAdapter<String>(
            this, android.R.layout.simple_list_item_1,
            paired.map { "${it.name}\n${it.macAddress}" }
        ) {
            override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                val v = super.getView(position, convertView, parent)
                (v as? android.widget.TextView)?.setTextColor(0xFF1A2433.toInt())
                return v
            }
        }
        dlgBinding.lvPaired.adapter = pairedAdapter
        dlgBinding.lvPaired.setOnItemClickListener { _, _, position, _ ->
            saveAndFinish(dialog, paired[position])
        }
        if (paired.isEmpty()) {
            dlgBinding.tvScanStatus.text = getString(R.string.no_paired)
        }

        // Scansione opzionale di nuove stampanti Star via StarIOPort
        dlgBinding.btnScan.setOnClickListener {
            dlgBinding.tvScanStatus.text = getString(R.string.scanning)
            lifecycleScope.launch {
                val found = helper.searchPrinters(timeoutSeconds = 5)
                val names = found.map { "${it.modelName ?: "Star"}\n${it.macAddress}" }
                dlgBinding.lvScanned.adapter = object : ArrayAdapter<String>(
                    this@MainActivity, android.R.layout.simple_list_item_1, names
                ) {
                    override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                        val v = super.getView(position, convertView, parent)
                        (v as? android.widget.TextView)?.setTextColor(0xFF1A2433.toInt())
                        return v
                    }
                }
                dlgBinding.lvScanned.setOnItemClickListener { _, _, position, _ ->
                    val p = found[position]
                    saveAndFinish(dialog, SettingsRepository.PrinterInfo(
                        name = p.modelName ?: "Star Printer",
                        macAddress = p.macAddress
                    ))
                }
                dlgBinding.tvScanStatus.text =
                    if (found.isEmpty()) getString(R.string.scan_none) else getString(R.string.scan_results)
            }
        }

        dlgBinding.btnBtSettings.setOnClickListener {
            startActivity(helper.systemBluetoothSettingsIntent())
        }

        dialog.show()
    }

    private fun saveAndFinish(dialog: AlertDialog, info: SettingsRepository.PrinterInfo) {
        repo.savePrinter(info)
        refreshPrinterStatus()
        toast(getString(R.string.printer_saved, info.name, info.macAddress))
        dialog.dismiss()
    }

    // ==================================================================
    //  Logo header
    // ==================================================================

    private fun importLogo(uri: Uri) {
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                val bmp = android.graphics.BitmapFactory.decodeStream(input)
                if (bmp == null) {
                    toast("Impossibile decodificare l'immagine")
                    return
                }
                repo.setLogo(bmp)
                refreshLogoPreview()
                toast("Logo impostato (adattato a ${SettingsRepository.PRINT_WIDTH_DOTS} dot)")
            }
        } catch (t: Throwable) {
            toast("Errore importazione logo: ${t.message}")
        }
    }

    private fun refreshLogoPreview() {
        val logo = repo.getLogo()
        if (logo == null) {
            binding.ivLogoPreview.visibility = android.view.View.GONE
            binding.btnChooseLogo.text = getString(R.string.choose_logo)
        } else {
            binding.ivLogoPreview.setImageBitmap(logo)
            binding.ivLogoPreview.visibility = android.view.View.VISIBLE
            binding.btnChooseLogo.text = getString(R.string.modify_logo)
        }
        binding.tvLogoState.text = when {
            logo == null -> getString(R.string.logo_none)
            repo.isDefaultLogo() -> getString(R.string.logo_default)
            else -> getString(R.string.logo_set)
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
            bold = binding.cbBold.isChecked,
            italic = binding.cbItalic.isChecked,
            underline = binding.cbUnderline.isChecked,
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
            binding.ivPreview.visibility = android.view.View.GONE
            toast("Nessun contenuto da anteprimere")
        } else {
            binding.ivPreview.setImageBitmap(bmp)
            binding.ivPreview.visibility = android.view.View.VISIBLE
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
            showPrinterSelectionDialog()
            return
        }
        if (!hasBluetoothPermissions()) {
            requestNeededPermissions()
            return
        }
        binding.progress.visibility = android.view.View.VISIBLE
        binding.tvBusy.text = busyText
        binding.tvBusy.visibility = android.view.View.VISIBLE
        lifecycleScope.launch {
            val result = try {
                block()
            } catch (t: Throwable) {
                StarPrinterHelper.PrintResult.Error("Errore imprevisto: ${t.message ?: t.javaClass.simpleName}")
            }
            binding.progress.visibility = android.view.View.GONE
            binding.tvBusy.visibility = android.view.View.GONE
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
            showPrinterSelectionDialog()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.print_failed_notify_title)
            .setMessage("$message\n\nVuoi riprovare?")
            .setPositiveButton("Riprova") { _, _ -> binding.btnTestPrint.callOnClick() }
            .setNegativeButton("Seleziona stampante") { _, _ -> showPrinterSelectionDialog() }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    // ==================================================================
    //  Utility
    // ==================================================================

    private fun setupSpinner(spinner: android.widget.Spinner, items: List<String>) {
        // v1.15: adapter custom con testo scuro leggibile su sfondo bianco
        // (l'adapter di sistema usava un grigio quasi illeggibile)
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

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
