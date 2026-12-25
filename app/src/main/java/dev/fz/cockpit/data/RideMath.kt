package dev.fz.cockpit.data

import dev.fz.cockpit.core.CounterChange
import dev.fz.cockpit.core.Fill
import dev.fz.cockpit.core.Level
import dev.fz.cockpit.core.Metric
import dev.fz.cockpit.core.Telemetry
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Pure ride logic: no Android, no clock. All times come from the data. */

const val STALL_MS = 180_000L // a stop shorter than this does not split a ride
const val WARMUP_KM = 0.2
private const val GAP_MS = 3_000L // longer silence: do not integrate across it
private const val HARD_BRAKE = 4.0 // m/s2, averaged over up to one second
private const val ODO_STEP = 0.1 // km, the bike's odometer resolution

fun engineOn(t: Telemetry) = (t[Metric.RPM] ?: t[Metric.SPEED] ?: 0.0) > 0

/**
 * Fuel used between two INJECTED readings, in ml. link/ sends a running total that restarts at 0 with the service.
 * Checked on a real ride: 57.52 ml here, 57.54 ml in the bike's own trip record.
 */
fun injectedDelta(prev: Double, cur: Double, dtMs: Long): Double {
    val step = if (cur >= prev) cur - prev else cur
    val plausible = 5.0 + dtMs / 1000.0 * 5.0 // several times what a 150 cc engine can burn
    return if (step <= plausible) step else 0.0
}

/** Engine rpm for each km/h in every gear, by model code. FZ-S 2027: measured on two rides that agreed within 1%. */
private val GEARING = mapOf("BST1" to doubleArrayOf(253.2, 166.2, 120.9, 95.3, 79.6))

/** The bike does not send its gear. Null while stopped, changing gear, on the clutch, or on a model nobody has measured. */
fun estimateGear(rpm: Double?, speed: Double?, model: String?): Int? {
    val steps = GEARING[model] ?: return null
    if (rpm == null || speed == null || speed < 8 || rpm < 1200) return null
    val i = steps.indices.minBy { abs(rpm / speed / steps[it] - 1) }
    return if (abs(rpm / speed / steps[i] - 1) <= .06) i + 1 else null
}

/** Adds the estimated gear for showing only; it is never stored. A gear the bike did send wins. */
fun Map<Metric, Double>.withGear(model: String?): Map<Metric, Double> =
    if (Metric.GEAR in this) this else estimateGear(this[Metric.RPM], this[Metric.SPEED], model)?.let { this + (Metric.GEAR to it.toDouble()) } ?: this

fun metres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = Math.PI / 180
    val a = sin((lat2 - lat1) * r / 2).pow(2) + cos(lat1 * r) * cos(lat2 * r) * sin((lon2 - lon1) * r / 2).pow(2)
    return 2 * 6_371_000 * asin(sqrt(a))
}

/** Running figures for one ride. Feeding the stored samples back in rebuilds it after a crash. */
class RideMath(val startMs: Long, val restingVolts: Double?) {
    var lastEngineOnMs = startMs; private set
    var movingMs = 0L; private set
    var idleMs = 0L; private set
    var maxSpeed = 0.0; private set
    var maxRpm = 0.0; private set
    var maxTemp: Double? = null; private set
    var minVolts: Double? = null; private set
    var fuel: Double? = null; private set
    var hardBrakes = 0; private set
    var best0to60Ms: Long? = null; private set
    var startOdo: Double? = null; private set
    var endOdo: Double? = null; private set
    var hasRoute = false; private set
    var warmupMs: Long? = null; private set

    private var prev: Telemetry? = null
    private var speedSeen = false
    private var speedKm = 0.0
    private var kmBeforeOdo = 0.0
    private var gpsKm = 0.0
    private var fix: Triple<Long, Double, Double>? = null
    private var injected: Pair<Long, Double>? = null
    private var launchMs: Long? = null
    private var braking = false
    private val recent = ArrayDeque<Pair<Long, Double>>()
    private var firstTemp: Double? = null
    private var cruiseSum = 0.0
    private var cruiseN = 0

    /** Engine temperature at a steady-ish 40 to 70 km/h once warm, comparable from ride to ride. */
    val cruiseTemp get() = if (cruiseN >= 30) cruiseSum / cruiseN else null

    val distanceKm: Double get() {
        val odo = endOdo?.let { it - startOdo!! } ?: 0.0
        return when {
            // The odometer is right but coarse: use speed only to fill in within its resolution.
            odo > 0 -> if (speedSeen) speedKm.coerceIn(kmBeforeOdo + odo - ODO_STEP, kmBeforeOdo + odo + ODO_STEP) else odo
            speedSeen -> speedKm
            else -> gpsKm
        }
    }
    val avgSpeed get() = (if (movingMs > 0) movingMs else lastEngineOnMs - startMs).let { if (it > 0) distanceKm / (it / 3_600_000.0) else 0.0 }
    val isWarmup get() = distanceKm < WARMUP_KM

    fun add(t: Telemetry) {
        val p = prev
        prev = t
        val dt = if (p == null) 0 else t.timeMs - p.timeMs
        val on = engineOn(t)
        if (on) lastEngineOnMs = t.timeMs

        t[Metric.RPM]?.let { maxRpm = max(maxRpm, it) }
        t[Metric.BATTERY]?.let { minVolts = min(minVolts ?: it, it) }
        t[Metric.ODO]?.takeIf { it > 0 }?.let {
            if (startOdo == null) { startOdo = it; kmBeforeOdo = speedKm }
            endOdo = max(endOdo ?: it, it)
        }
        t[Metric.INJECTED]?.let { cur ->
            fuel = (fuel ?: 0.0) + (injected?.let { (ms, last) -> injectedDelta(last, cur, max(0, t.timeMs - ms)) } ?: 0.0)
            injected = t.timeMs to cur
        }
        val v = t[Metric.SPEED]
        t[Metric.ENGINE_TEMP]?.let { temp ->
            maxTemp = max(maxTemp ?: temp, temp)
            val first = firstTemp ?: temp.also { firstTemp = it }
            if (warmupMs == null && first < 45 && temp >= 60) warmupMs = t.timeMs - startMs
            if (v != null && v in 40.0..70.0 && t.timeMs - startMs > 300_000) { cruiseSum += temp; cruiseN++ }
        }
        if (v == null) return
        speedSeen = true
        maxSpeed = max(maxSpeed, v)
        val pv = p?.get(Metric.SPEED)
        val joined = pv != null && dt in 1..GAP_MS
        if (joined) {
            speedKm += (v + pv) / 2 * dt / 3_600_000.0
            if (on) if (v >= 3) movingMs += dt else idleMs += dt
        } else recent.clear()

        val launch = launchMs
        when {
            v <= 0 -> launchMs = t.timeMs
            !joined -> launchMs = null
            launch != null && v >= 60 -> {
                val crossed = p.timeMs + (dt * (60 - pv) / (v - pv)).toLong()
                (crossed - launch).takeIf { it in 1..20_000 }?.let { best0to60Ms = min(best0to60Ms ?: it, it) }
                launchMs = null
            }
        }

        while (recent.isNotEmpty() && t.timeMs - recent.first().first > 1000) recent.removeFirst()
        val slowing = recent.filter { t.timeMs - it.first >= 400 }.maxOfOrNull { (ms, was) -> (was - v) / 3.6 / ((t.timeMs - ms) / 1000.0) } ?: 0.0
        if (slowing >= HARD_BRAKE && !braking) { braking = true; hardBrakes++ } else if (slowing < HARD_BRAKE / 2) braking = false
        recent.addLast(t.timeMs to v)
    }

    fun addFix(ms: Long, lat: Double, lon: Double) {
        hasRoute = true
        val f = fix
        if (f != null) {
            val m = metres(f.second, f.third, lat, lon)
            if (m < 5 || ms <= f.first) return // jitter: wait until really moved
            if (m / ((ms - f.first) / 1000.0) in 1.0..60.0) gpsKm += m / 1000
        }
        fix = Triple(ms, lat, lon)
    }
}

/** Decides when a ride starts and ends. */
class RideTracker {
    var ride: RideMath? = null; private set
    private val resting = ArrayDeque<Pair<Long, Double>>()

    /** Returns the ride that this reading proves to be over, if any. */
    fun onTelemetry(t: Telemetry): RideMath? {
        val ended = expire(t.timeMs)
        if (ride == null) {
            if (engineOn(t)) {
                val volts = resting.filter { t.timeMs - it.first in 0..120_000 }.map { it.second }.sorted()
                ride = RideMath(t.timeMs, volts.getOrNull(volts.size / 2)) // median, so the cranking dip does not count
                resting.clear()
            } else t[Metric.BATTERY]?.let { resting.addLast(t.timeMs to it); if (resting.size > 600) resting.removeFirst() }
        }
        ride?.add(t)
        return ended
    }

    fun expire(nowMs: Long): RideMath? = ride?.takeIf { nowMs - it.lastEngineOnMs >= STALL_MS }?.also { ride = null }
    fun stop(): RideMath? = ride.also { ride = null }
    fun resume(m: RideMath) { ride = m }
}

class RideFuel(val startMs: Long, val litres: Double, val km: Double)

/** Pumped litres divided by what the bike claimed, over full-to-full stretches. Also corrects a wrong unit. */
fun fuelFactor(fills: List<Fill>, rides: List<RideFuel>): Double? {
    var pumped = 0.0
    var claimed = 0.0
    var from: Fill? = null
    var litres = 0.0
    for (f in fills.sortedBy { it.ms }) {
        litres += f.litres
        if (!f.full) continue
        from?.let { a ->
            val between = rides.filter { it.startMs in a.ms until f.ms }
            val km = between.sumOf { it.km }
            val odo = f.odo - a.odo
            // Skip stretches with too many unrecorded kilometres; scale up for the few missing ones.
            if (odo > 0 && km >= odo * 0.8) {
                pumped += litres
                claimed += between.sumOf { it.litres } * odo / km
            }
        }
        from = f
        litres = 0.0
    }
    return if (claimed > 0) pumped / claimed else null
}

class Trend(val level: Level, val usual: Double, val now: Double)

/** Last three values against all earlier ones. [noise]: a change smaller than this is never worth mentioning. */
fun trend(values: List<Double>, higherIsWorse: Boolean, noise: Double): Trend? {
    if (values.size < 10) return null
    val old = values.dropLast(3)
    val usual = old.average()
    val spread = max(sqrt(old.sumOf { (it - usual).pow(2) } / (old.size - 1)), noise)
    val now = values.takeLast(3).average()
    val off = (now - usual) / spread * if (higherIsWorse) 1 else -1
    return Trend(if (off > 3) Level.ACT else if (off > 2) Level.WATCH else Level.OK, usual, now)
}

/** Engine hours, starts, powered time, key-ons: shown elsewhere under their own names. */
internal val KNOWN_RECORDS = setOf(0xFF60, 0xFF61, 0xFF65, 0xF1A1, 0xF1A2)
/** Records that hold four-byte numbers, judging by their always-empty upper halves. The rest are read as two-byte numbers. */
private val WIDE = setOf(0xFF60, 0xFF61, 0xFF67, 0xFF6B, 0xFF6C, 0xFF6F) + (0xFF75..0xFF7F)

internal fun counterChanges(id: Int, old: ByteArray, new: ByteArray): List<CounterChange> {
    val size = if (id in WIDE) 4 else 2
    fun at(b: ByteArray, i: Int) = (0 until size).fold(0L) { v, k -> (v shl 8) or (b[i * size + k].toLong() and 0xFF) }
    return (0 until minOf(old.size, new.size) / size).mapNotNull { i -> CounterChange(id, i + 1, at(old, i), at(new, i)).takeIf { it.before != it.after } }
}
