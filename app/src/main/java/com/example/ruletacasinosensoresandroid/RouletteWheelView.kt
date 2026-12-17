package com.example.ruletacasinosensoresandroid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.toColorInt
import androidx.core.graphics.withRotation
import androidx.core.graphics.withTranslation
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Ruleta europea dibujada íntegramente con Canvas. Las capas fijas (cuenco y
 * plato) se prerenderizan una vez por tamaño; torreta, bola y efectos se dibujan
 * en cada fotograma.
 */
class RouletteWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var engine: RoulettePhysicsEngine? = null

    /** 0 = Casino Clásico, 1 = VIP Nocturno (transición animada). */
    var vipBlend = 0f
        private set
    private var vipTarget = 0f

    private var clock = 0f
    private var magnetActive = false
    private var magnetAngle = 0f
    private var pitch = 0f
    private var roll = 0f
    private var tilt = 0f

    private val density = resources.displayMetrics.density
    private var centerX = 0f
    private var centerY = 0f
    private var radius = 0f

    private var bowlClassic: Bitmap? = null
    private var bowlVip: Bitmap? = null
    private var rotorClassic: Bitmap? = null
    private var rotorVip: Bitmap? = null

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
    }

    private val winningPath = Path()
    private val tempRect = RectF()

    private val turretBasePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val turretArmPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val turretKnobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val turretDomePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val turretFinialPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ballShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val magnetGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var domeShader: SweepGradient? = null
    private val domeMatrix = Matrix()
    private val armPath = Path()

    private val colorGold = color(R.color.classic_gold)
    private val colorGoldLight = color(R.color.classic_gold_light)
    private val colorGoldDark = color(R.color.classic_gold_dark)
    private val colorNeonGold = color(R.color.vip_neon_gold)
    private val colorCyan = color(R.color.vip_cyan)
    private val colorMagenta = color(R.color.magnet_magenta)

    init {
        contentDescription = context.getString(R.string.cd_wheel)
    }

    fun setVipMode(vip: Boolean, animate: Boolean = true) {
        vipTarget = if (vip) 1f else 0f
        if (!animate) vipBlend = vipTarget
        invalidate()
    }

    /** Avanza las animaciones y programa el siguiente fotograma. */
    fun advance(dt: Float, snapshot: SensorTelemetrySnapshot) {
        clock = (clock + dt) % 3600f
        val step = dt / THEME_FADE_SECONDS
        vipBlend = if (vipTarget > vipBlend) {
            min(vipTarget, vipBlend + step)
        } else {
            maxOf(vipTarget, vipBlend - step)
        }
        magnetActive = snapshot.magnetDetected
        magnetAngle = snapshot.magnetAngleDeg
        pitch = snapshot.pitchDeg
        roll = snapshot.rollDeg
        tilt = snapshot.tiltDeg
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        centerX = w / 2f
        centerY = h / 2f
        radius = min(w, h) / 2f / 1.06f
        if (radius < 40f) return
        bowlClassic = renderBowl(vip = false)
        bowlVip = renderBowl(vip = true)
        rotorClassic = renderRotor(vip = false)
        rotorVip = renderRotor(vip = true)
        buildDynamicShaders()
        annularSector(
            winningPath, centerX, centerY,
            radius * WheelGeometry.NUMBER_OUTER, radius * WheelGeometry.POCKET_INNER,
            -90f - EuropeanWheel.POCKET_SWEEP / 2f, EuropeanWheel.POCKET_SWEEP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val game = engine
        val bowl = bowlClassic ?: return
        val wheelAngle = game?.wheelAngle ?: 0f

        drawLayers(canvas, bowl, bowlVip)

        rotorClassic?.let { rotor ->
            canvas.withRotation(wheelAngle, centerX, centerY) {
                drawLayers(this, rotor, rotorVip)
            }
        }

        if (game != null) {
            drawWinningPocket(canvas, game)
            drawDeflectorFlash(canvas, game)
        }
        drawTurret(canvas, wheelAngle)
        if (magnetActive) drawMagnetWaves(canvas)
        if (game != null) drawBall(canvas, game)
        drawLevelBubble(canvas)
    }

    private fun drawLayers(canvas: Canvas, classic: Bitmap, vip: Bitmap?) {
        val left = centerX - classic.width / 2f
        val top = centerY - classic.height / 2f
        if (vipBlend < 1f) {
            bitmapPaint.alpha = 255
            canvas.drawBitmap(classic, left, top, bitmapPaint)
        }
        if (vipBlend > 0f && vip != null) {
            bitmapPaint.alpha = (vipBlend * 255).toInt()
            canvas.drawBitmap(vip, left, top, bitmapPaint)
            bitmapPaint.alpha = 255
        }
    }

    // ------------------------------------------------------------ Capa fija

    private fun renderBowl(vip: Boolean): Bitmap {
        val side = ceil(radius * 2f * 1.08f).toInt()
        val bitmap = createBitmap(side, side)
        val canvas = Canvas(bitmap)
        val c = side / 2f
        val r = radius

        // Sombra profunda bajo la mesa.
        shaderPaint.shader = RadialGradient(
            c, c + r * 0.035f, r * 1.07f,
            intArrayOf(Color.argb(220, 0, 0, 0), Color.argb(200, 0, 0, 0), Color.TRANSPARENT),
            floatArrayOf(0f, 0.92f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(c, c + r * 0.035f, r * 1.07f, shaderPaint)

        drawRim(canvas, c, vip)

        // Carril exterior por donde rueda la bola.
        val trackColors = if (vip) {
            intArrayOf(hex("#141A24"), hex("#141A24"), hex("#04060A"), hex("#151E2C"))
        } else {
            intArrayOf(hex("#4A220F"), hex("#4A220F"), hex("#1A0903"), hex("#35170A"))
        }
        val trackStart = WheelGeometry.TRACK_INNER / WheelGeometry.TRIM_INNER
        shaderPaint.shader = RadialGradient(
            c, c, r * WheelGeometry.TRIM_INNER, trackColors,
            floatArrayOf(0f, trackStart, (trackStart + 1f) / 2f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(c, c, r * WheelGeometry.TRIM_INNER, shaderPaint)

        // Ladera del estátor con los diamantes.
        val slope = BitmapShader(
            if (vip) CasinoTextures.velvet(context) else CasinoTextures.mahogany(context),
            Shader.TileMode.MIRROR, Shader.TileMode.MIRROR
        )
        slope.setLocalMatrix(Matrix().apply { setScale(r / 430f, r / 430f) })
        shaderPaint.shader = slope
        canvas.drawCircle(c, c, r * WheelGeometry.TRACK_INNER, shaderPaint)
        val slopeInner = WheelGeometry.ROTOR_EDGE / WheelGeometry.TRACK_INNER
        shaderPaint.shader = RadialGradient(
            c, c, r * WheelGeometry.TRACK_INNER,
            intArrayOf(
                Color.argb(190, 0, 0, 0), Color.argb(190, 0, 0, 0),
                Color.argb(10, 255, 225, 170), Color.argb(120, 0, 0, 0)
            ),
            floatArrayOf(0f, slopeInner, (slopeInner + 1f) / 2f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(c, c, r * WheelGeometry.TRACK_INNER, shaderPaint)
        shaderPaint.shader = null

        metalRing(canvas, c, r * 0.89f, r * 0.873f, vip)
        metalRing(canvas, c, r * 0.795f, r * 0.785f, vip)
        metalRing(canvas, c, r * 0.692f, r * WheelGeometry.ROTOR_EDGE, vip)

        for (index in 0 until WheelGeometry.DEFLECTOR_COUNT) {
            drawDeflector(canvas, c, index, vip)
        }

        if (vip) {
            neonRing(canvas, c, r * 0.997f, colorNeonGold)
            neonRing(canvas, c, r * 0.882f, colorNeonGold)
            neonRing(canvas, c, r * 0.79f, colorCyan)
        }
        return bitmap
    }

    /** Aro exterior de caoba (o lacado obsidiana) en ocho chapas con brillo. */
    private fun drawRim(canvas: Canvas, c: Float, vip: Boolean) {
        val r = radius
        val inner = r * WheelGeometry.RIM_INNER
        val path = Path()
        for (segment in 0 until 8) {
            annularSector(path, c, c, r, inner, -90f + segment * 45f, 45.3f)
            val wood = BitmapShader(
                CasinoTextures.mahogany(context), Shader.TileMode.MIRROR, Shader.TileMode.MIRROR
            )
            wood.setLocalMatrix(Matrix().apply {
                setScale(r / 520f, r / 520f)
                postRotate(22.5f + segment * 45f)
                postTranslate(c, c)
            })
            if (vip) {
                fill.color = color(R.color.vip_obsidian)
                canvas.drawPath(path, fill)
                shaderPaint.shader = wood
                shaderPaint.alpha = 38
                canvas.drawPath(path, shaderPaint)
                shaderPaint.alpha = 255
            } else {
                shaderPaint.shader = wood
                canvas.drawPath(path, shaderPaint)
            }
        }

        val mid = r * (1f + WheelGeometry.RIM_INNER) / 2f
        val width = r - inner

        // Biselado.
        stroke.strokeWidth = width
        stroke.color = Color.BLACK
        stroke.shader = RadialGradient(
            c, c, r,
            intArrayOf(
                Color.argb(170, 0, 0, 0), Color.argb(0, 0, 0, 0), Color.argb(40, 255, 236, 200),
                Color.argb(0, 0, 0, 0), Color.argb(190, 0, 0, 0)
            ),
            floatArrayOf(WheelGeometry.RIM_INNER, 0.915f, 0.945f, 0.972f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(c, c, mid, stroke)

        // Brillo especular del barniz.
        stroke.strokeWidth = width * 0.45f
        stroke.shader = SweepGradient(
            c, c,
            intArrayOf(
                Color.TRANSPARENT, Color.argb(45, 255, 255, 255), Color.TRANSPARENT,
                Color.TRANSPARENT, Color.argb(120, 255, 255, 255), Color.TRANSPARENT,
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.125f, 0.27f, 0.48f, 0.625f, 0.78f, 1f)
        )
        canvas.drawCircle(c, c, r * 0.952f, stroke)
        stroke.shader = null

        // Juntas con filete metálico entre chapas.
        stroke.strokeWidth = r * 0.005f
        stroke.color = if (vip) colorNeonGold else colorGoldDark
        for (segment in 0 until 8) {
            canvas.withRotation(segment * 45f, c, c) {
                drawLine(c, c - r * 0.995f, c, c - inner, stroke)
            }
        }
    }

    private fun metalRing(canvas: Canvas, c: Float, outer: Float, inner: Float, vip: Boolean) {
        val light = if (vip) hex("#FFFFF3B0") else colorGoldLight
        val base = if (vip) colorNeonGold else colorGold
        val dark = if (vip) hex("#FF7A5E10") else colorGoldDark
        stroke.strokeWidth = outer - inner
        stroke.color = Color.WHITE
        stroke.shader = SweepGradient(
            c, c,
            intArrayOf(base, light, dark, base, dark, light, base, dark, base),
            null
        )
        canvas.drawCircle(c, c, (outer + inner) / 2f, stroke)
        stroke.shader = null
    }

    private fun neonRing(canvas: Canvas, c: Float, ringRadius: Float, neon: Int) {
        val widths = floatArrayOf(0.034f, 0.017f, 0.005f)
        val alphas = intArrayOf(35, 80, 255)
        for (i in widths.indices) {
            stroke.color = neon
            stroke.alpha = alphas[i]
            stroke.strokeWidth = radius * widths[i]
            canvas.drawCircle(c, c, ringRadius, stroke)
        }
        stroke.alpha = 255
    }

    private fun drawDeflector(canvas: Canvas, c: Float, index: Int, vip: Boolean) {
        val r = radius
        val angle = WheelGeometry.deflectorAngle(index)
        val radial = index % 2 == 0
        val halfWidth = r * if (radial) 0.018f else 0.038f
        val halfHeight = r * if (radial) 0.044f else 0.020f
        val y = c - r * WheelGeometry.DEFLECTOR

        val diamond = Path().apply {
            moveTo(c, y - halfHeight)
            lineTo(c + halfWidth, y)
            lineTo(c, y + halfHeight)
            lineTo(c - halfWidth, y)
            close()
        }
        // La sombra cae siempre hacia abajo a la derecha de la pantalla.
        val radians = angle * DEG_TO_RAD
        val dx = r * 0.008f
        val dy = r * 0.012f
        canvas.withRotation(angle, c, c) {
            fill.color = Color.argb(150, 0, 0, 0)
            withTranslation(
                dx * cos(radians) + dy * sin(radians),
                -dx * sin(radians) + dy * cos(radians)
            ) { drawPath(diamond, fill) }

            val shades = if (vip) {
                arrayOf("#FFFFF8D0", "#FFFFD54F", "#FFC79A1E", "#FF6B5208")
            } else {
                arrayOf("#FFFFFDF0", "#FFE3CE86", "#FFAD9140", "#FF5F4A12")
            }
            val corners = arrayOf(
                c to y - halfHeight, c - halfWidth to y, c + halfWidth to y, c to y + halfHeight
            )
            val facets = arrayOf(0 to 1, 0 to 2, 1 to 3, 2 to 3)
            val facet = Path()
            for (i in facets.indices) {
                val (first, second) = facets[i]
                facet.reset()
                facet.moveTo(c, y)
                facet.lineTo(corners[first].first, corners[first].second)
                facet.lineTo(corners[second].first, corners[second].second)
                facet.close()
                fill.color = hex(shades[i])
                drawPath(facet, fill)
            }
        }
    }

    // ------------------------------------------------------------ Plato

    private fun renderRotor(vip: Boolean): Bitmap {
        val r = radius
        val side = ceil(r * 2f * (WheelGeometry.ROTOR_EDGE + 0.004f)).toInt()
        val bitmap = createBitmap(side, side)
        val canvas = Canvas(bitmap)
        val c = side / 2f
        val sweep = EuropeanWheel.POCKET_SWEEP
        val path = Path()

        val numberOuter = r * WheelGeometry.NUMBER_OUTER
        val pocketOuter = r * WheelGeometry.POCKET_OUTER
        val pocketInner = r * WheelGeometry.POCKET_INNER

        for (i in 0 until EuropeanWheel.POCKET_COUNT) {
            val base = pocketColor(EuropeanWheel.SEQUENCE[i], vip)
            val start = -90f + i * sweep - sweep / 2f
            fill.color = base
            annularSector(path, c, c, numberOuter, pocketOuter, start, sweep + 0.2f)
            canvas.drawPath(path, fill)
            fill.color = darken(base, if (vip) 0.8f else 0.62f)
            annularSector(path, c, c, pocketOuter, pocketInner, start, sweep + 0.2f)
            canvas.drawPath(path, fill)
        }

        // Volumen: brillo en el anillo de números y fondo hundido en las casillas.
        val innerStop = WheelGeometry.POCKET_INNER / WheelGeometry.NUMBER_OUTER
        val outerStop = WheelGeometry.POCKET_OUTER / WheelGeometry.NUMBER_OUTER
        shaderPaint.shader = RadialGradient(
            c, c, numberOuter,
            intArrayOf(
                Color.argb(190, 0, 0, 0), Color.argb(190, 0, 0, 0), Color.argb(20, 0, 0, 0),
                Color.argb(100, 0, 0, 0), Color.argb(if (vip) 55 else 35, 255, 255, 255),
                Color.argb(70, 0, 0, 0)
            ),
            floatArrayOf(0f, innerStop, outerStop - 0.02f, outerStop, (outerStop + 1f) / 2f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(c, c, numberOuter, shaderPaint)
        shaderPaint.shader = null

        // Números orientados radialmente.
        textPaint.textSize = r * 0.06f
        textPaint.color = if (vip) hex("#FFFFF4C2") else Color.WHITE
        if (vip) {
            textPaint.setShadowLayer(r * 0.018f, 0f, 0f, colorNeonGold)
        } else {
            textPaint.setShadowLayer(r * 0.008f, 0f, r * 0.004f, Color.BLACK)
        }
        val textRadius = r * (WheelGeometry.NUMBER_OUTER + WheelGeometry.POCKET_OUTER) / 2f
        val baseline = c - textRadius - (textPaint.ascent() + textPaint.descent()) / 2f
        for (i in 0 until EuropeanWheel.POCKET_COUNT) {
            canvas.withRotation(i * sweep, c, c) {
                drawText(EuropeanWheel.SEQUENCE[i].toString(), c, baseline, textPaint)
            }
        }
        textPaint.clearShadowLayer()

        // Separadores dorados de números y de casillas.
        for (i in 0 until EuropeanWheel.POCKET_COUNT) {
            canvas.withRotation(i * sweep + sweep / 2f, c, c) {
                stroke.color = if (vip) colorNeonGold else colorGold
                stroke.strokeWidth = r * 0.004f
                drawLine(c, c - numberOuter, c, c - pocketOuter, stroke)
                stroke.color = if (vip) hex("#FF8A6D12") else colorGoldDark
                stroke.strokeWidth = r * 0.012f
                drawLine(c, c - pocketOuter, c, c - pocketInner, stroke)
                stroke.color = if (vip) hex("#FFFFF3B0") else colorGoldLight
                stroke.strokeWidth = r * 0.004f
                drawLine(c, c - pocketOuter, c, c - pocketInner, stroke)
            }
        }

        // Cono central.
        val coneShader = BitmapShader(
            CasinoTextures.mahogany(context), Shader.TileMode.MIRROR, Shader.TileMode.MIRROR
        )
        coneShader.setLocalMatrix(Matrix().apply { setScale(r / 380f, r / 380f) })
        if (vip) {
            fill.color = color(R.color.vip_velvet)
            canvas.drawCircle(c, c, pocketInner, fill)
        } else {
            shaderPaint.shader = coneShader
            canvas.drawCircle(c, c, pocketInner, shaderPaint)
        }
        shaderPaint.shader = RadialGradient(
            c - r * 0.08f, c - r * 0.1f, pocketInner * 1.35f,
            intArrayOf(
                Color.argb(if (vip) 90 else 80, 200, 215, 255),
                Color.argb(0, 0, 0, 0),
                Color.argb(180, 0, 0, 0)
            ),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(c, c, pocketInner, shaderPaint)
        shaderPaint.shader = null

        metalRing(canvas, c, r * WheelGeometry.ROTOR_EDGE, numberOuter, vip)
        metalRing(canvas, c, pocketOuter + r * 0.006f, pocketOuter - r * 0.004f, vip)
        metalRing(canvas, c, pocketInner + r * 0.008f, pocketInner - r * 0.008f, vip)
        metalRing(canvas, c, r * 0.355f, r * 0.346f, vip)
        metalRing(canvas, c, r * 0.212f, r * 0.205f, vip)
        if (vip) {
            neonRing(canvas, c, r * 0.405f, colorCyan)
            neonRing(canvas, c, pocketInner, colorNeonGold)
        }
        return bitmap
    }

    private fun pocketColor(number: Int, vip: Boolean): Int = color(
        when (EuropeanWheel.colorOf(number)) {
            PocketColor.RED -> if (vip) R.color.vip_red else R.color.pocket_red
            PocketColor.BLACK -> if (vip) R.color.vip_black else R.color.pocket_black
            PocketColor.GREEN -> if (vip) R.color.vip_green else R.color.pocket_green
        }
    )

    // ------------------------------------------------------------ Elementos vivos

    private fun buildDynamicShaders() {
        val r = radius
        turretBasePaint.shader = RadialGradient(
            centerX - r * 0.05f, centerY - r * 0.06f, r * 0.24f,
            intArrayOf(hex("#FFFFE2AE"), hex("#FFB87A38"), hex("#FF43240D")),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        val armHalf = r * 0.024f
        turretArmPaint.shader = LinearGradient(
            centerX - armHalf, 0f, centerX + armHalf, 0f,
            intArrayOf(hex("#FF5A3210"), hex("#FFFFE0A3"), hex("#FFB5793A"), hex("#FF3C200B")),
            floatArrayOf(0f, 0.32f, 0.62f, 1f), Shader.TileMode.CLAMP
        )
        val knobY = centerY - r * KNOB_DISTANCE
        turretKnobPaint.shader = RadialGradient(
            centerX - r * 0.012f, knobY - r * 0.012f, r * 0.048f,
            intArrayOf(hex("#FFFFF2D0"), hex("#FFC08240"), hex("#FF3C200B")),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        domeShader = SweepGradient(
            centerX, centerY,
            intArrayOf(
                hex("#FF6B3D16"), hex("#FFFFE6B0"), hex("#FFA8682C"), hex("#FF4A2a0E"),
                hex("#FFE8B76A"), hex("#FF7A4A1C"), hex("#FFFFD995"), hex("#FF6B3D16")
            ),
            null
        ).also { turretDomePaint.shader = it }
        turretFinialPaint.shader = RadialGradient(
            centerX - r * 0.012f, centerY - r * 0.014f, r * 0.05f,
            intArrayOf(Color.WHITE, colorGold, hex("#FF4A3306")),
            floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP
        )
        armPath.reset()
        armPath.moveTo(centerX - armHalf, centerY - r * 0.06f)
        armPath.lineTo(centerX - armHalf * 0.55f, centerY - r * KNOB_DISTANCE)
        armPath.lineTo(centerX + armHalf * 0.55f, centerY - r * KNOB_DISTANCE)
        armPath.lineTo(centerX + armHalf, centerY - r * 0.06f)
        armPath.close()

        val ball = r * WheelGeometry.BALL_SIZE
        ballPaint.shader = RadialGradient(
            -ball * 0.35f, -ball * 0.4f, ball * 1.65f,
            intArrayOf(Color.WHITE, hex("#FFEDE6D2"), hex("#FF9C968A"), hex("#FF4C4943")),
            floatArrayOf(0f, 0.34f, 0.74f, 1f), Shader.TileMode.CLAMP
        )
        ballShadowPaint.shader = RadialGradient(
            0f, 0f, ball * 1.35f,
            intArrayOf(Color.BLACK, Color.argb(170, 0, 0, 0), Color.TRANSPARENT),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        flashPaint.shader = RadialGradient(
            0f, 0f, r * 0.085f,
            intArrayOf(Color.WHITE, Color.argb(160, 255, 213, 79), Color.TRANSPARENT),
            floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP
        )
        magnetGlowPaint.shader = RadialGradient(
            0f, 0f, r * 0.13f,
            intArrayOf(colorMagenta, Color.argb(90, 255, 79, 216), Color.TRANSPARENT),
            floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP
        )
    }

    private fun drawWinningPocket(canvas: Canvas, game: RoulettePhysicsEngine) {
        if (game.state != RouletteState.RESULT || game.winningIndex < 0) return
        val pulse = 0.5f + 0.5f * sin(clock * 6f)
        canvas.withRotation(
            game.wheelAngle + game.winningIndex * EuropeanWheel.POCKET_SWEEP, centerX, centerY
        ) {
            fill.color = colorNeonGold
            fill.alpha = (45 + 75 * pulse).toInt()
            drawPath(winningPath, fill)
            stroke.color = colorNeonGold
            stroke.alpha = (40 + 70 * pulse).toInt()
            stroke.strokeWidth = radius * 0.034f
            drawPath(winningPath, stroke)
            stroke.alpha = 255
            stroke.strokeWidth = radius * 0.009f
            drawPath(winningPath, stroke)
            fill.alpha = 255
        }
    }

    private fun drawDeflectorFlash(canvas: Canvas, game: RoulettePhysicsEngine) {
        if (game.deflectorFlash <= 0f || game.lastDeflector < 0) return
        val angle = WheelGeometry.deflectorAngle(game.lastDeflector) * DEG_TO_RAD
        val distance = radius * WheelGeometry.DEFLECTOR
        canvas.withTranslation(
            centerX + distance * sin(angle), centerY - distance * cos(angle)
        ) {
            flashPaint.alpha = (game.deflectorFlash * 230).toInt()
            drawCircle(0f, 0f, radius * 0.085f, flashPaint)
        }
    }

    /** Torreta de bronce con cuatro brazos; los reflejos quedan fijos en la sala. */
    private fun drawTurret(canvas: Canvas, wheelAngle: Float) {
        val r = radius

        // Sombra proyectada.
        fill.color = Color.argb(110, 0, 0, 0)
        canvas.drawCircle(centerX + r * 0.018f, centerY + r * 0.028f, r * 0.17f, fill)
        canvas.withTranslation(r * 0.018f, r * 0.028f) {
            withRotation(wheelAngle, centerX, centerY) {
                repeat(4) {
                    withRotation(it * 90f, centerX, centerY) {
                        drawPath(armPath, fill)
                        drawCircle(centerX, centerY - r * KNOB_DISTANCE, r * 0.038f, fill)
                    }
                }
            }
        }

        canvas.drawCircle(centerX, centerY, r * 0.165f, turretBasePaint)
        stroke.color = if (vipBlend > 0.5f) colorNeonGold else colorGold
        stroke.strokeWidth = r * 0.008f
        canvas.drawCircle(centerX, centerY, r * 0.165f, stroke)
        stroke.strokeWidth = r * 0.004f
        canvas.drawCircle(centerX, centerY, r * 0.128f, stroke)

        canvas.withRotation(wheelAngle, centerX, centerY) {
            repeat(4) {
                withRotation(it * 90f, centerX, centerY) {
                    drawPath(armPath, turretArmPaint)
                    drawCircle(centerX, centerY - r * KNOB_DISTANCE, r * 0.036f, turretKnobPaint)
                }
            }
        }

        domeShader?.let {
            domeMatrix.setRotate(wheelAngle * 0.15f - 30f, centerX, centerY)
            it.setLocalMatrix(domeMatrix)
        }
        canvas.drawCircle(centerX, centerY, r * 0.092f, turretDomePaint)
        stroke.strokeWidth = r * 0.006f
        canvas.drawCircle(centerX, centerY, r * 0.092f, stroke)
        canvas.drawCircle(centerX, centerY, r * 0.042f, turretFinialPaint)

        if (vipBlend > 0f) {
            stroke.color = colorCyan
            stroke.alpha = (vipBlend * (60 + 40 * sin(clock * 2.4f))).toInt()
            stroke.strokeWidth = r * 0.02f
            canvas.drawCircle(centerX, centerY, r * 0.182f, stroke)
            stroke.alpha = 255
        }
    }

    private fun drawBall(canvas: Canvas, game: RoulettePhysicsEngine) {
        val r = radius
        val angle = game.ballAngle * DEG_TO_RAD
        val distance = r * game.ballRadius
        val x = centerX + distance * sin(angle) + game.magnetShiftX * r
        val y = centerY - distance * cos(angle) - game.magnetShiftY * r

        // Altura: la bola proyecta más sombra cuanto más arriba de la ladera va.
        val climb = ((game.ballRadius - WheelGeometry.POCKET_REST) /
            (WheelGeometry.BALL_TRACK - WheelGeometry.POCKET_REST)).coerceIn(0f, 1f)
        val height = climb + game.ballHop * 4f
        val ball = r * WheelGeometry.BALL_SIZE
        val offset = r * (0.008f + 0.022f * height)

        canvas.withTranslation(x + offset, y + offset * 1.3f) {
            ballShadowPaint.alpha = (185 - 60 * min(1f, height)).toInt()
            drawCircle(0f, 0f, ball * (1.2f + 0.15f * height), ballShadowPaint)
        }
        canvas.withTranslation(x, y - game.ballHop * r * 0.2f) {
            val zoom = 1f + game.ballHop * 1.3f
            scale(zoom, zoom)
            drawCircle(0f, 0f, ball, ballPaint)
            if (magnetActive) {
                stroke.color = colorMagenta
                stroke.alpha = (130 + 100 * sin(clock * 12f)).toInt()
                stroke.strokeWidth = r * 0.007f
                drawCircle(0f, 0f, ball * 1.4f, stroke)
                stroke.alpha = 255
            }
            fill.color = Color.WHITE
            drawCircle(-ball * 0.32f, -ball * 0.36f, ball * 0.2f, fill)
        }
    }

    /** Ondas electromagnéticas que entran desde el borde donde está el imán. */
    private fun drawMagnetWaves(canvas: Canvas) {
        val r = radius
        val angle = magnetAngle * DEG_TO_RAD
        val sourceX = centerX + r * sin(angle)
        val sourceY = centerY - r * cos(angle)
        // Arco orientado hacia el centro (Canvas mide desde las 3 en punto).
        val facing = magnetAngle + 180f - 90f

        canvas.withTranslation(sourceX, sourceY) {
            drawCircle(0f, 0f, r * 0.13f, magnetGlowPaint)
        }
        for (i in 0 until 4) {
            val progress = (clock * 1.1f + i / 4f) % 1f
            val wave = r * (0.07f + 0.5f * progress)
            tempRect.set(sourceX - wave, sourceY - wave, sourceX + wave, sourceY + wave)
            stroke.color = if (i % 2 == 0) colorMagenta else colorCyan
            stroke.alpha = ((1f - progress) * 235).toInt()
            stroke.strokeWidth = r * (0.006f + 0.016f * (1f - progress))
            canvas.drawArc(tempRect, facing - 55f, 110f, false, stroke)
        }
        tempRect.set(centerX - r, centerY - r, centerX + r, centerY + r)
        stroke.color = colorMagenta
        stroke.alpha = (150 + 100 * sin(clock * 9f)).toInt()
        stroke.strokeWidth = r * 0.022f
        canvas.drawArc(tempRect, magnetAngle - 90f - 22f, 44f, false, stroke)
        stroke.alpha = 255
    }

    /** Burbuja de nivel en la esquina: se desplaza hacia el borde más alto. */
    private fun drawLevelBubble(canvas: Canvas) {
        val outer = 22f * density
        val bubble = outer * 0.27f
        val x = outer + 6f * density
        val y = outer + 6f * density

        fill.color = Color.argb(150, 0, 0, 0)
        canvas.drawCircle(x, y, outer, fill)
        stroke.strokeWidth = 1.5f * density
        stroke.color = if (tilt > RoulettePhysicsEngine.TILT_LIMIT_DEG) {
            color(R.color.alert_red)
        } else {
            colorGold
        }
        canvas.drawCircle(x, y, outer, stroke)
        stroke.strokeWidth = density
        stroke.alpha = 110
        canvas.drawCircle(x, y, bubble * 1.35f, stroke)
        canvas.drawLine(x - outer, y, x + outer, y, stroke)
        canvas.drawLine(x, y - outer, x, y + outer, stroke)
        stroke.alpha = 255

        var dx = roll / BUBBLE_RANGE_DEG
        var dy = -pitch / BUBBLE_RANGE_DEG
        val length = hypot(dx, dy)
        if (length > 1f) {
            dx /= length
            dy /= length
        }
        val travel = outer - bubble - 2f * density
        fill.color = when {
            tilt > RoulettePhysicsEngine.TILT_LIMIT_DEG -> color(R.color.alert_red)
            tilt > 8f -> color(R.color.accel_amber)
            else -> color(R.color.win_green)
        }
        canvas.drawCircle(x + dx * travel, y + dy * travel, bubble, fill)
        fill.color = Color.argb(190, 255, 255, 255)
        canvas.drawCircle(
            x + dx * travel - bubble * 0.3f, y + dy * travel - bubble * 0.3f,
            bubble * 0.28f, fill
        )

        textPaint.textSize = 10f * density
        textPaint.color = color(R.color.text_primary)
        textPaint.setShadowLayer(3f * density, 0f, 0f, Color.BLACK)
        canvas.drawText("${tilt.roundToInt()}°", x, y + outer + 12f * density, textPaint)
        textPaint.clearShadowLayer()
    }

    // ------------------------------------------------------------ Utilidades

    private fun annularSector(
        path: Path,
        cx: Float,
        cy: Float,
        outer: Float,
        inner: Float,
        start: Float,
        sweep: Float
    ) {
        path.reset()
        tempRect.set(cx - outer, cy - outer, cx + outer, cy + outer)
        path.arcTo(tempRect, start, sweep, true)
        tempRect.set(cx - inner, cy - inner, cx + inner, cy + inner)
        path.arcTo(tempRect, start + sweep, -sweep, false)
        path.close()
    }

    private fun color(id: Int): Int = ContextCompat.getColor(context, id)

    private fun hex(value: String): Int = value.toColorInt()

    private fun darken(color: Int, factor: Float): Int = Color.rgb(
        (Color.red(color) * factor).toInt(),
        (Color.green(color) * factor).toInt(),
        (Color.blue(color) * factor).toInt()
    )

    private companion object {
        const val THEME_FADE_SECONDS = 0.9f
        const val KNOB_DISTANCE = 0.29f
        const val BUBBLE_RANGE_DEG = 30f
        val DEG_TO_RAD = (PI / 180.0).toFloat()
    }
}
