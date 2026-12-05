package com.example.start300iprinter.ui

import android.app.Activity
import androidx.appcompat.app.AppCompatActivity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import androidx.lifecycle.lifecycleScope
import com.example.start300iprinter.R
import com.example.start300iprinter.data.SettingsRepository
import com.example.start300iprinter.databinding.DialogPrinterSelectionBinding
import com.example.start300iprinter.printer.StarPrinterHelper
import kotlinx.coroutines.launch

/**
 * Dialog di selezione stampante condiviso tra MainActivity e SettingsActivity.
 * (Estratto dalla vecchia MainActivity senza modifiche comportamentali:
 *  la comunicazione BT resta delegata a StarPrinterHelper, invariato.)
 */
fun AppCompatActivity.showPrinterSelectionDialog(
    repo: SettingsRepository,
    helper: StarPrinterHelper,
    hasPermissions: () -> Boolean,
    requestPermissions: () -> Unit,
    onSaved: (SettingsRepository.PrinterInfo) -> Unit
) {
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
    if (!hasPermissions()) {
        requestPermissions()
        return
    }

    val dlgBinding = DialogPrinterSelectionBinding.inflate(LayoutInflater.from(this))
    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.dialog_select_printer)
        .setView(dlgBinding.root)
        .create()

    // Dispositivi già associati (paired) — mostrati di default
    val paired = helper.getPairedPrinters()
    val pairedAdapter = ArrayAdapter(
        this, android.R.layout.simple_list_item_1,
        paired.map { "${it.name}\n${it.macAddress}" }
    )
    dlgBinding.lvPaired.adapter = pairedAdapter
    dlgBinding.lvPaired.setOnItemClickListener { _, _, position, _ ->
        saveAndFinish(dialog, paired[position], repo, onSaved)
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
            dlgBinding.lvScanned.adapter = ArrayAdapter(
                this@showPrinterSelectionDialog, android.R.layout.simple_list_item_1, names
            )
            dlgBinding.lvScanned.setOnItemClickListener { _, _, position, _ ->
                val p = found[position]
                saveAndFinish(dialog, SettingsRepository.PrinterInfo(
                    name = p.modelName ?: "Star Printer",
                    macAddress = p.macAddress
                ), repo, onSaved)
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

private fun AppCompatActivity.saveAndFinish(
    dialog: AlertDialog,
    info: SettingsRepository.PrinterInfo,
    repo: SettingsRepository,
    onSaved: (SettingsRepository.PrinterInfo) -> Unit
) {
    repo.savePrinter(info)
    onSaved(info)
    dialog.dismiss()
}
