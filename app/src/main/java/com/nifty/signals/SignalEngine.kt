package com.nifty.signals

import java.time.LocalTime
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Strategy ki saari settings yahan hain. */
object Config {
    const val POLL_SECONDS = 3L
    const val STRIKES_EACH_SIDE = 10   // ATM ke dono taraf kitni strikes
    const val WARMUP = 20              // itne 1-minute bar ke baad hi signal
    const val LOOKBACK = 60            // z-score pichhle itne bar par
    const val Z_NBP = 2.0              // buying pressure ka threshold
    const val Z_CHANGE = 1.0           // pressure me achanak badlav
    const val MIN_PREMIUM = 10.0
    const val MAX_SPREAD = 0.02
    const val ATR_MULT = 2.0
    const val MIN_RISK = 0.08
    const val MAX_RISK = 0.20
    const val REWARD = 2.0             // TP = risk x 2
    const val TIME_STOP_MIN = 15
    const val COOLDOWN_MIN = 10
    val ENTRY_FROM: LocalTime = LocalTime.of(10, 0)
    val ENTRY_TILL: LocalTime = LocalTime.of(14, 45)
    val SQUARE_OFF: LocalTime = LocalTime.of(15, 15)
}

class Quote(val ltp: Double, val bid: Double, val ask: Double, val volume: Long)
class ChainRow(val strike: Double, val call: Quote?, val put: Quote?)
class StrikeView(val strike: Double, val ce: Tracker, val pe: Tracker)
enum class State { WAIT, HOLD, EXIT }

/** Ek strike ke CE ya PE ka hisaab. */
class Tracker(private val isCall: Boolean) {
    var ltp = 0.0
    var state = State.WAIT
    var entry = 0.0
    var sl = 0.0
    var tp = 0.0
    var pnl = 0.0
    var fresh = false
    var exitReason = ""
    val bars: Int get() = nbpHist.size

    private val nbpHist = ArrayDeque<Double>()
    private val rangeHist = ArrayDeque<Double>()
    private var minute = -1
    private var eventMinute = 0
    private var lastSec = 0
    private var lastVolume = 0L
    private var side = 0
    private var nbp = 0.0
    private var high = 0.0
    private var low = 0.0
    private var zNbp = 0.0
    private var zChange = 0.0

    /** Har poll par chalta hai. Trade abhi band hua to P&L points, warna null. */
    fun update(q: Quote, now: LocalTime, trend: Int): Double? {
        val m = now.hour * 60 + now.minute
        val barClosed = minute != -1 && m != minute
        if (barClosed) closeBar()
        if (m != minute) {
            minute = m
            nbp = 0.0
            high = q.ltp
            low = q.ltp
        }

        // Lee-Ready: LTP mid se upar = buyer, neeche = seller, barabar = pichhle LTP se tulna
        val mid = if (q.bid > 0 && q.ask > 0) (q.bid + q.ask) / 2 else q.ltp
        side = when {
            q.ltp > mid + 0.001 -> 1
            q.ltp < mid - 0.001 -> -1
            q.ltp > ltp -> 1
            q.ltp < ltp -> -1
            else -> side
        }
        // 30 second se bade gap ka volume nahi ginte, warna jhootha spike banega
        val sec = now.toSecondOfDay()
        if (sec - lastSec <= 30) nbp += side * max(0L, q.volume - lastVolume).toDouble()
        lastSec = sec
        lastVolume = q.volume
        ltp = q.ltp
        high = max(high, ltp)
        low = min(low, ltp)

        if (state == State.HOLD && q.bid > 0) {
            val held = m - eventMinute
            val risk = (tp - entry) / Config.REWARD
            fresh = held < 1
            pnl = q.bid - entry
            if (pnl >= risk) sl = max(sl, entry)
            val reason = when {
                q.bid <= sl -> if (sl < entry) "SL hit" else "Cost par exit"
                q.bid >= tp -> "TP hit"
                now >= Config.SQUARE_OFF -> "3:15 square-off"
                barClosed && zNbp < -Config.Z_NBP -> "Selling pressure"
                held >= Config.TIME_STOP_MIN && pnl < risk / 2 -> "Time stop"
                else -> null
            }
            if (reason != null) {
                state = State.EXIT
                exitReason = reason
                eventMinute = m
                return pnl
            }
        }

        if (state == State.EXIT && m - eventMinute >= Config.COOLDOWN_MIN) state = State.WAIT

        if (state == State.WAIT) {
            val price = if (q.ask > 0) q.ask else q.ltp
            val atr = if (rangeHist.isEmpty()) 0.0 else rangeHist.takeLast(14).average()
            val risk = (atr * Config.ATR_MULT)
                .coerceIn(price * Config.MIN_RISK, price * Config.MAX_RISK)
            entry = price
            sl = price - risk
            tp = price + risk * Config.REWARD
            pnl = 0.0

            val pressure = barClosed && zNbp > Config.Z_NBP && zChange > Config.Z_CHANGE
            val withTrend = trend == (if (isCall) 1 else -1)
            val liquid = q.bid > 0 && q.ask > 0 && price >= Config.MIN_PREMIUM &&
                q.ask - q.bid <= mid * Config.MAX_SPREAD
            val inTime = now >= Config.ENTRY_FROM && now <= Config.ENTRY_TILL
            if (pressure && withTrend && liquid && inTime) {
                state = State.HOLD
                eventMinute = m
                fresh = true
            }
        }
        return null
    }

    private fun closeBar() {
        if (minute !in 555..929) return   // sirf 9:15 se 3:30 ke bar
        if (nbpHist.size >= Config.WARMUP) {
            val prev = nbpHist.toList()
            zNbp = zScore(nbp, prev)
            zChange = zScore(nbp - prev.last(), prev.zipWithNext { a, b -> b - a })
        }
        nbpHist.addLast(nbp)
        rangeHist.addLast(high - low)
        if (nbpHist.size > Config.LOOKBACK) {
            nbpHist.removeFirst()
            rangeHist.removeFirst()
        }
    }

    private fun zScore(x: Double, hist: List<Double>): Double {
        val mean = hist.average()
        val sd = sqrt(hist.sumOf { (it - mean) * (it - mean) } / hist.size)
        return if (sd > 0) (x - mean) / sd else 0.0
    }
}

class SignalEngine {
    var spot = 0.0
    var trend = 0
    var atm = 0.0
    var trades = 0
    var wins = 0
    var net = 0.0
    private val strikes = sortedMapOf<Double, StrikeView>()
    private val spotHist = ArrayDeque<Double>()
    private var spotMinute = -1

    fun onChain(newSpot: Double, rows: List<ChainRow>, now: LocalTime) {
        if (newSpot > 0) spot = newSpot
        val m = now.hour * 60 + now.minute
        if (m != spotMinute) {
            spotMinute = m
            spotHist.addLast(spot)
            if (spotHist.size > Config.WARMUP) spotHist.removeFirst()
        }
        val avg = spotHist.average()
        trend = when {
            spotHist.size < Config.WARMUP -> 0
            spot > avg -> 1
            spot < avg -> -1
            else -> 0
        }
        for (r in rows) {
            val v = strikes.getOrPut(r.strike) {
                StrikeView(r.strike, Tracker(true), Tracker(false))
            }
            for ((tracker, quote) in listOf(v.ce to r.call, v.pe to r.put)) {
                if (quote == null) continue
                val closed = tracker.update(quote, now, trend) ?: continue
                trades++
                net += closed
                if (closed > 0) wins++
            }
        }
    }

    /** ATM ke aas-paas ki strikes, aur jahan bhi trade chal raha ho */
    fun visible(): List<StrikeView> {
        val all = strikes.values.toList()
        val i = all.indices.minByOrNull { abs(all[it].strike - spot) } ?: return emptyList()
        atm = all[i].strike
        return all.filterIndexed { k, v ->
            abs(k - i) <= Config.STRIKES_EACH_SIDE ||
                v.ce.state == State.HOLD || v.pe.state == State.HOLD
        }
    }

    fun active(): List<String> = strikes.values.flatMap { v ->
        listOf("CE" to v.ce, "PE" to v.pe)
            .filter { it.second.state == State.HOLD }
            .map { "${v.strike.toInt()} ${it.first}" }
    }
}