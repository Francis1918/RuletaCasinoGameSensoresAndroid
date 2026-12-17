package com.example.ruletacasinosensoresandroid

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/** Los cuatro sensores físicos que usa el juego. */
enum class RouletteSensorKind(val type: Int) {
    GYROSCOPE(Sensor.TYPE_GYROSCOPE),
    ACCELEROMETER(Sensor.TYPE_ACCELEROMETER),
    MAGNETOMETER(Sensor.TYPE_MAGNETIC_FIELD),
    LIGHT(Sensor.TYPE_LIGHT)
}

data class Vector3(val x: Float = 0f, val y: Float = 0f, val z: Float = 0f) {
    val magnitude: Float get() = sqrt(x * x + y * y + z * z)
}

/** Fotografía inmutable del estado de los sensores en un instante. */
data class SensorTelemetrySnapshot(
    val listening: Boolean,
    val samplingPeriodUs: Int,
    val available: Set<RouletteSensorKind>,
    val active: Set<RouletteSensorKind>,
    val gyro: Vector3,
    /** Eje Z del giroscopio con zona muerta aplicada (rad/s). */
    val gyroZ: Float,
    val accelRaw: Vector3,
    val gravity: Vector3,
    val linear: Vector3,
    val linearMagnitude: Float,
    val pitchDeg: Float,
    val rollDeg: Float,
    val tiltDeg: Float,
    val magnetic: Vector3,
    val magneticMagnitude: Float,
    val magneticBaseline: Float,
    val magneticAnomaly: Float,
    /** Dirección del imán en pantalla (0° arriba, horario). */
    val magnetAngleDeg: Float,
    val magnetStrength: Float,
    val magnetDetected: Boolean,
    val headingDeg: Float?,
    val lux: Float?,
    /** Falso si no hay sensor de luz o nunca ha salido de 0 lux. */
    val lightUsable: Boolean
)

/**
 * Encapsula [SensorManager] para giroscopio, acelerómetro, magnetómetro y luz.
 * Debe arrancarse en `onResume()` y detenerse en `onPause()`.
 */
class RouletteSensorController(context: Context) : SensorEventListener {

    /** Se invoca (en el hilo principal) al detectar una sacudida firme; 0..1. */
    var onShake: ((Float) -> Unit)? = null

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val sensors: Map<RouletteSensorKind, Sensor> = buildMap {
        for (kind in RouletteSensorKind.entries) {
            sensorManager?.getDefaultSensor(kind.type)?.let { put(kind, it) }
        }
    }

    private val active = mutableSetOf<RouletteSensorKind>()
    private var listening = false
    private var samplingPeriod = SensorManager.SENSOR_DELAY_GAME

    private val gyro = FloatArray(3)
    private val accel = FloatArray(3)
    private val gravity = FloatArray(3)
    private val linear = FloatArray(3)
    private var gravityReady = false
    private var accelSamples = 0
    private var lastShakeTime = 0L

    // Base calibrada de la mesa (por defecto, plana sobre la superficie).
    private val reference = floatArrayOf(0f, 0f, 1f)
    private var pitchZero = 0f
    private var rollZero = 0f

    private val magnetic = FloatArray(3)
    private var magneticReady = false
    private var baselineReady = false
    private var baselineMagnitude = DEFAULT_EARTH_FIELD
    private val baselineVector = FloatArray(3)
    private var baselineVectorReady = false
    private var baselineSum = 0f
    private var baselineCount = 0
    private var magnetDetected = false

    private var lux: Float? = null
    private var lightSeenNonZero = false

    private val rotationMatrix = FloatArray(9)
    private val inclinationMatrix = FloatArray(9)
    private val orientation = FloatArray(3)

    fun start(samplingPeriodUs: Int) {
        samplingPeriod = samplingPeriodUs
        if (listening) stop()
        val manager = sensorManager ?: return
        for ((kind, sensor) in sensors) {
            if (manager.registerListener(this, sensor, samplingPeriodUs)) active.add(kind)
        }
        listening = true
    }

    fun stop() {
        sensorManager?.unregisterListener(this)
        active.clear()
        listening = false
        // Al reanudar se reinicia el filtro para no confundirlo con una sacudida.
        gravityReady = false
        accelSamples = 0
        gyro.fill(0f)
        linear.fill(0f)
    }

    /** Cambia la frecuencia de muestreo en caliente. */
    fun setSamplingPeriod(samplingPeriodUs: Int) {
        samplingPeriod = samplingPeriodUs
        if (listening) start(samplingPeriodUs)
    }

    /**
     * Fija la inclinación actual como 0° y el campo magnético actual como línea
     * base. Devuelve falso si todavía no hay ninguna lectura que calibrar.
     */
    fun calibrateBaseline(): Boolean {
        var calibrated = false
        if (gravityReady) {
            val norm = norm(gravity)
            if (norm > 1f) {
                for (i in 0..2) reference[i] = gravity[i] / norm
                pitchZero = rawPitch()
                rollZero = rawRoll()
                calibrated = true
            }
        }
        if (magneticReady) {
            baselineMagnitude = norm(magnetic)
            magnetic.copyInto(baselineVector)
            baselineVectorReady = true
            baselineReady = true
            magnetDetected = false
            calibrated = true
        }
        return calibrated
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> event.values.copyInto(gyro, 0, 0, 3)
            Sensor.TYPE_ACCELEROMETER -> onAccelerometer(event.values)
            Sensor.TYPE_MAGNETIC_FIELD -> onMagneticField(event.values)
            Sensor.TYPE_LIGHT -> {
                val value = event.values[0]
                lux = value
                if (value > 0f) lightSeenNonZero = true
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun onAccelerometer(values: FloatArray) {
        values.copyInto(accel, 0, 0, 3)
        if (!gravityReady) {
            accel.copyInto(gravity)
            gravityReady = true
        }
        for (i in 0..2) {
            // Paso bajo (gravedad) y paso alto (aceleración lineal).
            gravity[i] = ALPHA * gravity[i] + (1f - ALPHA) * accel[i]
            linear[i] = accel[i] - gravity[i]
        }
        accelSamples++

        val magnitude = norm(linear)
        val now = SystemClock.elapsedRealtime()
        if (accelSamples > SETTLE_SAMPLES && magnitude > SHAKE_THRESHOLD &&
            now - lastShakeTime > SHAKE_COOLDOWN_MS
        ) {
            lastShakeTime = now
            onShake?.invoke(((magnitude - SHAKE_THRESHOLD) / SHAKE_RANGE).coerceIn(0f, 1f))
        }
    }

    private fun onMagneticField(values: FloatArray) {
        values.copyInto(magnetic, 0, 0, 3)
        magneticReady = true
        val magnitude = norm(magnetic)

        // Línea base inicial: media de las primeras lecturas sin imán evidente.
        if (!baselineReady && magnitude < ABSOLUTE_LIMIT) {
            baselineSum += magnitude
            baselineCount++
            if (baselineCount >= BASELINE_SAMPLES) {
                baselineMagnitude = baselineSum / baselineCount
                magnetic.copyInto(baselineVector)
                baselineVectorReady = true
                baselineReady = true
            }
        }

        val anomaly = magnitude - baselineMagnitude
        val anomalyTriggers = baselineReady && anomaly > ANOMALY_ON
        magnetDetected = if (magnetDetected) {
            magnitude > ABSOLUTE_OFF || (baselineReady && anomaly > ANOMALY_OFF)
        } else {
            magnitude > ABSOLUTE_LIMIT || anomalyTriggers
        }
    }

    fun snapshot(): SensorTelemetrySnapshot {
        var pitch = 0f
        var roll = 0f
        var tilt = 0f
        if (gravityReady) {
            val norm = norm(gravity)
            if (norm > 1f) {
                pitch = rawPitch() - pitchZero
                roll = rawRoll() - rollZero
                val dot = (gravity[0] * reference[0] + gravity[1] * reference[1] +
                    gravity[2] * reference[2]) / norm
                tilt = Math.toDegrees(acos(dot.coerceIn(-1f, 1f)).toDouble()).toFloat()
            }
        }

        val magnitude = if (magneticReady) norm(magnetic) else 0f
        val anomaly = if (magneticReady && baselineReady) magnitude - baselineMagnitude else 0f

        var angle = 0f
        var strength = 0f
        if (magnetDetected) {
            // Dirección del campo añadido por el imán en el plano de la pantalla.
            var x = magnetic[0] - if (baselineVectorReady) baselineVector[0] else 0f
            var y = magnetic[1] - if (baselineVectorReady) baselineVector[1] else 0f
            if (hypot(x, y) < 2f) {
                x = magnetic[0]
                y = magnetic[1]
            }
            angle = EuropeanWheel.normalize(Math.toDegrees(atan2(x, y).toDouble()).toFloat())
            strength = (0.6f + (abs(anomaly) - ANOMALY_ON).coerceAtLeast(0f) / 120f)
                .coerceAtMost(1.4f)
        }

        var heading: Float? = null
        if (gravityReady && magneticReady &&
            SensorManager.getRotationMatrix(rotationMatrix, inclinationMatrix, gravity, magnetic)
        ) {
            SensorManager.getOrientation(rotationMatrix, orientation)
            heading = EuropeanWheel.normalize(
                Math.toDegrees(orientation[0].toDouble()).toFloat()
            )
        }

        return SensorTelemetrySnapshot(
            listening = listening,
            samplingPeriodUs = samplingPeriod,
            available = sensors.keys,
            active = active.toSet(),
            gyro = Vector3(gyro[0], gyro[1], gyro[2]),
            gyroZ = if (abs(gyro[2]) < GYRO_DEAD_ZONE) 0f else gyro[2],
            accelRaw = Vector3(accel[0], accel[1], accel[2]),
            gravity = Vector3(gravity[0], gravity[1], gravity[2]),
            linear = Vector3(linear[0], linear[1], linear[2]),
            linearMagnitude = norm(linear),
            pitchDeg = pitch,
            rollDeg = roll,
            tiltDeg = tilt,
            magnetic = Vector3(magnetic[0], magnetic[1], magnetic[2]),
            magneticMagnitude = magnitude,
            magneticBaseline = baselineMagnitude,
            magneticAnomaly = anomaly,
            magnetAngleDeg = angle,
            magnetStrength = strength,
            magnetDetected = magnetDetected,
            headingDeg = heading,
            lux = lux,
            lightUsable = RouletteSensorKind.LIGHT in sensors && lightSeenNonZero
        )
    }

    /** Positivo cuando se levanta el borde superior del teléfono. */
    private fun rawPitch(): Float = Math.toDegrees(
        atan2(gravity[1], hypot(gravity[0], gravity[2])).toDouble()
    ).toFloat()

    /** Positivo cuando se levanta el borde derecho del teléfono. */
    private fun rawRoll(): Float = Math.toDegrees(
        atan2(gravity[0], hypot(gravity[1], gravity[2])).toDouble()
    ).toFloat()

    private fun norm(v: FloatArray): Float = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    private companion object {
        const val ALPHA = 0.8f
        const val GYRO_DEAD_ZONE = 0.03f
        const val SHAKE_THRESHOLD = 9f
        const val SHAKE_RANGE = 14f
        const val SHAKE_COOLDOWN_MS = 1000L
        const val SETTLE_SAMPLES = 10
        const val DEFAULT_EARTH_FIELD = 45f
        const val BASELINE_SAMPLES = 20
        const val ANOMALY_ON = 25f
        const val ANOMALY_OFF = 18f
        const val ABSOLUTE_LIMIT = 90f
        const val ABSOLUTE_OFF = 84f
    }
}
