package com.example.start300iprinter.printservice

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.example.start300iprinter.data.SettingsRepository
import com.example.start300iprinter.printer.PrintFormatter
import com.example.start300iprinter.printer.StarPrinterHelper
import java.io.File
import java.io.FileOutputStream

/**
 * PrintDocumentAdapter personalizzato: legge il PDF generato dal framework di
 * stampa Android (PrintManager) e converte ogni pagina in una striscia bitmap
 * larga 576 punti (SM-T300i, carta 3"), scalando in proporzione.
 *
 * Se è impostato un logo header nelle impostazioni, viene anteposto alla stampa.
 */
class StarPrintDocumentAdapter(
    private val context: Context,
    private val jobName: String,
    private val onSuccess: () -> Unit,
    private val onFailure: (String) -> Unit
) : android.print.PrintDocumentAdapter() {

    companion object {
        /** Numero massimo di pagine convertite per evitare stamp infinita */
        private const val MAX_PAGES = 20
    }

    override fun onLayout(
        oldAttributes: android.print.PrintAttributes?,
        newAttributes: android.print.PrintAttributes,
        cancellationSignal: android.os.CancellationSignal?,
        callback: LayoutResultCallback,
        extras: android.os.Bundle?
    ) {
        // Il documento PDF è già stato generato dal framework con le capacità che
        // abbiamo dichiarato nel PrintService (SM-T300i 3": 576 dot di larghezza,
        // 203 dpi, rotolo continuo). Manteniamo gli attributi ricevuti così che
        // il rendering del PDF corrisponda all'area stampabile reale.
        if (cancellationSignal?.isCanceled == true) {
            callback.onLayoutCancelled()
            return
        }

        val info = android.print.PrintDocumentInfo.Builder(jobName.ifBlank { "document" })
            .setContentType(android.print.PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .setPageCount(android.print.PrintDocumentInfo.PAGE_COUNT_UNKNOWN)
            .build()

        // rebuild = false: usiamo gli attributi concordati senza ri-rendering
        callback.onLayoutFinished(info, false)
    }

    override fun onWrite(
        pages: Array<out android.print.PageRange>?,
        destination: ParcelFileDescriptor,
        cancellationSignal: android.os.CancellationSignal?,
        callback: WriteResultCallback
    ) {
        // Il servizio copia direttamente il PDF del PrintJob (onPrintJobQueued):
        // questa via non è usata per la stampa verso StarPRNT.
        callback.onWriteFailed(null)
    }

    /**
     * Converte il PDF scritto dal framework in bitmap a 576 px di larghezza.
     * Da chiamare su thread di lavoro; ritorna null in caso di PDF illeggibile.
     */
    fun renderPdfToBitmaps(pdfFile: File): List<Bitmap>? {
        return try {
            val pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = PdfRenderer(pfd)
            val bitmaps = ArrayList<Bitmap>()
            val pageCount = minOf(renderer.pageCount, MAX_PAGES)
            for (i in 0 until pageCount) {
                renderer.openPage(i).use { page ->
                    // proporzioni pagina -> altezza raster a larghezza fissa 576
                    val h = maxOf(1, Math.round(
                        PrintFormatter.WIDTH.toFloat() * page.height / page.width.toFloat()))
                    val full = Bitmap.createBitmap(PrintFormatter.WIDTH, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(full)
                    canvas.drawColor(Color.WHITE)
                    page.render(full, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmaps.add(full)
                }
            }
            renderer.close()
            pfd.close()
            bitmaps
        } catch (_: Throwable) {
            null
        }
    }

    /** Esegue la stampa effettiva sulla SM-T300i tramite l'helper StarPRNT. */
    suspend fun executePrint(pdfFile: File) {
        val helper = StarPrinterHelper(context)
        val pages = renderPdfToBitmaps(pdfFile)
            ?: run {
                onFailure("Impossibile leggere il documento PDF da stampare.")
                return
            }
        if (pages.isEmpty()) {
            onFailure("Documento vuoto.")
            return
        }
        val result = helper.printBitmaps(pages, withLogo = true)
        when (result) {
            is StarPrinterHelper.PrintResult.Success -> onSuccess()
            is StarPrinterHelper.PrintResult.Error -> onFailure(result.message)
        }
        pages.forEach { it.recycle() }
    }
}
