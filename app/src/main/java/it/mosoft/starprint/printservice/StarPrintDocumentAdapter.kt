package it.mosoft.starprint.printservice

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import it.mosoft.starprint.data.SettingsRepository
import it.mosoft.starprint.printer.PrintFormatter
import it.mosoft.starprint.printer.StarPrinterHelper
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
        val repo = SettingsRepository(context)
        val rendered = renderPdfToBitmaps(pdfFile)
            ?: run {
                onFailure("Impossibile leggere il documento PDF da stampare.")
                return
            }
        if (rendered.isEmpty()) {
            onFailure("Documento vuoto.")
            return
        }

        // v1.20 FIX "condivisione file senza header non stampa": in questa app
        // i percorsi di stampa che FUNZIONANO sempre (testo formattato, foto
        // condivisa con logo) hanno il logo composto DENTRO il bitmap inviato al
        // motore (withLogo=false); il percorso del print service usava invece
        // withLogo=true, delegando al motore l'inserimento del logo come striscia
        // separata: quando il logo NON è impostato quel ramo produceva una lista
        // di bitmap con alpha non normalizzato e flusso privo di contenuto
        // stampabile → stampante che lampeggia ma niente stampa. Ora il flusso è
        // uniformato a quello dei percorsi funzionanti, SENZA toccare il motore:
        //  - logo presente  → viene composto in testa alla prima pagina su canvas
        //    con sfondo bianco OPACO (drawColor), esattamente come fa
        //    PrintFormatter.renderText nei casi che hanno sempre stampato;
        //  - logo assente   → le pagine vengono comunque ricomposte su canvas con
        //    sfondo bianco opaco per normalizzare il canale alpha.
        // In entrambi i casi la chiamata al motore è printBitmaps(..., withLogo=false).
        val logo = try { repo.getLogo() } catch (_: Throwable) { null }
        val pages = ArrayList<Bitmap>(rendered.size)
        for ((i, page) in rendered.withIndex()) {
            val out = Bitmap.createBitmap(
                PrintFormatter.WIDTH,
                if (i == 0 && logo != null) logo.height + 8 + page.height else page.height,
                Bitmap.Config.ARGB_8888
            )
            val canvas = Canvas(out)
            canvas.drawColor(Color.WHITE)
            var y = 0f
            if (i == 0 && logo != null) {
                canvas.drawBitmap(logo, (PrintFormatter.WIDTH - logo.width) / 2f, 0f, null)
                y = (logo.height + 8).toFloat()
            }
            canvas.drawBitmap(page, 0f, y, null)
            if (page !== out) page.recycle()
            pages.add(out)
        }
        val result = helper.printBitmaps(pages, withLogo = false)
        when (result) {
            is StarPrinterHelper.PrintResult.Success -> onSuccess()
            is StarPrinterHelper.PrintResult.Error -> onFailure(result.message)
        }
        pages.forEach { it.recycle() }
    }
}
