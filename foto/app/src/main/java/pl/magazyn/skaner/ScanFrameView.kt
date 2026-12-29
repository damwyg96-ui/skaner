package pl.magazyn.skaner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** Rysuje ramkę celownika (rogi + cienka czerwona linia) nad podglądem aparatu. Tylko wskazówka dla użytkownika. */
class ScanFrameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99E53935")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val frameW = w * 0.84f
        val frameH = frameW * 0.48f
        val cy = h * 0.33f
        val top = maxOf(cy - frameH / 2f, 72f * density)
        val bottom = top + frameH
        val left = (w - frameW) / 2f
        val right = left + frameW
        val len = 28f * density

        // lewy górny
        canvas.drawLine(left, top, left + len, top, cornerPaint)
        canvas.drawLine(left, top, left, top + len, cornerPaint)
        // prawy górny
        canvas.drawLine(right, top, right - len, top, cornerPaint)
        canvas.drawLine(right, top, right, top + len, cornerPaint)
        // lewy dolny
        canvas.drawLine(left, bottom, left + len, bottom, cornerPaint)
        canvas.drawLine(left, bottom, left, bottom - len, cornerPaint)
        // prawy dolny
        canvas.drawLine(right, bottom, right - len, bottom, cornerPaint)
        canvas.drawLine(right, bottom, right, bottom - len, cornerPaint)

        // linia środkowa
        val midY = (top + bottom) / 2f
        canvas.drawLine(left + len, midY, right - len, midY, linePaint)
    }
}
