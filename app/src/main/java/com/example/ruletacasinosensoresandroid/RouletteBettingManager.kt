package com.example.ruletacasinosensoresandroid

/** Tipos de apuesta. [multiplier] es el total devuelto por cada $1 ganador. */
enum class BetKind(val multiplier: Int) {
    RED(2), BLACK(2), EVEN(2), ODD(2), ZERO(36), NUMBER(36)
}

data class Bet(val kind: BetKind, val number: Int = NO_NUMBER) {
    fun wins(result: Int): Boolean = when (kind) {
        BetKind.RED -> EuropeanWheel.colorOf(result) == PocketColor.RED
        BetKind.BLACK -> EuropeanWheel.colorOf(result) == PocketColor.BLACK
        BetKind.EVEN -> result != 0 && result % 2 == 0
        BetKind.ODD -> result % 2 == 1
        BetKind.ZERO -> result == 0
        BetKind.NUMBER -> result == number
    }

    companion object {
        const val NO_NUMBER = -1
    }
}

data class RoundResult(val number: Int, val staked: Int, val payout: Int) {
    val net: Int get() = payout - staked
}

/**
 * Saldo virtual, fichas, apuestas en mesa e historial. El importe de cada ficha
 * se descuenta al colocarla y se devuelve íntegro si se limpia o se anula el tiro.
 */
class RouletteBettingManager {

    var balance = INITIAL_BALANCE
        private set

    var selectedChip = CHIPS.first()
        set(value) {
            if (value in CHIPS) field = value
        }

    private val bets = LinkedHashMap<Bet, Int>()
    private val results = ArrayDeque<Int>()

    /** Últimos resultados, el más reciente primero. */
    val history: List<Int> get() = results.toList()

    val totalOnTable: Int get() = bets.values.sum()

    val canRecharge: Boolean get() = balance == 0 && bets.isEmpty()

    fun amountOn(bet: Bet): Int = bets[bet] ?: 0

    fun amountOnKind(kind: BetKind): Int =
        bets.entries.filter { it.key.kind == kind }.sumOf { it.value }

    fun placeBet(bet: Bet): Boolean {
        if (bet.kind == BetKind.NUMBER && bet.number !in 1..36) return false
        if (balance < selectedChip) return false
        balance -= selectedChip
        bets[bet] = amountOn(bet) + selectedChip
        return true
    }

    /** Retira las apuestas y devuelve el dinero al saldo. */
    fun clearBets(): Int {
        val refund = totalOnTable
        balance += refund
        bets.clear()
        return refund
    }

    fun resolve(number: Int): RoundResult {
        val staked = totalOnTable
        val payout = bets.entries.sumOf { (bet, amount) ->
            if (bet.wins(number)) amount * bet.kind.multiplier else 0
        }
        balance += payout
        bets.clear()
        results.addFirst(number)
        while (results.size > HISTORY_SIZE) results.removeAt(results.lastIndex)
        return RoundResult(number, staked, payout)
    }

    fun recharge(): Boolean {
        if (!canRecharge) return false
        balance = INITIAL_BALANCE
        return true
    }

    /** Apuestas como tríos (tipo, número, importe) para guardar el estado. */
    fun encodeBets(): IntArray =
        bets.entries.flatMap { listOf(it.key.kind.ordinal, it.key.number, it.value) }.toIntArray()

    fun restore(savedBalance: Int, chip: Int, encodedBets: IntArray, savedHistory: IntArray) {
        balance = savedBalance.coerceAtLeast(0)
        selectedChip = chip
        bets.clear()
        for (i in 0 until encodedBets.size / 3) {
            val kind = BetKind.entries.getOrNull(encodedBets[i * 3]) ?: continue
            bets[Bet(kind, encodedBets[i * 3 + 1])] = encodedBets[i * 3 + 2]
        }
        results.clear()
        savedHistory.take(HISTORY_SIZE).forEach { results.addLast(it) }
    }

    companion object {
        const val INITIAL_BALANCE = 1000
        const val HISTORY_SIZE = 10
        val CHIPS = listOf(10, 50, 100)
    }
}
