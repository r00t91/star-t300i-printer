package com.example.start300iprinter.printservice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintJobInfo
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintDocument
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import android.util.Log
import com.example.start300iprinter.R
import com.example.start300iprinter.data.SettingsRepository
import com.example.start300iprinter.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.util.UUID

/**
 * Servizio di stampa di sistema (android.printservice.PrintService): l'app
 * compare tra le stampanti nel menu "Stampa…" di qualsiasi applicazione.
 *
 * Flusso:
 *  1. onCreatePrinterDiscoverySession -> esponiamo una stampante virtuale
 *     "Star SM-T300i (576 dot)" associata all'indirizzo MAC salvato.
 *  2. onPrintJobQueued -> copiamo il PDF del lavoro, lo convertiamo in raster
 *     a 576 px ([StarPrintDocumentAdapter]) e stampiamo via StarPRNT
 *     (con logo header se impostato).
 *  3. In caso di errore (stampante offline, Bluetooth spento, carta esaurita)
 *     il PrintJob viene contrassegnato come fallito con messaggio leggibile
 *     (l'utente può riprovare dal pannello notifiche di sistema) e mostrata
 *     una notifica dell'app. Nessun crash possibile: tutto è racchiuso in
 *     try/catch entro una coroutine supervisore.
 */
class StarPrintService : PrintService() {

    companion object {
        private const val TAG = "StarPrintService"
        private const val CHANNEL_ID = "star_print_status"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onConnected() {
        // Il framework avvia la discovery tramite la session creata below.
    }

    // ------------------------------------------------------------------
    //  Discovery della stampante
    // ------------------------------------------------------------------

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession =
        StarPrinterDiscoverySession()

    inner class StarPrinterDiscoverySession : PrinterDiscoverySession() {

        override fun onStartPrinterDiscovery(printerIdsToDiscover: List<PrinterId>) {
            updatePrinterList()
        }

        override fun onStopPrinterDiscovery() { /* niente da liberare */ }

        override fun onValidatePrinters(printerIds: List<PrinterId>) {
            updatePrinterList()
        }

        override fun onStartPrinterStateTracking(printerId: PrinterId) {
            if (isDestroyed) return
            try {
                val printer = SettingsRepository(this@StarPrintService).getSavedPrinter()
                    ?: return
                val info = PrinterInfo.Builder(buildPrinterInfo(printer))
                    .setStatus(
                        if (isBluetoothReady()) PrinterInfo.STATUS_IDLE
                        else PrinterInfo.STATUS_UNAVAILABLE
                    )
                    .build()
                // PrinterDiscoverySession non espone updatePrinterState: lo stato
                // si aggiorna ricaricando la lista stampanti.
                removePrinters(listOf(printerId))
                addPrinters(listOf(info))
            } catch (t: Throwable) {
                Log.e(TAG, "aggiornamento stato stampante fallito", t)
            }
        }

        override fun onStopPrinterStateTracking(printerId: PrinterId) { /* no-op */ }

        override fun onDestroy() { /* no-op */ }

        private fun updatePrinterList() {
            if (isDestroyed) return
            try {
                val printer = SettingsRepository(this@StarPrintService).getSavedPrinter()
                val current = printers.map { it.id }
                if (current.isNotEmpty()) {
                    removePrinters(current)
                }
                if (printer != null) {
                    addPrinters(listOf(buildPrinterInfo(printer)))
                }
            } catch (t: Throwable) {
                Log.e(TAG, "updatePrinterList fallita", t)
            }
        }
    }

    /**
     * Costruisce il PrinterInfo con capacità coerenti con la SM-T300i 3":
     * area stampabile larga 576 punti (2837 mils @ 203 dpi), rotolo continuo.
     */
    private fun buildPrinterInfo(printer: SettingsRepository.PrinterInfo): PrinterInfo {
        val id = generatePrinterId("star-t300i-${printer.macAddress}")

        // MediaSize: dimensioni in MILS (millesimi di pollice).
        // Larghezza: 576 dot / 203 dpi = 2.837 in = 2837 mils
        // Altezza:   297 mm ≈ 11693 mils (limite pratico per rotolo continuo)
        val starMedia = PrintAttributes.MediaSize(
            "com.example.star", getString(R.string.media_label), 2837, 11693
        )

        val caps = PrinterCapabilitiesInfo.Builder(id)
            .addMediaSize(starMedia, true)
            .addResolution(PrintAttributes.Resolution("star203dpi", "203 x 203 dpi", 203, 203), true)
            .setMinMargins(PrintAttributes.Margins(0, 0, 0, 0))
            .setColorModes(PrintAttributes.COLOR_MODE_MONOCHROME, PrintAttributes.COLOR_MODE_MONOCHROME)
            .setDuplexModes(PrintAttributes.DUPLEX_MODE_NONE, PrintAttributes.DUPLEX_MODE_NONE)
            .build()

        return PrinterInfo.Builder(
            id,
            "${getString(R.string.printservice_label)} - ${printer.name}",
            if (isBluetoothReady()) PrinterInfo.STATUS_IDLE else PrinterInfo.STATUS_UNAVAILABLE
        )
            .setDescription(getString(R.string.printservice_description))
            .setCapabilities(caps)
            .build()
    }

    private fun isBluetoothReady(): Boolean =
        try {
            com.example.start300iprinter.printer.StarPrinterHelper(this).isBluetoothEnabled()
        } catch (_: Throwable) {
            false
        }

    // ------------------------------------------------------------------
    //  Gestione lavori di stampa
    // ------------------------------------------------------------------

    override fun onPrintJobQueued(job: PrintJob?) {
        val printJob = job ?: return
        val jobName = try { printJob.info?.label ?: getString(R.string.app_name) }
                      catch (_: Throwable) { getString(R.string.app_name) }
        try {
            val doc: PrintDocument = printJob.document
            val file = File(cacheDir, "print-${UUID.randomUUID()}.pdf")

            // Copia il PDF del documento nell'area di lavoro interna.
            // PrintDocument.getData() restituisce un ParcelFileDescriptor: va
            // convertito in FileDescriptor per FileInputStream.
            val pfd: android.os.ParcelFileDescriptor = doc.data ?: throw IllegalStateException("documento non disponibile")
            FileInputStream(pfd.fileDescriptor).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }

            showProgressNotification(jobName, getString(R.string.printing))

            val adapter = StarPrintDocumentAdapter(
                context = this,
                jobName = jobName,
                onSuccess = {
                    mainHandler.post {
                        try { printJob.complete() } catch (t: Throwable) { Log.w(TAG, "complete()", t) }
                        notifyResult(jobName, ok = true, message = null)
                    }
                },
                onFailure = { msg -> mainHandler.post { failJob(printJob, jobName, msg) } }
            )

            scope.launch {
                try {
                    adapter.executePrint(file)
                } catch (t: Throwable) {
                    Log.e(TAG, "Eccezione non gestita in stampa", t)
                    mainHandler.post {
                        failJob(printJob, jobName, "Errore imprevisto durante la stampa: ${t.message}")
                    }
                } finally {
                    file.delete()
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onPrintJobQueued fallita", t)
            try { failJob(printJob, jobName, "Errore avvio stampa: ${t.message}") } catch (_: Throwable) {}
        }
    }

    /** Segna il PrintJob come fallito con messaggio leggibile + notifica. */
    private fun failJob(job: PrintJob, jobName: String, message: String) {
        // PrintJob.fail(String): il lavoro appare come fallito nel pannello di
        // sistema, con la possibilità per l'utente di premere "Riprova".
        try {
            job.fail(message)
        } catch (t: Throwable) {
            Log.w(TAG, "printJob.fail() non riuscito", t)
        }
        try {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.notify(
                ("star-job-" + job.id).hashCode(),
                buildNotification(
                    getString(R.string.print_failed_notify_title),
                    "$message\nApri le notifiche di stampa per riprovare.",
                    ongoing = false
                )
            )
            Log.w(TAG, "PrintJob fallito: $message")
        } catch (t: Throwable) {
            Log.e(TAG, "failJob notify error", t)
        }
    }

    override fun onRequestCancelPrintJob(job: PrintJob?) {
        try { job?.cancel() } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------------
    //  Notifiche di stato
    // ------------------------------------------------------------------

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.app_name),
                NotificationManager.IMPORTANCE_LOW
            )
            mgr.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(title: String, text: String, ongoing: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        @Suppress("DEPRECATION")
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(openIntent)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .build()
    }

    private fun showProgressNotification(jobName: String, text: String) {
        try {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.notify(
                "star-progress".hashCode(),
                buildNotification("Stampa «$jobName»", text, ongoing = true)
            )
        } catch (_: Throwable) { /* POST_NOTIFICATIONS negata: non bloccare la stampa */ }
    }

    private fun notifyResult(jobName: String, ok: Boolean, message: String?) {
        try {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.cancel("star-progress".hashCode())
            if (!ok) {
                mgr.notify(
                    "star-result".hashCode(),
                    buildNotification(
                        getString(R.string.print_failed_notify_title),
                        "«$jobName»: $message",
                        ongoing = false
                    )
                )
            }
        } catch (_: Throwable) {}
    }
}
