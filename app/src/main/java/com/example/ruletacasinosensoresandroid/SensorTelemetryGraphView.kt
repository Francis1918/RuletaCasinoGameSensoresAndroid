package com.example.ruletacasinosensoresandroid

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

/**
 * Mini osciloscopio con tres curvas: giroscopio Z (cian), aceleración lineal
 * (ámbar) y anomalía magnética (magenta). El cero está en la línea central.
 */
class SensorTelemetryGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private class Series(val label: String, val color: Int, val fullScale: Float) {
        val values = FloatArray(CAPACITY)
        val path = Path()
    }

    private val series = listOf(
        Series(
            context.getString(R.string.graph_gyro),
            ContextCompat.getColor(context, R.color.vip_cyan), 6f
        ),
        Series(
            context.getString(R.string.graph_accel),
            ContextCompat.getColor(context, R.color.accel_amber), 25f
        ),
        Series(
            context.getString(R.string.graph_magnet),
            ContextCompat.getColor(context, R.color.magnet_magenta), 150f
        )
    )

    private var head = 0
    private var count = 0
    private val density = resources.displayMetrics.density

    private val gridPaint = Paint().apply {
        color = Color.argb(45, 255, 255, 255)
        strokeWidth = density
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9.5f * density
    }
    private val backgroundPaint = Paint().apply { color = Color.argb(150, 0, 0, 0) }

    fun addSample(gyroZ: Float, linearAcceleration: Float, magneticAnomaly: Float) {
        series[0].values[head] = gyroZ
        series[1].values[head] = linearAcceleration
        series[2].values[head] = magneticAnomaly
        head = (head + 1) % CAPACITY
        if (count < CAPACITY) count++
        if (isShown) postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, backgroundPaint)

        val legendHeight = 14f * density
        val middle = legendHeight + (h - legendHeight) / 2f
        val half = (h - legendHeight) / 2f - 2f * density

        for (i in -2..2) {
            val y = middle + half * i / 2f
            canvas.drawLine(0f, y, w, y, gridPaint)
        }
        for (i in 1 until 8) {
            val x = w * i / 8f
            canvas.drawLine(x, legendHeight, x, h, gridPaint)
        }

        var legendX = 6f * density
        for (line in series) {
            labelPaint.color = line.color
            canvas.drawCircle(legendX + 3f * density, 7.5f * density, 3f * density, labelPaint)
            canvas.drawText(line.label, legendX + 9f * density, 11f * density, labelPaint)
            legendX += labelPaint.measureText(line.label) + 20f * density
        }

        if (count < 2) return
        val step = w / (CAPACITY - 1)
        val oldest = (head - count + CAPACITY) % CAPACITY
        val startX = w - step * (count - 1)
        for (line in series) {
            val path = line.path
            path.reset()
            var previousX = startX
            var previousY = toY(line.values[oldest], line.fullScale, middle, half)
            path.moveTo(previousX, previousY)
            // Curvas suaves pasando por los puntos medios.
            for (i in 1 until count) {
                val x = startX + step * i
                val y = toY(line.values[(oldest + i) % CAPACITY], line.fullScale, middle, half)
                path.quadTo(previousX, previousY, (previousX + x) / 2f, (previousY + y) / 2f)
                previousX = x
                previousY = y
            }
            path.lineTo(previousX, previousY)
            curvePaint.color = line.color
            canvas.drawPath(path, curvePaint)
        }
    }

    private fun toY(value: Float, fullScale: Float, middle: Float, half: Float): Float =
        middle - (value / fullScale).coerceIn(-1f, 1f) * half

    private companion object {
        const val CAPACITY = 160
    }
}
