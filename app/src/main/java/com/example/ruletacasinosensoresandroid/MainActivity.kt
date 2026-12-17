package com.example.ruletacasinosensoresandroid

import android.graphics.Color
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Bundle
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.ruletacasinosensoresandroid.databinding.ActivityMainBinding
import com.example.ruletacasinosensoresandroid.databinding.DialogNumberPickerBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

class MainActivity : AppCompatActivity(), RoulettePhysicsEngine.Listener {

    private enum class LightMode { AUTO, CLASSIC, VIP }

    private enum class BadgeStyle { NORMAL, SPIN, WIN, LOSE, MAGNET, ALERT }

    private lateinit var binding: ActivityMainBinding
    private lateinit var sensors: RouletteSensorController
    private lateinit var sound: RouletteSoundEngine
    private lateinit var haptics: HapticFeedbackManager

    private val engine = RoulettePhysicsEngine()
    private val betting = RouletteBettingManager()
    private val background by lazy { CasinoBackgroundDrawable(this) }

    private val historyViews = ArrayList<TextView>(RouletteBettingManager.HISTORY_SIZE)
    private var numberDialog: AlertDialog? = null

    private var lightMode = LightMode.AUTO
    private var vipActive = false
    private var lightHold = 0f
    private var antiCheat = true
    private var samplingPeriod = SensorManager.SENSOR_DELAY_GAME
    private var telemetryVisible = false

    private var lastRound: RoundResult? = null
    private var resultAge = 0f
    private var message: String? = null
    private var messageTime = 0f
    private var magnetPulseTimer = 0f
    private var telemetryTimer = 0f
    private var shownState: RouletteState? = null
    private var badgeText = ""
    private var badgeStyle: BadgeStyle? = null

    private var running = false
    private var lastFrameNanos = 0L
    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dt = if (lastFrameNanos == 0L) {
                1f / 60f
            } else {
                ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f)
                    .coerceIn(0f, RoulettePhysicsEngine.MAX_DT)
            }
            lastFrameNanos = frameTimeNanos
            tick(dt)
            choreographer.postFrameCallback(this)
        }
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showTelemetry(false)
    }

    // ---------------------------------------------------------------- Ciclo de vida

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_MUSIC

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.main.background = background
        ViewCompat.setOnApplyWindowInsetsListener(binding.main) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        sensors = RouletteSensorController(this)
        sensors.onShake = { strength -> launchBall(strength) }
        sound = RouletteSoundEngine()
        haptics = HapticFeedbackManager(this)
        engine.listener = this
        binding.wheelView.engine = engine

        savedInstanceState?.let(::restoreState)

        setUpHeader()
        setUpBetting()
        setUpHistory()
        setUpTelemetry()
        onBackPressedDispatcher.addCallback(this, backCallback)

        refreshLightModeIcon()
        refreshSoundIcon()
        refreshBettingUi()
        refreshHistory()
        showTelemetry(telemetryVisible, animate = false)
    }

    override fun onResume() {
        super.onResume()
        sensors.start(samplingPeriod)
        running = true
        lastFrameNanos = 0L
        choreographer.postFrameCallback(frameCallback)
    }

    override fun onPause() {
        running = false
        choreographer.removeFrameCallback(frameCallback)
        sensors.stop()
        sound.stopAll()
        haptics.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        numberDialog?.dismiss()
        numberDialog = null
        sound.release()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_BALANCE, betting.balance)
        outState.putInt(KEY_CHIP, betting.selectedChip)
        outState.putIntArray(KEY_BETS, betting.encodeBets())
        outState.putIntArray(KEY_HISTORY, betting.history.toIntArray())
        outState.putInt(KEY_LIGHT_MODE, lightMode.ordinal)
        outState.putBoolean(KEY_MUTED, sound.muted)
        outState.putBoolean(KEY_ANTI_CHEAT, antiCheat)
        outState.putInt(KEY_RATE, samplingPeriod)
        outState.putBoolean(KEY_TELEMETRY, telemetryVisible)
    }

    private fun restoreState(state: Bundle) {
        betting.restore(
            state.getInt(KEY_BALANCE, RouletteBettingManager.INITIAL_BALANCE),
            state.getInt(KEY_CHIP, RouletteBettingManager.CHIPS.first()),
            state.getIntArray(KEY_BETS) ?: IntArray(0),
            state.getIntArray(KEY_HISTORY) ?: IntArray(0)
        )
        lightMode = LightMode.entries.getOrElse(state.getInt(KEY_LIGHT_MODE)) { LightMode.AUTO }
        sound.muted = state.getBoolean(KEY_MUTED)
        antiCheat = state.getBoolean(KEY_ANTI_CHEAT, true)
        samplingPeriod = state.getInt(KEY_RATE, SensorManager.SENSOR_DELAY_GAME)
        telemetryVisible = state.getBoolean(KEY_TELEMETRY)
    }

    // ---------------------------------------------------------------- Montaje de la UI

    private fun setUpHeader() {
        binding.lightModeButton.setOnClickListener { cycleLightMode() }
        binding.telemetryButton.setOnClickListener { showTelemetry(!telemetryVisible) }
        binding.calibrateButton.setOnClickListener { calibrate() }
        binding.soundButton.setOnClickListener {
            sound.muted = !sound.muted
            refreshSoundIcon()
            flash(getString(if (sound.muted) R.string.msg_sound_off else R.string.msg_sound_on))
            sound.playChip()
        }
    }

    private fun setUpBetting() {
        binding.rechargeButton.text =
            getString(R.string.button_recharge, RouletteBettingManager.INITIAL_BALANCE)
        chipButtons().forEach { (button, value) ->
            button.setOnClickListener {
                betting.selectedChip = value
                sound.playChip()
                refreshBettingUi()
            }
        }
        binding.betRed.setOnClickListener { placeBet(Bet(BetKind.RED)) }
        binding.betBlack.setOnClickListener { placeBet(Bet(BetKind.BLACK)) }
        binding.betEven.setOnClickListener { placeBet(Bet(BetKind.EVEN)) }
        binding.betOdd.setOnClickListener { placeBet(Bet(BetKind.ODD)) }
        binding.betZero.setOnClickListener { placeBet(Bet(BetKind.ZERO)) }
        binding.betNumber.setOnClickListener { showNumberPicker() }

        binding.clearButton.setOnClickListener {
            if (engine.isBallInPlay) return@setOnClickListener
            val refund = betting.clearBets()
            flash(getString(if (refund > 0) R.string.msg_bets_cleared else R.string.msg_no_bets))
            if (refund > 0) sound.playChip()
            refreshBettingUi()
        }
        binding.rechargeButton.setOnClickListener {
            if (betting.recharge()) {
                sound.playChip()
                flash(getString(R.string.msg_recharged))
                refreshBettingUi()
            }
        }
        binding.launchButton.setOnClickListener {
            launchBall(0.35f + Random.nextFloat() * 0.45f)
        }
    }

    private fun setUpHistory() {
        val size = resources.getDimensionPixelSize(R.dimen.history_ball_size)
        val margin = (2 * resources.displayMetrics.density).roundToInt()
        repeat(RouletteBettingManager.HISTORY_SIZE) {
            val ball = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginStart = margin
                    marginEnd = margin
                }
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextColor(Color.WHITE)
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            historyViews.add(ball)
            binding.historyStrip.addView(ball)
        }
    }

    private fun setUpTelemetry() {
        val panel = binding.telemetry
        panel.closeTelemetry.setOnClickListener { showTelemetry(false) }
        panel.calibrateBaseButton.setOnClickListener { calibrate() }

        panel.rateGroup.check(
            if (samplingPeriod == SensorManager.SENSOR_DELAY_UI) R.id.rateUi else R.id.rateGame
        )
        panel.rateGroup.setOnCheckedChangeListener { _, checkedId ->
            samplingPeriod = if (checkedId == R.id.rateUi) {
                SensorManager.SENSOR_DELAY_UI
            } else {
                SensorManager.SENSOR_DELAY_GAME
            }
            sensors.setSamplingPeriod(samplingPeriod)
        }

        panel.antiCheatSwitch.isChecked = antiCheat
        panel.antiCheatSwitch.setOnCheckedChangeListener { _, checked -> antiCheat = checked }
    }

    // ---------------------------------------------------------------- Bucle de juego

    private fun tick(dt: Float) {
        val snapshot = sensors.snapshot()
        updateLighting(snapshot, dt)

        engine.update(
            dt,
            PhysicsInput(
                gyroZ = snapshot.gyroZ,
                pitchDeg = snapshot.pitchDeg,
                rollDeg = snapshot.rollDeg,
                tiltDeg = snapshot.tiltDeg,
                magnetActive = snapshot.magnetDetected,
                magnetAngleDeg = snapshot.magnetAngleDeg,
                magnetStrength = snapshot.magnetStrength,
                antiCheatEnabled = antiCheat
            )
        )

        binding.wheelView.advance(dt, snapshot)
        background.blend = binding.wheelView.vipBlend
        updateMagnetFeedback(snapshot, dt)

        if (messageTime > 0f) messageTime -= dt
        if (engine.state == RouletteState.RESULT) resultAge += dt
        if (engine.state != shownState) {
            shownState = engine.state
            refreshBettingUi()
        }
        updateBadge(snapshot)

        binding.telemetry.graph.addSample(
            snapshot.gyro.z, snapshot.linearMagnitude, snapshot.magneticAnomaly
        )
        telemetryTimer -= dt
        if (telemetryVisible && telemetryTimer <= 0f) {
            telemetryTimer = TELEMETRY_REFRESH
            updateTelemetry(snapshot)
        }
    }

    /** Aplica el modo de luz; en Auto exige 0,6 s estables antes de cambiar. */
    private fun updateLighting(snapshot: SensorTelemetrySnapshot, dt: Float) {
        val wantVip = when (lightMode) {
            LightMode.CLASSIC -> false
            LightMode.VIP -> true
            LightMode.AUTO -> {
                val lux = snapshot.lux
                if (lux == null || !snapshot.lightUsable) {
                    false
                } else {
                    val dark = lux < VIP_LUX_THRESHOLD
                    if (dark == vipActive) {
                        lightHold = 0f
                        vipActive
                    } else {
                        lightHold += dt
                        if (lightHold >= LIGHT_HOLD) dark else vipActive
                    }
                }
            }
        }
        if (wantVip != vipActive) applyVip(wantVip)
    }

    private fun applyVip(vip: Boolean) {
        vipActive = vip
        lightHold = 0f
        binding.wheelView.setVipMode(vip)
        binding.titleText.setTextColor(
            ContextCompat.getColor(this, if (vip) R.color.vip_neon_gold else R.color.classic_gold)
        )
    }

    private fun updateMagnetFeedback(snapshot: SensorTelemetrySnapshot, dt: Float) {
        if (!snapshot.magnetDetected) {
            magnetPulseTimer = 0f
            return
        }
        magnetPulseTimer -= dt
        if (magnetPulseTimer <= 0f) {
            magnetPulseTimer = MAGNET_PULSE_PERIOD
            sound.playMagnet()
            haptics.magnetPulse()
        }
    }

    private fun updateBadge(snapshot: SensorTelemetrySnapshot) {
        val state = engine.state
        val round = lastRound
        val pendingMessage = message.takeIf { messageTime > 0f }
        val freshResult = state == RouletteState.RESULT && resultAge < RESULT_PRIORITY

        when {
            state == RouletteState.TILT_ABORTED ->
                showBadge(getString(R.string.status_tilt_aborted), BadgeStyle.ALERT)

            snapshot.magnetDetected && !freshResult -> {
                val anomaly = snapshot.magneticAnomaly.roundToInt()
                val text = if (anomaly > 0) {
                    getString(R.string.status_magnet, anomaly)
                } else {
                    getString(
                        R.string.status_magnet_absolute, snapshot.magneticMagnitude.roundToInt()
                    )
                }
                showBadge(text, BadgeStyle.MAGNET)
            }

            pendingMessage != null -> showBadge(pendingMessage, BadgeStyle.NORMAL)

            state == RouletteState.SPINNING_OUTER_TRACK ->
                showBadge(getString(R.string.status_spinning), BadgeStyle.SPIN)

            state == RouletteState.DROPPING_DEFLECTORS ->
                showBadge(getString(R.string.status_deflectors), BadgeStyle.SPIN)

            state == RouletteState.SETTLING_POCKET ->
                showBadge(getString(R.string.status_settling), BadgeStyle.SPIN)

            state == RouletteState.RESULT && round != null -> showResult(round)

            antiCheat && snapshot.tiltDeg > RoulettePhysicsEngine.TILT_LIMIT_DEG ->
                showBadge(
                    getString(R.string.status_tilted_idle, snapshot.tiltDeg.roundToInt()),
                    BadgeStyle.ALERT
                )

            else -> showBadge(getString(R.string.status_ready), BadgeStyle.NORMAL)
        }
    }

    private fun showResult(round: RoundResult) {
        val color = colorName(round.number)
        when {
            round.staked == 0 -> showBadge(
                getString(R.string.status_result, round.number, color), BadgeStyle.NORMAL
            )
            round.net > 0 -> showBadge(
                getString(R.string.status_win, round.number, color, round.net), BadgeStyle.WIN
            )
            round.net < 0 -> showBadge(
                getString(R.string.status_lose, round.number, color, abs(round.net)),
                BadgeStyle.LOSE
            )
            else -> showBadge(
                getString(R.string.status_push, round.number, color), BadgeStyle.NORMAL
            )
        }
    }

    private fun showBadge(text: String, style: BadgeStyle) {
        if (text != badgeText) {
            badgeText = text
            binding.statusBadge.text = text
        }
        if (style == badgeStyle) return
        badgeStyle = style
        val color = ContextCompat.getColor(
            this,
            when (style) {
                BadgeStyle.NORMAL -> R.color.text_primary
                BadgeStyle.SPIN -> R.color.classic_gold_light
                BadgeStyle.WIN -> R.color.win_green
                BadgeStyle.LOSE -> R.color.alert_red
                BadgeStyle.MAGNET -> R.color.magnet_magenta
                BadgeStyle.ALERT -> R.color.accel_amber
            }
        )
        binding.statusBadge.setTextColor(color)
        val icon = when (style) {
            BadgeStyle.MAGNET -> R.drawable.ic_magnet
            BadgeStyle.ALERT -> R.drawable.ic_tilt_warning
            else -> 0
        }
        binding.statusBadge.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
    }

    private fun flash(text: String) {
        message = text
        messageTime = MESSAGE_SECONDS
    }

    // ---------------------------------------------------------------- Acciones

    private fun launchBall(strength: Float) {
        if (numberDialog?.isShowing == true) return
        if (!engine.launch(strength)) return
        lastRound = null
        messageTime = 0f
        haptics.deflectorTick()
        refreshBettingUi()
    }

    private fun placeBet(bet: Bet) {
        if (engine.isBallInPlay) {
            flash(getString(R.string.msg_locked))
            return
        }
        if (!betting.placeBet(bet)) {
            flash(getString(R.string.msg_no_funds))
            return
        }
        lastRound = null
        sound.playChip()
        flash(getString(R.string.msg_bet_placed, betting.selectedChip, betName(bet)))
        refreshBettingUi()
    }

    private fun showNumberPicker() {
        if (engine.isBallInPlay) {
            flash(getString(R.string.msg_locked))
            return
        }
        val view = DialogNumberPickerBinding.inflate(layoutInflater)
        view.dialogHint.text =
            getString(R.string.dialog_number_hint, betting.selectedChip, betting.balance)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_number_title)
            .setView(view.root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()

        val density = resources.displayMetrics.density
        val gap = (3 * density).roundToInt()
        for (number in 1..36) {
            val bet = Bet(BetKind.NUMBER, number)
            val amount = betting.amountOn(bet)
            val cell = AppCompatButton(this).apply {
                text = if (amount > 0) {
                    getString(R.string.dialog_number_cell, number, amount)
                } else {
                    number.toString()
                }
                setBackgroundResource(
                    if (EuropeanWheel.colorOf(number) == PocketColor.RED) {
                        R.drawable.bg_bet_red
                    } else {
                        R.drawable.bg_bet_black
                    }
                )
                isSelected = amount > 0
                setTextColor(Color.WHITE)
                textSize = if (amount > 0) 11f else 14f
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
                stateListAnimator = null
                setOnClickListener {
                    placeBet(bet)
                    dialog.dismiss()
                }
            }
            val params = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED),
                GridLayout.spec(GridLayout.UNDEFINED, 1f)
            ).apply {
                width = 0
                height = (46 * density).roundToInt()
                setMargins(gap, gap, gap, gap)
            }
            view.numberGrid.addView(cell, params)
        }
        numberDialog = dialog
        dialog.show()
    }

    private fun cycleLightMode() {
        lightMode = LightMode.entries[(lightMode.ordinal + 1) % LightMode.entries.size]
        lightHold = 0f
        val snapshot = sensors.snapshot()
        // Al volver a Auto se aplica de inmediato la lectura actual.
        if (lightMode == LightMode.AUTO) {
            val lux = snapshot.lux
            applyVip(snapshot.lightUsable && lux != null && lux < VIP_LUX_THRESHOLD)
        }
        flash(
            getString(
                when (lightMode) {
                    LightMode.AUTO -> if (snapshot.lightUsable) {
                        R.string.msg_mode_auto
                    } else {
                        R.string.msg_mode_auto_no_light
                    }
                    LightMode.CLASSIC -> R.string.msg_mode_classic
                    LightMode.VIP -> R.string.msg_mode_vip
                }
            )
        )
        refreshLightModeIcon()
    }

    private fun calibrate() {
        if (!sensors.calibrateBaseline()) {
            flash(getString(R.string.msg_calibrate_wait))
            return
        }
        val snapshot = sensors.snapshot()
        flash(
            if (RouletteSensorKind.MAGNETOMETER in snapshot.active) {
                getString(R.string.msg_calibrated, snapshot.magneticBaseline.roundToInt())
            } else {
                getString(R.string.msg_calibrated_level)
            }
        )
        haptics.deflectorTick()
    }

    private fun showTelemetry(show: Boolean, animate: Boolean = true) {
        telemetryVisible = show
        backCallback.isEnabled = show
        telemetryTimer = 0f
        val panel = binding.telemetry.root
        panel.animate().cancel()
        when {
            !animate -> {
                panel.alpha = 1f
                panel.visibility = if (show) View.VISIBLE else View.GONE
            }
            show -> {
                panel.alpha = 0f
                panel.visibility = View.VISIBLE
                panel.animate().alpha(1f).setDuration(180).start()
            }
            else -> panel.animate().alpha(0f).setDuration(150)
                .withEndAction { panel.visibility = View.GONE }
                .start()
        }
    }

    // ---------------------------------------------------------------- Refresco

    private fun chipButtons() = listOf(
        binding.chip10 to 10, binding.chip50 to 50, binding.chip100 to 100
    )

    private fun refreshBettingUi() {
        val locked = engine.isBallInPlay
        binding.balanceText.text = getString(R.string.balance_value, betting.balance)
        binding.onTableText.text = getString(R.string.on_table, betting.totalOnTable)

        chipButtons().forEach { (button, value) ->
            button.isSelected = betting.selectedChip == value
            button.alpha = if (button.isSelected) 1f else 0.7f
        }

        refreshBetButton(binding.betRed, R.string.bet_red, BetKind.RED, locked)
        refreshBetButton(binding.betBlack, R.string.bet_black, BetKind.BLACK, locked)
        refreshBetButton(binding.betEven, R.string.bet_even, BetKind.EVEN, locked)
        refreshBetButton(binding.betOdd, R.string.bet_odd, BetKind.ODD, locked)
        refreshBetButton(binding.betZero, R.string.bet_zero, BetKind.ZERO, locked)
        refreshBetButton(binding.betNumber, R.string.bet_number, BetKind.NUMBER, locked)

        binding.clearButton.alpha = if (locked) LOCKED_ALPHA else 1f
        binding.clearButton.isEnabled = !locked
        binding.launchButton.alpha = if (locked) LOCKED_ALPHA else 1f
        binding.launchButton.isEnabled = !locked
        binding.rechargeButton.visibility =
            if (betting.canRecharge && !locked) View.VISIBLE else View.GONE
    }

    private fun refreshBetButton(
        button: AppCompatButton,
        label: Int,
        kind: BetKind,
        locked: Boolean
    ) {
        val amount = betting.amountOnKind(kind)
        val detail = if (amount > 0) {
            getString(R.string.bet_amount, amount)
        } else {
            getString(R.string.bet_multiplier, kind.multiplier)
        }
        button.text = getString(R.string.bet_label, getString(label), detail)
        button.isSelected = amount > 0
        button.alpha = if (locked) LOCKED_ALPHA else 1f
    }

    private fun refreshHistory() {
        val history = betting.history
        historyViews.forEachIndexed { index, view ->
            val number = history.getOrNull(index)
            if (number == null) {
                view.text = getString(R.string.history_empty)
                view.setBackgroundResource(R.drawable.bg_history_empty)
                view.contentDescription = getString(R.string.cd_history_empty)
                view.alpha = 0.6f
            } else {
                view.text = number.toString()
                view.setBackgroundResource(
                    when (EuropeanWheel.colorOf(number)) {
                        PocketColor.RED -> R.drawable.bg_history_red
                        PocketColor.BLACK -> R.drawable.bg_history_black
                        PocketColor.GREEN -> R.drawable.bg_history_green
                    }
                )
                view.contentDescription =
                    getString(R.string.cd_history_item, number, colorName(number))
                view.alpha = 1f - index * 0.04f
            }
            val scale = if (index == 0 && number != null) 1.12f else 1f
            view.scaleX = scale
            view.scaleY = scale
        }
    }

    private fun refreshLightModeIcon() {
        binding.lightModeButton.setImageResource(
            when (lightMode) {
                LightMode.AUTO -> R.drawable.ic_light_auto
                LightMode.CLASSIC -> R.drawable.ic_light_classic
                LightMode.VIP -> R.drawable.ic_light_vip
            }
        )
    }

    private fun refreshSoundIcon() {
        binding.soundButton.setImageResource(
            if (sound.muted) R.drawable.ic_sound_off else R.drawable.ic_sound_on
        )
    }

    private fun updateTelemetry(s: SensorTelemetrySnapshot) {
        val panel = binding.telemetry
        panel.managerStatus.text = getString(
            R.string.tm_manager,
            getString(if (s.listening) R.string.tm_active else R.string.tm_paused),
            getString(
                if (s.samplingPeriodUs == SensorManager.SENSOR_DELAY_UI) {
                    R.string.tm_rate_ui_short
                } else {
                    R.string.tm_rate_game_short
                }
            )
        )

        panel.sensorList.text = RouletteSensorKind.entries.joinToString("\n") { kind ->
            val name = getString(
                when (kind) {
                    RouletteSensorKind.GYROSCOPE -> R.string.sensor_gyro
                    RouletteSensorKind.ACCELEROMETER -> R.string.sensor_accel
                    RouletteSensorKind.MAGNETOMETER -> R.string.sensor_magnet
                    RouletteSensorKind.LIGHT -> R.string.sensor_light
                }
            )
            getString(
                if (kind in s.available) R.string.tm_sensor_ok else R.string.tm_sensor_missing,
                name
            )
        }

        val noData = getString(R.string.tm_no_data)
        val compass = s.headingDeg?.let { getString(R.string.tm_degrees, it.roundToInt() % 360) }
        val lux = s.lux?.let { getString(R.string.tm_lux, it) }
        val modeName = getString(
            when (lightMode) {
                LightMode.AUTO ->
                    if (s.lightUsable) R.string.mode_auto else R.string.mode_auto_no_signal
                LightMode.CLASSIC -> R.string.mode_classic
                LightMode.VIP -> R.string.mode_vip
            }
        )
        val activeName = getString(if (vipActive) R.string.mode_vip else R.string.mode_classic)

        panel.readings.text = getString(
            R.string.tm_readings,
            getString(R.string.tm_gyro, s.gyro.x, s.gyro.y, s.gyro.z),
            getString(R.string.tm_accel, s.accelRaw.x, s.accelRaw.y, s.accelRaw.z) + "\n" +
                getString(R.string.tm_linear, s.linearMagnitude),
            getString(R.string.tm_tilt, s.pitchDeg, s.rollDeg, s.tiltDeg),
            getString(R.string.tm_magnet, s.magnetic.x, s.magnetic.y, s.magnetic.z),
            getString(
                R.string.tm_magnet_total,
                s.magneticMagnitude, s.magneticBaseline, s.magneticAnomaly
            ),
            getString(R.string.tm_compass_light, compass ?: noData, lux ?: noData),
            getString(R.string.tm_light_mode, modeName, activeName)
        )
    }

    private fun colorName(number: Int): String = getString(
        when (EuropeanWheel.colorOf(number)) {
            PocketColor.RED -> R.string.color_red
            PocketColor.BLACK -> R.string.color_black
            PocketColor.GREEN -> R.string.color_green
        }
    )

    private fun betName(bet: Bet): String = when (bet.kind) {
        BetKind.RED -> getString(R.string.bet_red)
        BetKind.BLACK -> getString(R.string.bet_black)
        BetKind.EVEN -> getString(R.string.bet_even)
        BetKind.ODD -> getString(R.string.bet_odd)
        BetKind.ZERO -> getString(R.string.bet_zero)
        BetKind.NUMBER -> bet.number.toString()
    }

    // ---------------------------------------------------------------- Eventos físicos

    override fun onRollTick(intensity: Float) = sound.playRoll(intensity)

    override fun onDeflectorHit() {
        sound.playDeflector()
        haptics.deflectorTick()
    }

    override fun onPocketBounce(intensity: Float) = sound.playPocket(intensity)

    override fun onResult(number: Int) {
        val round = betting.resolve(number)
        lastRound = round
        resultAge = 0f
        messageTime = 0f
        haptics.pocketDrop()
        if (round.staked > 0) {
            when {
                round.net > 0 -> sound.playWin()
                round.net < 0 -> sound.playLose()
                else -> sound.playChip()
            }
        }
        refreshHistory()
        refreshBettingUi()
    }

    override fun onTiltAborted() {
        // El tiro no cuenta: las apuestas vuelven íntegras al saldo.
        betting.clearBets()
        lastRound = null
        messageTime = 0f
        sound.playAlarm()
        haptics.tiltAlert()
        refreshBettingUi()
    }

    private companion object {
        const val KEY_BALANCE = "balance"
        const val KEY_CHIP = "chip"
        const val KEY_BETS = "bets"
        const val KEY_HISTORY = "history"
        const val KEY_LIGHT_MODE = "lightMode"
        const val KEY_MUTED = "muted"
        const val KEY_ANTI_CHEAT = "antiCheat"
        const val KEY_RATE = "samplingPeriod"
        const val KEY_TELEMETRY = "telemetry"

        const val VIP_LUX_THRESHOLD = 40f
        const val LIGHT_HOLD = 0.6f
        const val MAGNET_PULSE_PERIOD = 0.75f
        const val MESSAGE_SECONDS = 1.8f
        const val RESULT_PRIORITY = 3.5f
        const val TELEMETRY_REFRESH = 0.12f
        const val LOCKED_ALPHA = 0.45f
    }
}
