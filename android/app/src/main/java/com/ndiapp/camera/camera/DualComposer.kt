package com.ndiapp.camera.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.nio.ByteBuffer

/** Cómo se reparten los dos cuadros en el mismo flujo NDI. */
enum class DualLayout(val label: String, val short: String) {
    OFF("Apagado", ""),
    SIDE_BY_SIDE("Lado a lado", "SBS"),
    STACKED("Arriba y abajo", "TB"),
    PIP("Recuadro flotante", "PiP");

    val isOn: Boolean get() = this != OFF
}

/**
 * Pega dos cuadros RGBA en uno. La cámara principal ocupa el lugar grande y la
 * inversa el resto; cada una se escala sin deformarse (se recorta lo justo) y
 * las zonas que quedan libres van en negro. Se reutilizan los bitmaps y el
 * búfer entre cuadros para no generar basura en cada frame.
 */
class DualComposer {
    private var mainBitmap: Bitmap? = null
    private var dualBitmap: Bitmap? = null
    private var outBitmap: Bitmap? = null
    private var outBuffer: ByteBuffer? = null
    private val canvas = Canvas()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val src = Rect()
    private val dst = Rect()

    var width = 0
        private set
    var height = 0
        private set
    var frame: ByteArray? = null
        private set

    /** Devuelve true si pudo componer; deja el resultado en [frame]. */
    fun compose(
        layout: DualLayout,
        main: ByteArray, mainW: Int, mainH: Int,
        dual: ByteArray, dualW: Int, dualH: Int
    ): Boolean {
        if (!layout.isOn || mainW <= 0 || mainH <= 0 || dualW <= 0 || dualH <= 0) return false
        val out = ensureOut(mainW, mainH) ?: return false
        val a = ensureMain(main, mainW, mainH) ?: return false
        val b = ensureDual(dual, dualW, dualH) ?: return false
        canvas.setBitmap(out)
        canvas.drawColor(Color.BLACK)
        when (layout) {
            DualLayout.SIDE_BY_SIDE -> {
                draw(a, Rect(0, 0, mainW / 2, mainH))
                draw(b, Rect(mainW / 2, 0, mainW, mainH))
            }
            DualLayout.STACKED -> {
                draw(a, Rect(0, 0, mainW, mainH / 2))
                draw(b, Rect(0, mainH / 2, mainW, mainH))
            }
            DualLayout.PIP -> {
                draw(a, Rect(0, 0, mainW, mainH))
                val pw = (mainW * 0.32f).toInt().coerceAtLeast(160)
                val ph = (pw * dualH / dualW.toFloat()).toInt().coerceAtLeast(90)
                val m = (mainW * 0.02f).toInt().coerceAtLeast(4)
                draw(b, Rect(mainW - pw - m, mainH - ph - m, mainW - m, mainH - m))
            }
            DualLayout.OFF -> return false
        }
        canvas.setBitmap(null)
        val buffer = outBuffer!!
        buffer.clear()
        out.copyPixelsToBuffer(buffer)
        frame = buffer.array()
        width = mainW
        height = mainH
        return true
    }

    private fun draw(bmp: Bitmap, area: Rect) {
        val scale = minOf(area.width() / bmp.width.toFloat(), area.height() / bmp.height.toFloat())
        val dw = (bmp.width * scale).toInt().coerceAtLeast(1)
        val dh = (bmp.height * scale).toInt().coerceAtLeast(1)
        dst.set(area.centerX() - dw / 2, area.centerY() - dh / 2, area.centerX() + dw / 2, area.centerY() + dh / 2)
        src.set(0, 0, bmp.width, bmp.height)
        canvas.drawBitmap(bmp, src, dst, paint)
    }

    private fun ensureOut(w: Int, h: Int): Bitmap? {
        val current = outBitmap
        if (current != null && current.width == w && current.height == h) return current
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        outBitmap = b
        outBuffer = ByteBuffer.allocate(w * h * 4)
        return b
    }

    private fun ensureMain(bytes: ByteArray, w: Int, h: Int): Bitmap? {
        val current = mainBitmap
        val b = if (current != null && current.width == w && current.height == h) current
        else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { mainBitmap = it }
        val buffer = ByteBuffer.wrap(bytes)
        b.copyPixelsFromBuffer(buffer)
        return b
    }

    private fun ensureDual(bytes: ByteArray, w: Int, h: Int): Bitmap? {
        val current = dualBitmap
        val b = if (current != null && current.width == w && current.height == h) current
        else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { dualBitmap = it }
        val buffer = ByteBuffer.wrap(bytes)
        b.copyPixelsFromBuffer(buffer)
        return b
    }
}
