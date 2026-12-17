package com.example.ruletacasinosensoresandroid

/** Colores posibles de una casilla. */
enum class PocketColor { RED, BLACK, GREEN }

/**
 * Datos de la ruleta europea. Convención de ángulos en toda la app:
 * 0° = arriba (las 12), creciendo en sentido horario, en grados.
 */
object EuropeanWheel {

    /** Secuencia real de las 37 casillas en sentido horario. */
    val SEQUENCE: List<Int> = listOf(
        0, 32, 15, 19, 4, 21, 2, 25, 17, 34, 6, 27, 13, 36, 11, 30, 8, 23, 10,
        5, 24, 16, 33, 1, 20, 14, 31, 9, 22, 18, 29, 7, 28, 12, 35, 3, 26
    )

    private val RED_NUMBERS = setOf(
        1, 3, 5, 7, 9, 12, 14, 16, 18, 19, 21, 23, 25, 27, 30, 32, 34, 36
    )

    val POCKET_COUNT: Int = SEQUENCE.size
    val POCKET_SWEEP: Float = 360f / POCKET_COUNT

    fun colorOf(number: Int): PocketColor = when (number) {
        0 -> PocketColor.GREEN
        in RED_NUMBERS -> PocketColor.RED
        else -> PocketColor.BLACK
    }

    /** Normaliza un ángulo al rango [0, 360). */
    fun normalize(angle: Float): Float {
        val remainder = angle % 360f
        val positive = if (remainder < 0f) remainder + 360f else remainder
        return if (positive >= 360f) 0f else positive
    }

    /** Diferencia angular más corta, en el rango (-180, 180]. */
    fun shortestDelta(angle: Float): Float {
        val normalized = normalize(angle)
        return if (normalized > 180f) normalized - 360f else normalized
    }

    /** Índice de casilla a partir del ángulo de la bola relativo al plato. */
    fun pocketIndexAt(relativeAngle: Float): Int =
        ((normalize(relativeAngle) + POCKET_SWEEP / 2f) / POCKET_SWEEP).toInt() % POCKET_COUNT
}

/** Radios del plato expresados como fracción del radio exterior de la ruleta. */
object WheelGeometry {
    const val RIM_INNER = 0.89f
    const val TRIM_INNER = 0.875f
    const val TRACK_INNER = 0.79f
    const val BALL_TRACK = 0.835f
    const val DEFLECTOR = 0.735f
    const val ROTOR_EDGE = 0.68f
    const val NUMBER_OUTER = 0.665f
    const val POCKET_OUTER = 0.565f
    const val POCKET_REST = 0.515f
    const val POCKET_INNER = 0.465f
    const val BALL_SIZE = 0.030f
    const val DEFLECTOR_COUNT = 8

    /** Posición angular (fija en la mesa) de cada uno de los 8 diamantes. */
    fun deflectorAngle(index: Int): Float = 22.5f + index * 45f
}
