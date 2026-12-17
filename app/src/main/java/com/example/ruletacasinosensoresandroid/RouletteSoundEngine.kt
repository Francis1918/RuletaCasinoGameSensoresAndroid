package com.example.ruletacasinosensoresandroid

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Audio 100 % procedural. Sintetiza los efectos (PCM 16 bits mono) al arrancar
 * y los mezcla en un hilo propio sobre un único [AudioTrack] en modo streaming,
 * así el hilo de la interfaz nunca se bloquea.
 */
class RouletteSoundEngine {

    private enum class Effect {
        ROLL_A, ROLL_B, ROLL_C, DEFLECTOR, POCKET, MAGNET, CHIP, ALARM, WIN, LOSE
    }

    private class Voice(val effect: Effect, val gain: Float) {
        var position = 0
    }

    private val queue = LinkedBlockingQueue<Voice>(MAX_VOICES)

    @Volatile
    private var running = true

    @Volatile
    private var stopRequested = false

    @Volatile
    var muted = false
        set(value) {
            field = value
            if (value) stopAll()
        }

    private val sampleRate: Int =
        AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC)
            .takeIf { it in 8000..96000 } ?: 44100

    private var rollVariant = 0

    private val thread = Thread(::runMixer, "RouletteAudio").apply { start() }

    fun playRoll(intensity: Float) {
        rollVariant = (rollVariant + 1) % 3
        val effect = when (rollVariant) {
            0 -> Effect.ROLL_A
            1 -> Effect.ROLL_B
            else -> Effect.ROLL_C
        }
        play(effect, 0.25f + 0.55f * intensity)
    }

    fun playDeflector() = play(Effect.DEFLECTOR, 0.9f)

    fun playPocket(intensity: Float) = play(Effect.POCKET, 0.35f + 0.6f * intensity)

    fun playMagnet() = play(Effect.MAGNET, 0.55f)

    fun playChip() = play(Effect.CHIP, 0.8f)

    fun playAlarm() = play(Effect.ALARM, 0.85f)

    fun playWin() = play(Effect.WIN, 0.9f)

    fun playLose() = play(Effect.LOSE, 0.8f)

    /** Corta todo lo que esté sonando o en cola. */
    fun stopAll() {
        queue.clear()
        stopRequested = true
    }

    /** Libera el hilo y el AudioTrack. La instancia no se puede reutilizar. */
    fun release() {
        running = false
        queue.clear()
        thread.interrupt()
        try {
            thread.join(500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun play(effect: Effect, gain: Float) {
        if (muted || !running) return
        // Si la cola está llena simplemente se descarta el efecto.
        queue.offer(Voice(effect, gain.coerceIn(0f, 1f)))
    }

    // ---------------------------------------------------------------- Mezclador

    private fun runMixer() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buffers = synthesizeAll()
        var track = createTrack() ?: return
        val chunk = ShortArray(CHUNK_FRAMES)
        val mix = FloatArray(CHUNK_FRAMES)
        val voices = ArrayList<Voice>(MAX_VOICES)
        var silentFrames = 0
        val tailFrames = track.bufferSizeInFrames * 2
        queue.clear()

        try {
            while (running) {
                if (stopRequested) {
                    voices.clear()
                    stopRequested = false
                }
                if (voices.isEmpty() && silentFrames >= tailFrames) {
                    // En reposo: se pausa la salida hasta que llegue otro efecto.
                    track.pause()
                    track.flush()
                    voices.add(queue.take())
                    silentFrames = 0
                    stopRequested = false
                }
                queue.drainTo(voices)
                while (voices.size > MAX_VOICES) voices.removeAt(0)

                mix.fill(0f)
                silentFrames = if (voices.isEmpty()) silentFrames + CHUNK_FRAMES else 0
                val iterator = voices.iterator()
                while (iterator.hasNext()) {
                    val voice = iterator.next()
                    val data = buffers.getValue(voice.effect)
                    val count = min(CHUNK_FRAMES, data.size - voice.position)
                    for (i in 0 until count) {
                        mix[i] += data[voice.position + i] * voice.gain
                    }
                    voice.position += count
                    if (voice.position >= data.size) iterator.remove()
                }
                for (i in 0 until CHUNK_FRAMES) {
                    chunk[i] = mix[i].coerceIn(-32768f, 32767f).toInt().toShort()
                }

                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                if (track.write(chunk, 0, chunk.size) < 0) {
                    // El dispositivo de salida cambió: se crea un AudioTrack nuevo.
                    track.release()
                    Thread.sleep(100)
                    track = createTrack() ?: return
                }
            }
        } catch (_: InterruptedException) {
            // Salida normal al liberar.
        } catch (_: IllegalStateException) {
            // AudioTrack invalidado por el sistema: el juego continúa sin sonido.
        } finally {
            running = false
            track.release()
        }
    }

    private fun createTrack(): AudioTrack? {
        return try {
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val minBytes = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setBufferSizeInBytes(max(minBytes, CHUNK_FRAMES * 4))
                .build()
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track
            } else {
                track.release()
                null
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }
    }

    // ---------------------------------------------------------------- Síntesis

    private fun synthesizeAll(): Map<Effect, ShortArray> {
        val random = Random(37)
        return mapOf(
            Effect.ROLL_A to woodTick(random, 690f),
            Effect.ROLL_B to woodTick(random, 780f),
            Effect.ROLL_C to woodTick(random, 610f),
            Effect.DEFLECTOR to deflectorClack(random),
            Effect.POCKET to pocketKnock(random),
            Effect.MAGNET to magnetPulse(),
            Effect.CHIP to chipClick(random),
            Effect.ALARM to tiltAlarm(),
            Effect.WIN to winChord(),
            Effect.LOSE to loseTone()
        )
    }

    /** Genera [seconds] de audio, lo normaliza a [peak] y suaviza los bordes. */
    private fun render(seconds: Float, peak: Float, wave: (Float) -> Float): ShortArray {
        val size = (sampleRate * seconds).toInt()
        val samples = FloatArray(size) { wave(it / sampleRate.toFloat()) }
        var highest = 0.0001f
        for (value in samples) highest = max(highest, abs(value))
        val scale = peak * Short.MAX_VALUE / highest
        val fadeIn = max(1, sampleRate / 1000)
        val fadeOut = max(1, sampleRate / 200)
        return ShortArray(size) { i ->
            val envelope = min(1f, min(i / fadeIn.toFloat(), (size - 1 - i) / fadeOut.toFloat()))
            (samples[i] * scale * envelope).toInt().toShort()
        }
    }

    private fun tone(frequency: Float, t: Float): Float =
        sin(2.0 * PI * frequency * t).toFloat()

    private fun woodTick(random: Random, frequency: Float): ShortArray {
        var lowPass = 0f
        return render(0.022f, 0.45f) { t ->
            lowPass += 0.35f * (random.nextFloat() * 2f - 1f - lowPass)
            exp(-t * 320f) * (lowPass * 1.4f + 0.7f * tone(frequency, t) +
                0.25f * tone(frequency * 2.7f, t))
        }
    }

    private fun deflectorClack(random: Random): ShortArray = render(0.13f, 0.8f) { t ->
        val ring = tone(2150f, t) + 0.7f * tone(3420f, t) + 0.45f * tone(5230f, t)
        val strike = (random.nextFloat() * 2f - 1f) * exp(-t * 650f)
        ring * exp(-t * 36f) + 1.3f * strike
    }

    private fun pocketKnock(random: Random): ShortArray = render(0.07f, 0.7f) { t ->
        val body = tone(1320f, t) + 0.5f * tone(2710f, t) + 0.6f * tone(460f, t)
        body * exp(-t * 85f) + (random.nextFloat() * 2f - 1f) * exp(-t * 500f)
    }

    private fun magnetPulse(): ShortArray = render(0.42f, 0.55f) { t ->
        val envelope = sin(PI * t / 0.42).toFloat()
        val tremolo = 0.6f + 0.4f * tone(16f, t)
        val hum = tone(110f, t) + 0.7f * tone(220f, t) + 0.45f * tone(440f, t) +
            0.2f * tone(880f + 60f * tone(5f, t), t)
        envelope * tremolo * hum
    }

    private fun chipClick(random: Random): ShortArray = render(0.085f, 0.6f) { t ->
        fun click(start: Float): Float {
            val local = t - start
            if (local < 0f) return 0f
            val body = tone(3150f, local) + 0.6f * tone(4720f, local)
            return body * exp(-local * 230f) +
                (random.nextFloat() * 2f - 1f) * exp(-local * 900f)
        }
        click(0f) + 0.75f * click(0.028f)
    }

    private fun tiltAlarm(): ShortArray = render(0.54f, 0.65f) { t ->
        val pulse = (t / 0.18f).toInt()
        val local = t - pulse * 0.18f
        val base = if (pulse % 2 == 0) 1180f else 880f
        val metal = tone(base, local) + 0.55f * tone(base * 2.76f, local) +
            0.3f * tone(base * 5.4f, local)
        metal * exp(-local * 14f)
    }

    private fun winChord(): ShortArray {
        val notes = floatArrayOf(523.25f, 659.25f, 783.99f, 1046.5f)
        return render(1.3f, 0.75f) { t ->
            var sum = 0f
            for (i in notes.indices) {
                val local = t - i * 0.095f
                if (local < 0f) continue
                val bell = tone(notes[i], local) + 0.35f * tone(notes[i] * 2f, local) +
                    0.15f * tone(notes[i] * 3f, local)
                sum += bell * exp(-local * 3.2f)
            }
            sum
        }
    }

    private fun loseTone(): ShortArray {
        var phase = 0.0
        return render(0.62f, 0.6f) { t ->
            val frequency = 247f - 130f * min(1f, t / 0.5f)
            phase += 2.0 * PI * frequency / sampleRate
            (sin(phase) + 0.35 * sin(2 * phase) + 0.15 * sin(3 * phase)).toFloat() *
                exp(-t * 3.5f)
        }
    }

    private companion object {
        const val CHUNK_FRAMES = 384
        const val MAX_VOICES = 16
    }
}
