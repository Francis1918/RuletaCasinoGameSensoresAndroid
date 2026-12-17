package com.example.ruletacasinosensoresandroid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/** Texturas de casino generadas por código, una sola vez por proceso. */
object CasinoTextures {

    private var mahoganyCache: Bitmap? = null
    private var feltCache: Bitmap? = null
    private var velvetCache: Bitmap? = null

    /** Veta de caoba barnizada. */
    fun mahogany(context: Context): Bitmap = mahoganyCache ?: createMahogany(
        512,
        dark = ContextCompat.getColor(context, R.color.classic_mahogany_dark),
        middle = ContextCompat.getColor(context, R.color.classic_mahogany),
        light = ContextCompat.getColor(context, R.color.classic_mahogany_light)
    ).also { mahoganyCache = it }

    /** Paño de fieltro verde esmeralda (modo Clásico). */
    fun felt(context: Context): Bitmap = feltCache ?: createCloth(
        256, ContextCompat.getColor(context, R.color.classic_felt),
        mottling = 0.16f, grain = 0.22f, seed = 11
    ).also { feltCache = it }

    /** Terciopelo carbón (modo VIP Nocturno). */
    fun velvet(context: Context): Bitmap = velvetCache ?: createCloth(
        256, ContextCompat.getColor(context, R.color.vip_velvet),
        mottling = 0.55f, grain = 0.30f, seed = 23
    ).also { velvetCache = it }

    /** Ruido de valor periódico, para que las texturas se puedan repetir. */
    private class ValueNoise(seed: Int) {
        private val grid = Random(seed).let { random ->
            FloatArray(SIZE * SIZE) { random.nextFloat() }
        }

        fun sample(x: Float, y: Float, periodX: Int, periodY: Int): Float {
            val x0 = floor(x).toInt()
            val y0 = floor(y).toInt()
            val tx = smooth(x - x0)
            val ty = smooth(y - y0)
            val a = value(x0, y0, periodX, periodY)
            val b = value(x0 + 1, y0, periodX, periodY)
            val c = value(x0, y0 + 1, periodX, periodY)
            val d = value(x0 + 1, y0 + 1, periodX, periodY)
            val top = a + (b - a) * tx
            val bottom = c + (d - c) * tx
            return top + (bottom - top) * ty
        }

        private fun value(x: Int, y: Int, periodX: Int, periodY: Int): Float =
            grid[Math.floorMod(y, periodY) * SIZE + Math.floorMod(x, periodX)]

        private fun smooth(t: Float) = t * t * (3f - 2f * t)

        private companion object {
            const val SIZE = 128
        }
    }

    private fun createMahogany(size: Int, dark: Int, middle: Int, light: Int): Bitmap {
        val noise = ValueNoise(7)
        val random = Random(19)
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            val v = y / size.toFloat()
            for (x in 0 until size) {
                val u = x / size.toFloat()
                // Ondulación de la veta.
                val warp = noise.sample(u * 6f, v * 3f, 6, 3) * 2.2f +
                    noise.sample(u * 16f, v * 9f, 16, 9) * 0.55f
                val band = sin((v * 9f + warp) * 2f * PI.toFloat())
                val fiber = noise.sample(u * 5f, v * 120f, 5, 120)
                val line = abs((v * 27f + warp * 1.6f) % 1f - 0.5f) * 2f

                var tone = 0.5f + band * 0.2f + (fiber - 0.5f) * 0.6f
                if (line < 0.16f) tone -= (0.16f - line) * 1.7f
                if (random.nextFloat() < 0.006f) tone -= 0.28f
                tone = tone.coerceIn(0f, 1f)

                pixels[y * size + x] = if (tone < 0.5f) {
                    mix(dark, middle, tone * 2f)
                } else {
                    mix(middle, light, (tone - 0.5f) * 2f)
                }
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun createCloth(
        size: Int,
        base: Int,
        mottling: Float,
        grain: Float,
        seed: Int
    ): Bitmap {
        val noise = ValueNoise(seed)
        val random = Random(seed * 31)
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            val v = y / size.toFloat()
            for (x in 0 until size) {
                val u = x / size.toFloat()
                val cloud = noise.sample(u * 8f, v * 8f, 8, 8) * 0.65f +
                    noise.sample(u * 32f, v * 32f, 32, 32) * 0.35f
                val factor = 1f + (cloud - 0.5f) * mottling + (random.nextFloat() - 0.5f) * grain
                pixels[y * size + x] = scale(base, factor)
            }
        }
        val bitmap = createBitmap(size, size)
        bitmap.setPixels(pixels, 0, size, 0, 0, size, size)

        // Fibras cortas del paño.
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1f }
        repeat(1500) {
            val x = random.nextFloat() * size
            val y = random.nextFloat() * size
            val angle = random.nextFloat() * PI.toFloat()
            val length = 2f + random.nextFloat() * 4f
            paint.color = if (random.nextBoolean()) Color.WHITE else Color.BLACK
            paint.alpha = 14
            canvas.drawLine(x, y, x + cos(angle) * length, y + sin(angle) * length, paint)
        }
        return bitmap
    }

    private fun mix(from: Int, to: Int, t: Float): Int = Color.rgb(
        (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt(),
        (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt(),
        (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
    )

    private fun scale(color: Int, factor: Float): Int = Color.rgb(
        (Color.red(color) * factor).toInt().coerceIn(0, 255),
        (Color.green(color) * factor).toInt().coerceIn(0, 255),
        (Color.blue(color) * factor).toInt().coerceIn(0, 255)
    )
}

/**
 * Fondo de toda la pantalla: paño de fieltro que se funde suavemente con
 * terciopelo ([blend] 0 = Clásico, 1 = VIP).
 */
class CasinoBackgroundDrawable(context: Context) : Drawable() {

    private val feltPaint = Paint().apply {
        shader = BitmapShader(
            CasinoTextures.felt(context), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }
    private val velvetPaint = Paint().apply {
        shader = BitmapShader(
            CasinoTextures.velvet(context), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }
    private val vignettePaint = Paint(Paint.DITHER_FLAG)

    var blend = 0f
        set(value) {
            if (abs(field - value) < 0.002f && value != 0f && value != 1f) return
            if (field == value) return
            field = value
            invalidateSelf()
        }

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        if (bounds.isEmpty) return
        vignettePaint.shader = RadialGradient(
            bounds.exactCenterX(),
            bounds.exactCenterY(),
            hypot(bounds.width().toFloat(), bounds.height().toFloat()) * 0.55f,
            intArrayOf(Color.TRANSPARENT, Color.argb(60, 0, 0, 0), Color.argb(200, 0, 0, 0)),
            floatArrayOf(0.25f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        if (blend < 1f) canvas.drawRect(bounds, feltPaint)
        if (blend > 0f) {
            velvetPaint.alpha = (blend * 255).toInt()
            canvas.drawRect(bounds, velvetPaint)
        }
        canvas.drawRect(bounds, vignettePaint)
    }

    override fun setAlpha(alpha: Int) {
        feltPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        feltPaint.colorFilter = colorFilter
        velvetPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
