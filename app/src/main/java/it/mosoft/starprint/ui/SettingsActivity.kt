package it.mosoft.starprint.ui

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import it.mosoft.starprint.R
import it.mosoft.starprint.data.SettingsRepository
import it.mosoft.starprint.databinding.ActivitySettingsBinding
import it.mosoft.starprint.printer.StarPrinterHelper
import kotlinx.coroutines.launch

/**
 * Impostazioni: selezione stampante Bluetooth (con test di stampa) e
 * gestione del logo header. Separate dalla pagina principale di stampa.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var repo: SettingsRepository
    private lateinit var helper: StarPrinterHelper

    private val requiredPermissions = arrayOf(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.POST_NOTIFICATIONS
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.filterValues { !it }.keys.isNotEmpty()) toast(getString(R.string.err_no_perm))
        else refreshPrinterCard()
    }

    private val logoPicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? -> if (uri != null) importLogo(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = SettingsRepository(this)
        helper = StarPrinterHelper(this)

        binding.toolbar.setNavigationOnClickListener { finish() }

        // ----- Card stampante -----
        binding.cardPrinter.btnCardAction.text = getString(R.string.select_printer)
        binding.cardPrinter.btnCardAction.setOnClickListener { selectPrinter() }
        binding.cardPrinter.root.setOnClickListener { selectPrinter() }

        // ----- Test connessione -----
        binding.btnTestPrint.setOnClickListener {
            runPrint("Test in corso…") { helper.printTestTicket() }
        }

        // ----- Logo -----
        binding.btnChooseLogo.setOnClickListener { logoPicker.launch("image/*") }
        binding.btnRemoveLogo.setOnClickListener {
            repo.deleteLogo()
            refreshLogoPreview()
            toast("Logo rimosso")
        }
        binding.btnRestoreDefaultLogo.setOnClickListener {
            repo.restoreDefaultLogo()
            refreshLogoPreview()
            toast("Logo di default ripristinato")
        }

        // ----- Modalità streaming dati (v1.19) -----
        when (repo.getStreamingMode()) {
            "overall" -> binding.rbStreamingOverall.isChecked = true
            else -> binding.rbStreamingProgressive.isChecked = true
        }
        binding.rgStreamingMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == R.id.rbStreamingOverall) "overall" else "progressive"
            repo.setStreamingMode(mode)
        }

        refreshPrinterCard()
        refreshLogoPreview()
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
    //  Stampante
    // ==================================================================

    private fun selectPrinter() {
        showPrinterSelectionDialog(repo, helper, ::hasBluetoothPermissions, ::requestNeededPermissions) {
            refreshPrinterCard()
            toast(getString(R.string.printer_saved, it.name, it.macAddress))
        }
    }

    private fun refreshPrinterCard() {
        val printer = repo.getSavedPrinter()
        val card = binding.cardPrinter
        card.ivCardIcon.setImageResource(R.drawable.ic_printer_blue)
        card.tvCardTitle.text = getString(R.string.printer_card_title)
        if (printer == null) {
            card.tvCardSubtitle.text = getString(R.string.printer_card_none)
        } else {
            val state = when (helper.checkBondState(printer.macAddress)) {
                "bonded" -> "✔ associata"
                "not-paired" -> "⚠ NON ASSOCIATA: associarla nelle impostazioni Bluetooth!"
                "bt-off" -> "⚠ Bluetooth spento"
                else -> "⚠ MAC non valido: riselezionare la stampante"
            }
            card.tvCardSubtitle.text = "${printer.name}\n${printer.macAddress} · $state"
        }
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
        val logo: Bitmap? = repo.getLogo()
        if (logo == null) {
            binding.ivLogoPreview.visibility = View.GONE
            binding.btnChooseLogo.text = getString(R.string.choose_logo)
        } else {
            binding.ivLogoPreview.setImageBitmap(logo)
            binding.ivLogoPreview.visibility = View.VISIBLE
            binding.btnChooseLogo.text = getString(R.string.modify_logo)
        }
        binding.tvLogoState.text = when {
            logo == null -> getString(R.string.logo_none)
            repo.isDefaultLogo() -> getString(R.string.logo_default)
            else -> getString(R.string.logo_set)
        }
    }

    // ==================================================================
    //  Esecuzione stampe con gestione errori centralizzata
    // ==================================================================

    private fun runPrint(busyText: String, block: suspend () -> StarPrinterHelper.PrintResult) {
        if (repo.getSavedPrinter() == null) {
            toast(getString(R.string.err_no_printer))
            selectPrinter()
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
                is StarPrinterHelper.PrintResult.Success -> toast(getString(R.string.status_ok))
                is StarPrinterHelper.PrintResult.Error -> showError(result.message, result.retryable)
            }
        }
    }

    private fun showError(message: String, retryable: Boolean) {
        if (!retryable) {
            toast(message)
            selectPrinter()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.print_failed_notify_title)
            .setMessage("$message\n\nVuoi riprovare?")
            .setPositiveButton("Riprova") { _, _ -> binding.btnTestPrint.callOnClick() }
            .setNegativeButton("Seleziona stampante") { _, _ -> selectPrinter() }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    private fun toast(msg: String) = android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
}
