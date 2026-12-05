package com.example.start300iprinter.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint

/** Utility di ridimensionamento/conversione per la resa termica a 576 dot. */
object ImageScale {

    /** Scala mantenendo le proporzioni in modo che la larghezza sia <= [maxWidth]. */
    fun fitWidth(src: Bitmap, maxWidth: Int): Bitmap {
        if (src.width <= maxWidth) return src
        val ratio = maxWidth.toFloat() / src.width.toFloat()
        val newH = maxOf(1, Math.round(src.height * ratio))
        return Bitmap.createScaledBitmap(src, maxWidth, newH, true)
    }

    /** Riduce a una fascia di grigi (i driver raster Star convertono in b/n). */
    fun toGrayscale(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint()
        val cm = ColorMatrix().apply { setSaturation(0f) }
        paint.colorFilter = ColorMatrixColorFilter(cm)
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }
}
