package com.example.start300iprinter.printer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

/**
 * Renderer che trasforma testo formattato / bitmap arbitrari in una striscia di
 * bitmap larga esattamente 576 pixel (punti) per la Star SM-T300i con carta 3".
 *
 * La resa avviene tramite raster (appendBitmap del comando builder StarPRNT):
 * questo preserva fedelmente famiglia font, dimensione, grassetto/corsivo e
 * sottolineatura, che i comandi di testo nativi della stampante non supportano.
 */
object PrintFormatter {

    const val WIDTH = 576            // punti stampabili (carta 3")
    private const val MARGIN = 8     // margine laterale in dot
    private const val LINE_GAP = 6   // spazio tra le righe in dot

    enum class FontFamily(val typeface: Typeface) {
        SANS(Typeface.SANS_SERIF),
        SERIF(Typeface.SERIF),
        MONO(Typeface.MONOSPACE)
    }

    enum class SizeScale(val px: Float) {   // altezza glifi sul raster a ~203 dpi
        SMALL(18f),
        NORMAL(24f),
        LARGE(32f),
        XLARGE(44f)
    }

    enum class Align { LEFT, CENTER, RIGHT }

    data class TextStyle(
        val family: FontFamily = FontFamily.SANS,
        val size: SizeScale = SizeScale.NORMAL,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val align: Align = Align.LEFT
    )

    /**
     * Renderizza il testo (con eventuale logo header in cima) su un bitmap 576px.
     * Ritorna null se il testo è vuoto e non c'è logo.
     */
    fun renderText(text: String, style: TextStyle, logo: Bitmap?): Bitmap? {
        val hasText = text.isNotBlank()
        if (!hasText && logo == null) return null

        val paint = buildPaint(style)
        val lineHeight = (paint.fontMetrics.let { it.descent - it.ascent } + LINE_GAP)
        val plainPaint = buildPaint(style.copy(bold = false))

        // Word-wrap sulle parole, poi spezziamo le parole più lunghe della riga
        val lines = ArrayList<String>()
        for (para in text.split('\n')) {
            if (para.isEmpty()) { lines.add(""); continue }
            var current = StringBuilder()
            for (word in para.split(' ')) {
                var w = word
                while (w.isNotEmpty()) {
                    val candidate = if (current.isEmpty()) w else "$current $w"
                    if (plainPaint.measureText(candidate) <= usableWidth()) {
                        current = StringBuilder(candidate)
                        w = ""
                    } else if (current.isEmpty()) {
                        // parola più lunga della riga: spezza per caratteri
                        var cut = w.length
                        while (cut > 1 && plainPaint.measureText(w.substring(0, cut)) > usableWidth()) cut--
                        lines.add(w.substring(0, cut))
                        w = w.substring(cut)
                    } else {
                        lines.add(current.toString())
                        current = StringBuilder()
                    }
                }
            }
            if (current.isNotEmpty()) lines.add(current.toString())
        }

        val logoHeight = logo?.height ?: 0
        val textHeight = if (hasText) (lines.size * lineHeight).toInt() + 8 else 0
        val totalHeight = logoHeight + textHeight + 16
        if (totalHeight <= 0) return null // guardia anti OOM

        // FIX v1.7 "stampa del testo formattato interrotta precocemente":
        // in precedenza i documenti più alti di ~20 pagine termiche venivano
        // scartati (return null → messaggio "Nessun contenuto da anteprimere")
        // oppure generavano un unico flusso raster troppo grande per il buffer
        // Bluetooth/firmware della SM-T300i, che perdeva la coda dei dati →
        // stampa mozzata. Ora l'altezza non è più limitata lato renderer:
        // StarPrinterHelper invia il raster a fasce separate con micro-feed,
        // quindi anche testi molto lunghi stampano integralmente.
        val bmp = Bitmap.createBitmap(WIDTH, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)

        var y = 8f
        if (logo != null) {
            val lx = (WIDTH - logo.width) / 2f
            canvas.drawBitmap(logo, lx, y, null)
            y += logo.height + 8f
        }

        if (hasText) {
            for (line in lines) {
                val tw = paint.measureText(line)
                val x = when (style.align) {
                    Align.LEFT -> MARGIN.toFloat()
                    Align.CENTER -> (WIDTH - tw) / 2f
                    Align.RIGHT -> WIDTH - MARGIN - tw
                }
                y -= paint.fontMetrics.ascent
                canvas.drawText(line, x, y, paint)
                y += paint.fontMetrics.descent + LINE_GAP
            }
        }
        return bmp
    }

    /** Adatta un'immagine (es. condivisa via ACTION_SEND o pagina PDF renderizzata)
     *  alla larghezza di 576 dot mantenendo le proporzioni, su sfondo bianco. */
    fun fitImage(src: Bitmap): Bitmap {
        val ratio = usableWidth().toFloat() / src.width.toFloat()
        val newW = usableWidth()
        val newH = maxOf(1, Math.round(src.height * minOf(ratio, 3f)))
        val scaled = Bitmap.createScaledBitmap(src, newW, newH, true)
        val out = Bitmap.createBitmap(WIDTH, newH + 16, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(scaled, MARGIN.toFloat(), 8f, null)
        if (scaled != src) scaled.recycle()
        return out
    }

    /** Scontrino di test formattato (usato dal pulsante "Test connessione"). */
    fun renderTestTicket(logo: Bitmap?, printerName: String): Bitmap {
        val sb = StringBuilder()
        sb.append("=== TEST STAMPA ===\n")
        sb.append("Star SM-T300i\n")
        sb.append(printerName).append("\n")
        sb.append("Larghezza: 576 dot (3\")\n")
        sb.append("------------------------\n")
        sb.append("Riga normale 0123456789\n")
        sb.append("!\"#$%&'()*+,-./:;<=>?@[]\n")
        sb.append("àèìòù ÀÈÌÒÙ € ° Æ œ\n")
        sb.append("------------------------\n")
        sb.append("Se leggi questa riga la\ncomunicazione StarPRNT OK!\n")
        return renderText(sb.toString(), TextStyle(family = FontFamily.MONO, size = SizeScale.NORMAL), logo)
            ?: Bitmap.createBitmap(WIDTH, 1, Bitmap.Config.ARGB_8888)
    }

    private fun usableWidth(): Int = WIDTH - 2 * MARGIN

    private fun buildPaint(style: TextStyle): Paint {
        var tf = style.family.typeface
        if (style.bold && style.italic) tf = Typeface.create(tf, Typeface.BOLD_ITALIC)
        else if (style.bold) tf = Typeface.create(tf, Typeface.BOLD)
        else if (style.italic) tf = Typeface.create(tf, Typeface.ITALIC)

        return Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = style.size.px
            color = Color.BLACK
            isUnderlineText = style.underline
        }
    }
}
