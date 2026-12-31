package com.shaozhuoru.rspeed.motor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 简易频谱显示器：绘制 FFT 幅度谱（0 ~ maxDisplayHz），并标出识别出的主频。
 */
class SpectrumView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private val barPaint = Paint().apply { color = Color.parseColor("#4FC3F7") }
    private val peakPaint = Paint().apply {
        color = Color.RED
        strokeWidth = 4f
    }
    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 30f
        setShadowLayer(4f, 2f, 2f, Color.BLACK)
    }

    @Volatile var magnitudes: DoubleArray? = null
    @Volatile var sampleRate: Int = 16000
    @Volatile var peakFreqHz: Double = 0.0
    @Volatile var maxDisplayHz: Double = 4000.0

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.parseColor("#101418"))
        if (width <= 0 || height <= 0) return

        val w = width.toFloat()
        val h = height.toFloat()

        val mags = magnitudes
        if (mags == null || mags.size < 2) {
            canvas.drawText("暂无数据", 16f, h / 2, textPaint)
            return
        }

        val binHz = sampleRate.toDouble() / mags.size
        val maxBin = min((maxDisplayHz / binHz).toInt(), mags.size - 1)
        if (maxBin < 2) return

        var max = 1e-9
        for (b in 1..maxBin) if (mags[b] > max) max = mags[b]

        val step = maxOf(1, maxBin / maxOf(1, w.toInt()))
        var x = 0
        var b = 1
        while (b <= maxBin) {
            val v = (mags[b] / max).coerceIn(0.0, 1.0)
            val barH = h * sqrt(v).toFloat()
            canvas.drawRect(x.toFloat(), h - barH, (x + step).toFloat(), h, barPaint)
            x += step
            b += step
        }

        if (peakFreqHz in 1.0..maxDisplayHz) {
            val px = (peakFreqHz / maxDisplayHz * w).toFloat()
            canvas.drawLine(px, 0f, px, h, peakPaint)
            val label = "%.0f Hz".format(peakFreqHz)
            val lx = min(px + 8f, w - textPaint.measureText(label) - 4f)
            canvas.drawText(label, lx, 36f, textPaint)
        }

        canvas.drawText("0", 4f, h - 6f, textPaint)
        val maxLabel = "%.0f Hz".format(maxDisplayHz)
        canvas.drawText(maxLabel, w - textPaint.measureText(maxLabel) - 4f, h - 6f, textPaint)
    }
}