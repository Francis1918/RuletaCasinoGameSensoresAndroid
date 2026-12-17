package com.example.ruletacasinosensoresandroid

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.random.Random

enum class RouletteState {
    IDLE,
    SPINNING_OUTER_TRACK,
    DROPPING_DEFLECTORS,
    SETTLING_POCKET,
    RESULT,
    TILT_ABORTED
}

/** Lecturas de sensores que influyen en la física de un fotograma. */
data class PhysicsInput(
    /** Velocidad angular del eje Z del giroscopio (rad/s, ya con zona muerta). */
    val gyroZ: Float = 0f,
    /** Inclinación calibrada: positivo = borde superior levantado. */
    val pitchDeg: Float = 0f,
    /** Inclinación calibrada: positivo = borde derecho levantado. */
    val rollDeg: Float = 0f,
    /** Ángulo total de la mesa respecto a la base calibrada. */
    val tiltDeg: Float = 0f,
    val magnetActive: Boolean = false,
    /** Dirección del imán en la convención del plato (0° arriba, horario). */
    val magnetAngleDeg: Float = 0f,
    /** Intensidad relativa de la interferencia (≈0.6 a 1.4). */
    val magnetStrength: Float = 0f,
    val antiCheatEnabled: Boolean = true
)

/**
 * Simulación continua del plato europeo y de la bolita. No depende de Android:
 * recibe `dt` y las lecturas de sensores y notifica los eventos por [Listener].
 */
class RoulettePhysicsEngine(private val random: Random = Random.Default) {

    interface Listener {
        /** La bola ha recorrido un tramo del carril (cadencia ligada a su velocidad). */
        fun onRollTick(intensity: Float)
        fun onDeflectorHit()
        fun onPocketBounce(intensity: Float)
        fun onResult(number: Int)
        fun onTiltAborted()
    }

    var listener: Listener? = null

    var state = RouletteState.IDLE
        private set

    /** Ángulo del plato giratorio (0..360). */
    var wheelAngle = 0f
        private set

    /** Velocidad del plato en °/s (positivo = horario). */
    var wheelVelocity = 0f
        private set

    /** Ángulo de la bola en coordenadas de la mesa (0..360). */
    var ballAngle = 0f
        private set

    var ballVelocity = 0f
        private set

    /** Distancia de la bola al centro como fracción del radio exterior. */
    var ballRadius = WheelGeometry.POCKET_REST
        private set

    /** Altura del salto de la bola (0 = apoyada). */
    var ballHop = 0f
        private set

    /** Desplazamiento lateral visible causado por un imán (fracción del radio). */
    var magnetShiftX = 0f
        private set
    var magnetShiftY = 0f
        private set

    var winningNumber: Int? = null
        private set
    var winningIndex = -1
        private set

    /** Último diamante golpeado y brillo residual del golpe (1 → 0). */
    var lastDeflector = -1
        private set
    var deflectorFlash = 0f
        private set

    val isBallInPlay: Boolean
        get() = state == RouletteState.SPINNING_OUTER_TRACK ||
            state == RouletteState.DROPPING_DEFLECTORS ||
            state == RouletteState.SETTLING_POCKET

    private var stateTime = 0f
    private var roundTime = 0f
    private var tiltTime = 0f
    private var restingIndex = 0
    private var radialVelocity = 0f
    private var hopVelocity = 0f
    private var rollTravel = 0f
    private var deflectorCooldown = 0f
    private var deflectorHits = 0
    private var pocketBounces = 0
    private var capturing = false
    /** Ángulo y velocidad de la bola vistos desde el plato mientras se asienta. */
    private var relativeAngle = 0f
    private var relativeVelocity = 0f

    /** Lanza la bola en sentido contrario al plato. [strength] va de 0 a 1. */
    fun launch(strength: Float): Boolean {
        if (isBallInPlay) return false
        val power = strength.coerceIn(0f, 1f)
        if (abs(wheelVelocity) < MIN_WHEEL_AT_LAUNCH) {
            val direction = if (wheelVelocity < -1f) -1f else 1f
            wheelVelocity = direction * AUTO_WHEEL_IMPULSE
        }
        val speed = LAUNCH_MIN_SPEED + (LAUNCH_MAX_SPEED - LAUNCH_MIN_SPEED) * power +
            randomBetween(-35f, 35f)
        ballVelocity = -sign(wheelVelocity) * speed
        winningNumber = null
        winningIndex = -1
        roundTime = 0f
        tiltTime = 0f
        radialVelocity = 0f
        rollTravel = 0f
        deflectorHits = 0
        pocketBounces = 0
        capturing = false
        hopVelocity = 0.9f
        enter(RouletteState.SPINNING_OUTER_TRACK)
        return true
    }

    fun update(dt: Float, input: PhysicsInput) {
        var remaining = dt.coerceIn(0f, MAX_DT)
        // Subpasos cortos para no atravesar diamantes ni separadores a alta velocidad.
        while (remaining > 0.00001f) {
            val step = min(remaining, SUBSTEP)
            integrate(step, input)
            remaining -= step
        }
    }

    private fun integrate(h: Float, input: PhysicsInput) {
        stateTime += h
        updateWheel(h, input.gyroZ)
        updateMagnetShift(h, input)
        updateHop(h)
        deflectorFlash = max(0f, deflectorFlash - h * 3.5f)
        deflectorCooldown = max(0f, deflectorCooldown - h)

        if (isBallInPlay) {
            roundTime += h
            if (checkTilt(h, input)) return
        }

        when (state) {
            RouletteState.IDLE, RouletteState.RESULT -> rest(h)
            RouletteState.SPINNING_OUTER_TRACK -> spinOuterTrack(h, input)
            RouletteState.DROPPING_DEFLECTORS -> dropThroughDeflectors(h, input)
            RouletteState.SETTLING_POCKET -> settle(h, input)
            RouletteState.TILT_ABORTED -> coastAfterAbort(h)
        }
    }

    // ---------------------------------------------------------------- Plato

    private fun updateWheel(h: Float, gyroZ: Float) {
        // El giroscopio mide positivo en antihorario; el plato usa positivo = horario.
        val phoneSpin = -gyroZ * RAD_TO_DEG
        if (phoneSpin != 0f) {
            val target = (phoneSpin * GYRO_GAIN).coerceIn(-MAX_WHEEL_SPEED, MAX_WHEEL_SPEED)
            val sameDirection = target * wheelVelocity >= 0f || abs(wheelVelocity) < 20f
            if (sameDirection) {
                if (abs(target) > abs(wheelVelocity)) {
                    wheelVelocity += (target - wheelVelocity) * min(1f, GYRO_COUPLING * h)
                }
            } else {
                // El giro de vuelta de la mano solo frena suavemente.
                wheelVelocity += target * COUNTER_BRAKE * h
            }
        }
        wheelVelocity *= exp(-WHEEL_FRICTION * h)
        if (abs(wheelVelocity) < 2f && phoneSpin == 0f) wheelVelocity = 0f
        wheelAngle = EuropeanWheel.normalize(wheelAngle + wheelVelocity * h)
    }

    // ---------------------------------------------------------------- Bola

    private fun rest(h: Float) {
        ballRadius += (WheelGeometry.POCKET_REST - ballRadius) * min(1f, 8f * h)
        ballAngle = EuropeanWheel.normalize(wheelAngle + restingIndex * EuropeanWheel.POCKET_SWEEP)
        ballVelocity = wheelVelocity
    }

    private fun spinOuterTrack(h: Float, input: PhysicsInput) {
        ballRadius += (WheelGeometry.BALL_TRACK - ballRadius) * min(1f, 9f * h)
        applyDrag(h, TRACK_DRAG, TRACK_FRICTION)
        ballVelocity += tangentialForce(input) * h
        moveBall(h)
        emitRollTicks(h)
        if (abs(ballVelocity) <= DROP_SPEED || stateTime > MAX_TRACK_TIME) {
            radialVelocity = -0.02f
            enter(RouletteState.DROPPING_DEFLECTORS)
        }
    }

    private fun dropThroughDeflectors(h: Float, input: PhysicsInput) {
        applyDrag(h, DEFLECTOR_DRAG, DEFLECTOR_FRICTION)
        ballVelocity += tangentialForce(input) * h
        radialVelocity += (-DROP_RADIAL_SPEED - radialVelocity) * min(1f, 3f * h)
        radialVelocity += radialForce(input) * h
        if (stateTime > MAX_DEFLECTOR_TIME) radialVelocity = -0.25f

        val previousAngle = ballAngle
        moveBall(h)
        ballRadius = min(WheelGeometry.BALL_TRACK, ballRadius + radialVelocity * h)
        emitRollTicks(h)
        checkDeflectors(previousAngle)

        if (ballRadius <= WheelGeometry.ROTOR_EDGE) {
            // La bola toca el plato giratorio y recibe un empujón irregular.
            ballVelocity += randomBetween(-70f, 70f)
            hopVelocity = max(hopVelocity, 1.1f)
            listener?.onPocketBounce(0.9f)
            relativeAngle = EuropeanWheel.normalize(ballAngle - wheelAngle)
            relativeVelocity = ballVelocity - wheelVelocity
            enter(RouletteState.SETTLING_POCKET)
        }
    }

    private fun checkDeflectors(previousAngle: Float) {
        if (deflectorCooldown > 0f || deflectorHits >= MAX_DEFLECTOR_HITS) return
        if (abs(ballRadius - WheelGeometry.DEFLECTOR) > DEFLECTOR_BAND) return
        for (index in 0 until WheelGeometry.DEFLECTOR_COUNT) {
            val angle = WheelGeometry.deflectorAngle(index)
            val before = EuropeanWheel.shortestDelta(previousAngle - angle)
            val after = EuropeanWheel.shortestDelta(ballAngle - angle)
            val crossed = before * after <= 0f && abs(before) < 20f && abs(after) < 20f
            if (!crossed) continue

            deflectorHits++
            deflectorCooldown = 0.12f
            lastDeflector = index
            deflectorFlash = 1f
            radialVelocity = randomBetween(0.06f, 0.14f)
            val restitution = if (random.nextFloat() < 0.14f) {
                -randomBetween(0.35f, 0.55f)
            } else {
                randomBetween(0.62f, 0.9f)
            }
            ballVelocity *= restitution
            hopVelocity = randomBetween(1.0f, 1.7f)
            listener?.onDeflectorHit()
            return
        }
    }

    private fun settle(h: Float, input: PhysicsInput) {
        // La bola ya está sobre el rotor: su posición se integra relativa a él.
        ballRadius += (WheelGeometry.POCKET_REST - ballRadius) * min(1f, 2.6f * h)

        if (!capturing) {
            relativeVelocity *= exp(-ROTOR_DRAG * h)
            relativeVelocity += tangentialForce(input) * 0.5f * h
            var next = EuropeanWheel.normalize(relativeAngle + relativeVelocity * h)

            val overPockets = ballRadius < WheelGeometry.POCKET_OUTER + 0.012f
            val crossedFret = EuropeanWheel.pocketIndexAt(next) !=
                EuropeanWheel.pocketIndexAt(relativeAngle)
            if (overPockets && crossedFret && abs(relativeVelocity) > CAPTURE_SPEED &&
                pocketBounces < MAX_POCKET_BOUNCES
            ) {
                pocketBounces++
                hopVelocity = randomBetween(0.6f, 1.2f) * min(1f, abs(relativeVelocity) / 140f)
                if (random.nextFloat() < 0.4f) {
                    relativeVelocity = -relativeVelocity * 0.5f
                    next = relativeAngle
                } else {
                    relativeVelocity *= 0.74f
                }
                listener?.onPocketBounce(min(1f, abs(relativeVelocity) / 160f))
            }
            relativeAngle = next

            val slowEnough = abs(relativeVelocity) < CAPTURE_SPEED &&
                ballRadius < WheelGeometry.POCKET_OUTER
            if (slowEnough || stateTime > MAX_SETTLE_TIME) {
                capturing = true
                restingIndex = EuropeanWheel.pocketIndexAt(relativeAngle)
                listener?.onPocketBounce(0.5f)
            }
        } else {
            val target = restingIndex * EuropeanWheel.POCKET_SWEEP
            val delta = EuropeanWheel.shortestDelta(target - relativeAngle)
            relativeAngle = EuropeanWheel.normalize(relativeAngle + delta * min(1f, 12f * h))
            relativeVelocity = 0f
        }

        ballAngle = EuropeanWheel.normalize(wheelAngle + relativeAngle)
        ballVelocity = wheelVelocity + relativeVelocity

        if (capturing && ballHop == 0f &&
            abs(ballRadius - WheelGeometry.POCKET_REST) < 0.006f &&
            abs(EuropeanWheel.shortestDelta(restingIndex * EuropeanWheel.POCKET_SWEEP - relativeAngle)) < 0.3f
        ) {
            finishRound()
        }
    }

    private fun finishRound() {
        ballAngle = EuropeanWheel.normalize(wheelAngle + restingIndex * EuropeanWheel.POCKET_SWEEP)
        // Número ganador a partir de la diferencia angular bola - plato.
        winningIndex = EuropeanWheel.pocketIndexAt(ballAngle - wheelAngle)
        val number = EuropeanWheel.SEQUENCE[winningIndex]
        winningNumber = number
        enter(RouletteState.RESULT)
        listener?.onResult(number)
    }

    private fun checkTilt(h: Float, input: PhysicsInput): Boolean {
        // El periodo de gracia ignora la propia sacudida del lanzamiento.
        if (!input.antiCheatEnabled || roundTime < TILT_GRACE || input.tiltDeg <= TILT_LIMIT_DEG) {
            tiltTime = 0f
            return false
        }
        tiltTime += h
        if (tiltTime < TILT_HOLD) return false
        enter(RouletteState.TILT_ABORTED)
        listener?.onTiltAborted()
        return true
    }

    private fun coastAfterAbort(h: Float) {
        ballVelocity *= exp(-3f * h)
        moveBall(h)
        ballRadius += (WheelGeometry.POCKET_REST - ballRadius) * min(1f, 2f * h)
        if (stateTime > ABORT_DURATION) {
            restingIndex = EuropeanWheel.pocketIndexAt(ballAngle - wheelAngle)
            enter(RouletteState.IDLE)
        }
    }

    // ---------------------------------------------------------------- Fuerzas

    private fun applyDrag(h: Float, drag: Float, friction: Float) {
        val direction = sign(ballVelocity)
        val speed = max(0f, abs(ballVelocity) - (drag * abs(ballVelocity) + friction) * h)
        ballVelocity = direction * speed
    }

    /** Aceleración angular (°/s²) debida a la inclinación real y al imán. */
    private fun tangentialForce(input: PhysicsInput): Float {
        var force = 0f
        val slopeX = -sin(input.rollDeg * DEG_TO_RAD)
        val slopeY = -sin(input.pitchDeg * DEG_TO_RAD)
        val slope = hypot(slopeX, slopeY)
        if (slope > 0.01f) {
            val downhill = atan2(slopeX, slopeY) * RAD_TO_DEG
            force += SLOPE_ACCEL * slope * sin((downhill - ballAngle) * DEG_TO_RAD)
        }
        if (input.magnetActive) {
            force += MAGNET_ACCEL * input.magnetStrength *
                sin((input.magnetAngleDeg - ballAngle) * DEG_TO_RAD)
        }
        return force
    }

    /** Aceleración radial (positivo = hacia fuera). */
    private fun radialForce(input: PhysicsInput): Float {
        var force = 0f
        val slopeX = -sin(input.rollDeg * DEG_TO_RAD)
        val slopeY = -sin(input.pitchDeg * DEG_TO_RAD)
        val slope = hypot(slopeX, slopeY)
        if (slope > 0.01f) {
            val downhill = atan2(slopeX, slopeY) * RAD_TO_DEG
            force += SLOPE_RADIAL * slope * cos((downhill - ballAngle) * DEG_TO_RAD)
        }
        if (input.magnetActive) {
            force += MAGNET_RADIAL * input.magnetStrength *
                cos((input.magnetAngleDeg - ballAngle) * DEG_TO_RAD)
        }
        return force
    }

    private fun updateMagnetShift(h: Float, input: PhysicsInput) {
        var targetX = 0f
        var targetY = 0f
        if (input.magnetActive) {
            val amount = MAGNET_SHIFT * input.magnetStrength
            targetX = amount * sin(input.magnetAngleDeg * DEG_TO_RAD)
            targetY = amount * cos(input.magnetAngleDeg * DEG_TO_RAD)
        }
        val blend = min(1f, 7f * h)
        magnetShiftX += (targetX - magnetShiftX) * blend
        magnetShiftY += (targetY - magnetShiftY) * blend
    }

    private fun moveBall(h: Float) {
        ballAngle = EuropeanWheel.normalize(ballAngle + ballVelocity * h)
    }

    private fun emitRollTicks(h: Float) {
        rollTravel += abs(ballVelocity) * h
        if (rollTravel >= DEGREES_PER_TICK) {
            rollTravel %= DEGREES_PER_TICK
            listener?.onRollTick((abs(ballVelocity) / LAUNCH_MAX_SPEED).coerceIn(0.15f, 1f))
        }
    }

    private fun updateHop(h: Float) {
        if (ballHop <= 0f && hopVelocity <= 0f) return
        hopVelocity -= HOP_GRAVITY * h
        ballHop += hopVelocity * h
        if (ballHop <= 0f) {
            ballHop = 0f
            hopVelocity = if (hopVelocity < -0.6f) -hopVelocity * 0.4f else 0f
        }
    }

    private fun enter(next: RouletteState) {
        state = next
        stateTime = 0f
    }

    private fun randomBetween(from: Float, to: Float): Float =
        from + random.nextFloat() * (to - from)

    companion object {
        const val MAX_DT = 0.05f
        const val TILT_LIMIT_DEG = 26f

        private const val SUBSTEP = 1f / 120f
        private val RAD_TO_DEG = (180.0 / PI).toFloat()
        private val DEG_TO_RAD = (PI / 180.0).toFloat()

        private const val GYRO_GAIN = 2.0f
        private const val GYRO_COUPLING = 6f
        private const val COUNTER_BRAKE = 0.6f
        private const val WHEEL_FRICTION = 0.17f
        private const val MAX_WHEEL_SPEED = 720f
        private const val MIN_WHEEL_AT_LAUNCH = 25f
        private const val AUTO_WHEEL_IMPULSE = 120f

        private const val LAUNCH_MIN_SPEED = 640f
        private const val LAUNCH_MAX_SPEED = 960f
        private const val TRACK_DRAG = 0.22f
        private const val TRACK_FRICTION = 35f
        private const val DROP_SPEED = 250f
        private const val MAX_TRACK_TIME = 8f

        private const val DEFLECTOR_DRAG = 0.42f
        private const val DEFLECTOR_FRICTION = 28f
        private const val DROP_RADIAL_SPEED = 0.085f
        private const val DEFLECTOR_BAND = 0.024f
        private const val MAX_DEFLECTOR_HITS = 4
        private const val MAX_DEFLECTOR_TIME = 4f
        private const val DEGREES_PER_TICK = 28f

        private const val ROTOR_DRAG = 1.6f
        private const val CAPTURE_SPEED = 55f
        private const val MAX_POCKET_BOUNCES = 6
        private const val MAX_SETTLE_TIME = 3.5f

        private const val SLOPE_ACCEL = 260f
        private const val SLOPE_RADIAL = 0.22f
        private const val MAGNET_ACCEL = 210f
        private const val MAGNET_RADIAL = 0.12f
        private const val MAGNET_SHIFT = 0.038f
        private const val HOP_GRAVITY = 9f

        private const val TILT_GRACE = 0.9f
        private const val TILT_HOLD = 0.3f
        private const val ABORT_DURATION = 2.2f
    }
}
