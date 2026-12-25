package dev.fz.cockpit.data

import android.content.ContentValues
import dev.fz.cockpit.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/** Writes synthetic telemetry to Bike.publish while Prefs.demo is on, into a separate demo database. */
object Demo {
    internal lateinit var open: () -> Pair<Db, RecorderCore>
    private const val DAY = 86_400_000L

    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.Default) { Prefs.version.map { Prefs.demo }.distinctUntilChanged().collectLatest { if (it) ride() } }
    }

    private suspend fun ride() {
        val (db, core) = open()
        core.exclusive { }
        if (db.meta("seeded") != SEED) seed(db)
        val link = Bike.link.value
        val seen = Bike.seen.value
        try {
            val sim = Sim(Random.Default, db.meta("odo")?.toDoubleOrNull() ?: 2262.0, restSeconds = 4.0)
            var last = System.currentTimeMillis()
            var n = 0
            while (true) {
                delay(200)
                val now = System.currentTimeMillis()
                val t = sim.step(now, (now - last) / 1000.0)
                last = now
                Bike.link.value = LinkState.LIVE
                Bike.publish(t)
                if (n++ % 5 == 0) sim.position().let { (lat, lon) -> core.fix(now, lat, lon, 4f) }
                core.telemetry(t)
                core.tick(now, true)
            }
        } finally {
            core.stop()
            Bike.link.value = link
            Bike.telemetry.value = null
            Bike.seen.value = seen
        }
    }

    private suspend fun seed(db: Db) {
        db.write { w -> listOf("ride", "fill", "service_record", "fault", "meta").forEach { w.delete(it, null, null) } } // a half-finished seed
        val core = RecorderCore(db, flushMs = 120_000)
        val rnd = Random(150)
        val today = System.currentTimeMillis()
        var odo = 1800.0
        var litres = 0.0
        val fills = mutableListOf<Triple<Long, Double, Double>>()
        for (i in 0 until 25) {
            var ms = today - (60 - i * 2.4).toLong() * DAY + rnd.nextLong(-3, 4) * 3_600_000L
            val sim = Sim(rnd, odo, restSeconds = 5.0, hot = if (i > 21) 9.0 else 0.0)
            repeat(rnd.nextInt(600, 1900)) { n ->
                ms += 1000
                val t = sim.step(ms, 1.0)
                if (n % 2 == 0) sim.position().let { (lat, lon) -> core.fix(ms, lat, lon, 4f) }
                core.telemetry(t)
            }
            core.stop()
            core.exclusive { }
            litres += sim.burntMl / 1000 * 1.06 // the pump disagrees a little with the bike
            odo = sim.odo
            if (i % 6 == 5) { fills += Triple(ms + 60_000, odo, litres); litres = 0.0 }
        }
        db.write { w ->
            fills.forEach { (ms, o, l) -> w.execSQL("INSERT INTO fill(ms, odo, litres, cost, full) VALUES(?,?,?,NULL,1)", arrayOf<Any?>(ms, o, l)) }
            fun service(name: String, daysAgo: Int, km: Double, everyKm: Int, everyDays: Int?) {
                val ms = today - daysAgo * DAY
                w.update("service_item", ContentValues().apply { put("every_km", everyKm); put("every_days", everyDays); put("last_km", km); put("last_ms", ms) }, "name=?", arrayOf(name))
                w.execSQL("INSERT INTO service_record(item_id, item_name, ms, odo, cost, note) SELECT id, name, ?, ?, NULL, 'Demo entry' FROM service_item WHERE name=?", arrayOf<Any?>(ms, km, name))
            }
            // Made-up intervals, for the demo only.
            service("Engine oil", 58, 1810.0, 500, 180)
            service("Chain clean & lube", 9, odo - 60, 300, null)
            service("Air filter", 58, 1810.0, 4000, null)
            w.setMeta("seeded", SEED)
        }
        open().second.version.value++
    }
}

/** Raise it to have existing demo data made again. */
private const val SEED = "3"

/** A gentle city-and-open-road ride on a 150 cc five-speed, looping around Hyde Park. */
internal class Sim(private val rnd: Random, var odo: Double, private val restSeconds: Double, private val hot: Double = 0.0) {
    private val loop = listOf(51.5132 to -0.1589, 51.5027 to -0.1527, 51.5017 to -0.1745, 51.5019 to -0.1870, 51.5103 to -0.1870, 51.5117 to -0.1755, 51.5132 to -0.1589)
    private val legs = loop.zipWithNext { a, b -> metres(a.first, a.second, b.first, b.second) }
    private val perGearKmh = doubleArrayOf(0.0, 3.95, 6.02, 8.27, 10.49, 12.56) // km/h per 1000 rpm
    private var clock = 0.0
    private var hold = 3.0
    private var target = 0.0
    private var speed = 0.0
    private var gear = 0
    private var temp = 28.0
    private var metresDone = 0.0
    private var counter = rnd.nextDouble(600.0)
    private val rest = 12.6 + rnd.nextDouble(-0.08, 0.08)
    var burntMl = 0.0; private set

    fun step(ms: Long, dt: Double): Telemetry {
        clock += dt
        val running = clock > restSeconds
        hold -= dt
        if (running && hold <= 0) {
            target = if (target > 0 && rnd.nextInt(5) == 0) 0.0 else rnd.nextDouble(28.0, if (rnd.nextInt(3) == 0) 92.0 else 62.0)
            hold = if (target == 0.0) rnd.nextDouble(6.0, 22.0) else rnd.nextDouble(12.0, 40.0)
        }
        val before = speed
        val pull = max(1.5, 13.0 - speed * 0.12) // km/h per second
        val brake = if (target == 0.0 && rnd.nextInt(400) == 0) 20.0 else 9.0
        speed = if (speed < target) min(target, speed + pull * dt) else max(target, speed - brake * dt)
        val accel = if (dt > 0) (speed - before) / dt else 0.0
        val km = (speed + before) / 2 * dt / 3600
        odo += km
        metresDone += km * 1000

        gear = if (speed < 1) 0 else (1..5).firstOrNull { speed / perGearKmh[it] * 1000 < if (accel > 2) 6800 else 5200 } ?: 5
        val rpm = when {
            !running -> 0.0
            gear == 0 -> 1400.0 + rnd.nextDouble(-40.0, 40.0)
            else -> max(1600.0, speed / perGearKmh[gear] * 1000) + rnd.nextDouble(-30.0, 30.0)
        }
        val throttle = if (!running || accel < -1) 0.0 else (speed * speed / 130 + accel * 4).coerceIn(0.0, 100.0)
        if (running) temp += (92 + hot + throttle * 0.12 - speed * 0.06 - temp) * (1 - exp(-dt / 170))
        val ml = if (running) (0.055 + rpm / 9000 * throttle / 100 * 1.15 + speed / 3600 * 9) * dt else 0.0
        burntMl += ml
        counter = (counter + ml) % 655.36

        fun r(v: Double, step: Double) = Math.round(v / step) * step
        return Telemetry(ms, mapOf(
            Metric.SPEED to r(speed, 1.0), Metric.RPM to r(rpm, 1.0), Metric.THROTTLE to r(throttle, 0.5),
            Metric.ENGINE_TEMP to r(temp, 1.0), Metric.AIR_TEMP to r(31 + abs(temp - 28) * 0.08, 1.0),
            Metric.BATTERY to r(if (running) 14.1 - (if (rpm < 1500) 0.3 else 0.0) else rest, 0.07), Metric.ODO to Math.floor(odo * 10) / 10,
            Metric.LOAD to r(if (running) 18 + throttle * 0.75 else 0.0, 1.0), Metric.INJECTED to r(counter, 0.01),
            Metric.FAULTS to 0.0, // no gear or brake: the real bike does not send them
        ))
    }

    fun position(): Pair<Double, Double> {
        var m = metresDone % legs.sum()
        for ((i, leg) in legs.withIndex()) {
            if (m <= leg) return (loop[i].first + (loop[i + 1].first - loop[i].first) * m / leg) to (loop[i].second + (loop[i + 1].second - loop[i].second) * m / leg)
            m -= leg
        }
        return loop.last()
    }
}
