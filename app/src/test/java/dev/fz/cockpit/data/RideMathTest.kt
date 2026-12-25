package dev.fz.cockpit.data

import dev.fz.cockpit.core.Fill
import dev.fz.cockpit.core.Level
import dev.fz.cockpit.core.Metric
import dev.fz.cockpit.core.Telemetry
import org.junit.Assert.*
import org.junit.Test

class RideMathTest {
    private fun t(s: Double, vararg v: Pair<Metric, Number>) = Telemetry((s * 1000).toLong(), v.associate { it.first to it.second.toDouble() })
    private val rpm = Metric.RPM; private val spd = Metric.SPEED

    @Test fun startsWithEngineAndEndsAtLastEngineOn() {
        val k = RideTracker()
        listOf(12.6, 12.6, 9.8).forEachIndexed { i, v -> k.onTelemetry(t(i.toDouble(), rpm to 0, Metric.BATTERY to v)) }
        assertNull(k.ride)
        k.onTelemetry(t(3.0, rpm to 1400))
        assertEquals(12.6, k.ride!!.restingVolts!!, 0.0)
        k.onTelemetry(t(10.0, rpm to 0))
        assertNull(k.expire(182_999))
        val done = k.expire(183_000)!!
        assertEquals(3_000, done.lastEngineOnMs)
        assertNull(k.ride)
    }

    @Test fun gearComesFromRevsAndSpeed() {
        // Typical moments from the first real rides.
        assertEquals(listOf(1, 2, 3, 4, 5), listOf(2530.0 to 10.0, 3320.0 to 20.0, 3630.0 to 30.0, 3810.0 to 40.0, 3820.0 to 48.0).map { (r, s) -> estimateGear(r, s, "BST1") })
        assertNull("stopped", estimateGear(1500.0, 0.0, "BST1"))
        assertNull("clutch in, rolling", estimateGear(1500.0, 40.0, "BST1"))
        assertNull("between gears", estimateGear(3500.0, 25.0, "BST1"))
        assertNull("a bike nobody measured", estimateGear(3820.0, 48.0, "XYZ1"))
        assertEquals("a real gear wins", 2.0, mapOf(Metric.GEAR to 2.0, rpm to 3820.0, spd to 48.0).withGear("BST1")[Metric.GEAR]!!, 0.0)
    }

    @Test fun shortStallIsBridgedLongOneSplits() {
        val k = RideTracker()
        k.onTelemetry(t(0.0, rpm to 1400)); val first = k.ride
        k.onTelemetry(t(1.0, rpm to 0))
        assertNull(k.onTelemetry(t(170.0, rpm to 1400)))
        assertSame(first, k.ride)
        assertSame(first, k.onTelemetry(t(400.0, rpm to 1400))) // no tick arrived in between
        assertEquals(400_000, k.ride!!.startMs)
    }

    @Test fun speedStartsARideOnlyWithoutRpm() {
        val k = RideTracker()
        k.onTelemetry(t(0.0, rpm to 0, spd to 5)); assertNull(k.ride)
        k.onTelemetry(t(1.0, spd to 5)); assertNotNull(k.ride)
    }

    private fun run(seconds: Int, kmh: Int, odo: ((Int) -> Double)? = null) = RideMath(0, null).apply {
        for (i in 0..seconds) add(t(i.toDouble(), *listOfNotNull(rpm to 4000, spd to kmh, odo?.let { Metric.ODO to it(i) }).toTypedArray()))
    }

    @Test fun under200MetresIsWarmup() {
        assertTrue(run(19, 36).isWarmup)
        assertFalse(run(21, 36).isWarmup)
    }

    @Test fun odometerAnchorsDistance() {
        assertEquals(1.0, run(100, 36).distanceKm, 1e-6)
        assertEquals(1.04, run(104, 36) { 100 + it / 104 * 1.0 }.distanceKm, 1e-6) // speed refines inside 0.1 km
        assertEquals(1.9, run(100, 36) { if (it == 100) 102.0 else 100.0 }.distanceKm, 1e-6) // speed under-read
        val noSpeed = RideMath(0, null).apply { add(t(0.0, rpm to 4000, Metric.ODO to 100)); add(t(60.0, rpm to 4000, Metric.ODO to 101.2)) }
        assertEquals(1.2, noSpeed.distanceKm, 1e-6)
    }

    @Test fun gapIsNotIntegratedButOdometerCoversIt() {
        val m = RideMath(0, null)
        listOf(0.0, 1.0, 101.0, 102.0).forEach { m.add(t(it, rpm to 4000, spd to 36)) }
        assertEquals(0.02, m.distanceKm, 1e-6)
        assertEquals(2_000, m.movingMs)
    }

    @Test fun zeroToSixtyIsInterpolated() {
        val m = RideMath(0, null)
        listOf(0 to 0, 1 to 0, 2 to 20, 3 to 40, 4 to 55, 5 to 65).forEach { (s, v) -> m.add(t(s.toDouble(), rpm to 5000, spd to v)) }
        assertEquals(3_500L, m.best0to60Ms)
        m.add(t(6.0, rpm to 5000, spd to 70)); assertEquals(3_500L, m.best0to60Ms)
        val holed = RideMath(0, null)
        listOf(0 to 0, 1 to 20, 9 to 50, 10 to 61).forEach { (s, v) -> holed.add(t(s.toDouble(), rpm to 5000, spd to v)) }
        assertNull(holed.best0to60Ms)
    }

    @Test fun hardBrakeCountsOnce() {
        val m = RideMath(0, null)
        var s = 0.0
        for (v in listOf(60, 60, 60, 60, 60, 60, 56, 52, 48, 44, 40, 36, 32, 32, 32, 32, 32, 32, 32, 31, 30, 30, 29)) { m.add(t(s, rpm to 3000, spd to v)); s += 0.2 }
        assertEquals(1, m.hardBrakes)
    }

    @Test fun fuelTotalMayRestart() {
        assertEquals(1.0, injectedDelta(655.0, 1.0, 1000), 1e-9)
        assertEquals(0.5, injectedDelta(300.0, 0.5, 1000), 1e-9)
        assertEquals(0.0, injectedDelta(10.0, 400.0, 1000), 1e-9)
        val m = RideMath(0, null)
        assertNull(m.fuel)
        listOf(654.0, 655.0, 0.64, 1.64).forEachIndexed { i, v -> m.add(t(i.toDouble(), rpm to 3000, Metric.INJECTED to v)) }
        assertEquals(2.64, m.fuel!!, 1e-9)
    }

    @Test fun idleAndMovingAreSeparate() {
        val m = RideMath(0, null)
        listOf(0, 0, 0, 30, 30).forEachIndexed { i, v -> m.add(t(i.toDouble(), rpm to 1400, spd to v)) }
        assertEquals(2_000, m.idleMs); assertEquals(2_000, m.movingMs)
    }

    @Test fun fuelFactorNeedsTwoFullFills() {
        fun fill(ms: Long, odo: Double, l: Double, full: Boolean = true) = Fill(ms, ms, odo, l, null, full)
        val rides = listOf(RideFuel(5, 9.0, 300.0), RideFuel(15, 1.0, 50.0), RideFuel(25, 1.0, 50.0))
        assertNull(fuelFactor(listOf(fill(10, 100.0, 8.0)), rides))
        assertEquals(1.1, fuelFactor(listOf(fill(10, 100.0, 8.0), fill(20, 150.0, 1.0, false), fill(30, 200.0, 1.2)), rides)!!, 1e-9)
        assertNull(fuelFactor(listOf(fill(10, 100.0, 8.0), fill(30, 400.0, 6.0)), rides)) // mostly unrecorded
    }

    @Test fun trendComparesWithOwnHistory() {
        assertNull(trend(List(9) { 12.6 }, false, 0.1))
        val steady = List(9) { 12.6 + (it % 2) * 0.05 }
        assertEquals(Level.OK, trend(steady + listOf(12.6, 12.6, 12.55), false, 0.1)!!.level)
        assertEquals(Level.ACT, trend(steady + listOf(12.2, 12.2, 12.2), false, 0.1)!!.level)
        assertEquals(Level.OK, trend(steady + listOf(13.0, 13.0, 13.0), false, 0.1)!!.level)
    }

    @Test fun insightsLearnFirst() {
        val r = RideVitals(12.6, 90.0, 45.0, null)
        assertEquals(listOf(Level.LEARNING), buildInsights(List(9) { r }).map { it.level })
        assertEquals(listOf(Level.OK, Level.OK, Level.OK), buildInsights(List(12) { r }).map { it.level })
    }

    @Test fun demoRideLooksLikeThisBike() {
        val sim = Sim(kotlin.random.Random(1), 2262.0, 5.0)
        val k = RideTracker()
        var fast: RideMath? = null
        for (i in 1..1500) k.onTelemetry(sim.step(i * 1000L, 1.0)).also { fast = k.ride }
        val r = fast!!
        println("demo: ${r.distanceKm} km, ${r.distanceKm / (r.fuel!! / 1000)} km/l, max ${r.maxSpeed} km/h ${r.maxRpm} rpm, ${r.maxTemp} C, cruise ${r.cruiseTemp}, 0-60 ${r.best0to60Ms}, brakes ${r.hardBrakes}, warm ${r.warmupMs}, rest ${r.restingVolts}")
        assertTrue(r.distanceKm in 5.0..30.0)
        assertTrue(r.distanceKm / (r.fuel!! / 1000) in 30.0..70.0)
        assertTrue(r.maxRpm < 9500 && r.maxTemp!! in 80.0..115.0 && r.restingVolts!! in 12.3..12.9)
    }

    @Test fun counterChangesUseTheRightWidth() {
        val old = ByteArray(8); val new = ByteArray(8).also { it[1] = 1; it[7] = 5 }
        assertEquals(listOf(dev.fz.cockpit.core.CounterChange(0xFF71, 1, 0, 1), dev.fz.cockpit.core.CounterChange(0xFF71, 4, 0, 5)), counterChanges(0xFF71, old, new))
        assertEquals(listOf(dev.fz.cockpit.core.CounterChange(0xFF75, 1, 0, 65536), dev.fz.cockpit.core.CounterChange(0xFF75, 2, 0, 5)), counterChanges(0xFF75, old, new))
    }

    @Test fun usualNeedsThreeRides() {
        assertEquals(null, dev.fz.cockpit.ui.median(listOf(1.0, 2.0)))
        assertEquals(2.0, dev.fz.cockpit.ui.median(listOf(9.0, 1.0, 2.0))!!, 0.0)
        assertEquals(2.5, dev.fz.cockpit.ui.median(listOf(9.0, 1.0, 2.0, 3.0))!!, 0.0)
    }
}
