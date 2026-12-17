package com.example.ruletacasinosensoresandroid

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Respuesta háptica diferenciada para cada evento de la mesa (API 26+). */
class HapticFeedbackManager(context: Context) {

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
            ?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private var lastTick = 0L

    /** Toque suave al golpear un diamante. */
    fun deflectorTick() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTick < 60) return
        lastTick = now
        oneShot(12, 80)
    }

    /** Pulso firme cuando la bola cae en su casilla. */
    fun pocketDrop() = oneShot(48, 210)

    /** Vibración pulsante mientras hay un imán cerca. */
    fun magnetPulse() = waveform(
        longArrayOf(0, 30, 80, 30, 80, 30),
        intArrayOf(0, 120, 0, 90, 0, 60)
    )

    /** Alerta corta doble por mesa desnivelada. */
    fun tiltAlert() = waveform(
        longArrayOf(0, 90, 90, 90),
        intArrayOf(0, 255, 0, 255)
    )

    fun cancel() {
        vibrator?.cancel()
    }

    private fun oneShot(millis: Long, amplitude: Int) {
        val device = vibrator ?: return
        if (!device.hasVibrator()) return
        val strength = if (device.hasAmplitudeControl()) {
            amplitude
        } else {
            VibrationEffect.DEFAULT_AMPLITUDE
        }
        device.vibrate(VibrationEffect.createOneShot(millis, strength))
    }

    private fun waveform(timings: LongArray, amplitudes: IntArray) {
        val device = vibrator ?: return
        if (!device.hasVibrator()) return
        val effect = if (device.hasAmplitudeControl()) {
            VibrationEffect.createWaveform(timings, amplitudes, -1)
        } else {
            VibrationEffect.createWaveform(timings, -1)
        }
        device.vibrate(effect)
    }
}
