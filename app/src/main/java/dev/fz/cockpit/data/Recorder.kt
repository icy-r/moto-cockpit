package dev.fz.cockpit.data

import android.content.ContentValues
import android.location.Location
import android.util.Log
import dev.fz.cockpit.core.LiveRide
import dev.fz.cockpit.core.Metric
import dev.fz.cockpit.core.RideKind
import dev.fz.cockpit.core.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.Executors

/** Fed by BikeService: every telemetry update, every GPS fix, and a tick at least once a second until [idle]. Always writes the real database. */
object Recorder {
    @Volatile internal var core: RecorderCore? = null
    fun onTelemetry(t: Telemetry) { core?.telemetry(t) }
    fun onLocation(l: Location) { core?.fix(System.currentTimeMillis(), l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy else 999f) }
    fun onRecords(ms: Long, trip: Pair<Long, Long>?, records: Map<Int, ByteArray>) { core?.records(ms, trip, records) }
    fun onTick(nowMs: Long, linkUp: Boolean) { core?.tick(nowMs, linkUp) }
    /** Nothing to save and no ride to close: ticks may stop until the bike is back. */
    val idle get() = core?.idle == true
}

private class Row(val t: Long, val values: Map<Metric, Double>, var lat: Double? = null, var lon: Double? = null)
private class Fix(val ms: Long, val lat: Double, val lon: Double, val accuracy: Float)

/** Everything runs on one private thread, so callers never wait for the disk and no locks are needed. */
internal class RecorderCore(private val db: Db, private val flushMs: Long = 2_000) {
    val live = MutableStateFlow<LiveRide?>(null)
    val version = MutableStateFlow(0)
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "recorder") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(thread + SupervisorJob())

    private val tracker = RideTracker()
    private val pending = ArrayDeque<Row>()
    private var flushedMs = 0L
    private var storedMs = 0L
    private var telemetryMs = 0L
    private var newFix: Fix? = null
    private var goodFix: Fix? = null
    private var linkUp = false
    @Volatile var idle = false; private set
    private var odo: Double? = null
    private var savedOdo: Double? = null
    private var activeFaults = emptySet<Int>()

    init { post { recover() } }

    private fun post(block: () -> Unit) {
        // A full disk or a bad row must not take the bike link down with it. Unsaved rows stay queued.
        scope.launch { try { block() } catch (e: Exception) { Log.e("Recorder", "Could not save", e) } }
    }

    fun telemetry(t: Telemetry) = post { onTelemetry(t) }
    fun fix(ms: Long, lat: Double, lon: Double, accuracy: Float) = post { onFix(Fix(ms, lat, lon, accuracy)) }
    /** Keeps only what is new: the bike repeats all of this on every connection. */
    fun records(ms: Long, trip: Pair<Long, Long>?, records: Map<Int, ByteArray>) = post {
        val changed = db.write { w ->
            var n = 0
            if (trip != null && w.rawQuery("SELECT fuel_raw, km_raw FROM bike_trip ORDER BY ms DESC LIMIT 1", null).list { it.getLong(0) to it.getLong(1) }.firstOrNull() != trip) {
                w.execSQL("INSERT OR REPLACE INTO bike_trip VALUES(?,?,?)", arrayOf<Any?>(ms, trip.first, trip.second)); n++
            }
            for ((id, data) in records) {
                val last = w.rawQuery("SELECT data FROM bike_record WHERE id=? ORDER BY ms DESC LIMIT 1", arrayOf(id.toString())).list { it.getBlob(0) }.firstOrNull()
                if (last == null || !last.contentEquals(data)) { w.execSQL("INSERT OR REPLACE INTO bike_record VALUES(?,?,?)", arrayOf<Any?>(id, ms, data)); n++ }
            }
            n
        }
        if (changed > 0) version.update { it + 1 }
    }
    fun tick(nowMs: Long, linkUp: Boolean) = post {
        val dropped = this.linkUp && !linkUp
        this.linkUp = linkUp
        if (dropped) saveParked()
        tracker.expire(nowMs)?.let(::finish)
        if (dropped || nowMs - flushedMs >= flushMs) flush(nowMs)
        idle = !linkUp && tracker.ride == null && odo == savedOdo
    }

    /** Ends the ride now instead of waiting for the stall timeout. */
    fun stop() = post { tracker.stop()?.let(::finish) }

    suspend fun <T> exclusive(block: () -> T): T = withContext(thread) { block() }

    /** For long writes that would hold up recording. Refuses during a ride. */
    suspend fun <T> betweenRides(block: () -> T): T = exclusive {
        check(tracker.ride == null) { "Finish the ride first" }
        block().also { version.update { it + 1 } }
    }

    private fun onTelemetry(t: Telemetry) {
        telemetryMs = t.timeMs
        val before = tracker.ride
        val over = tracker.onTelemetry(t)
        if (over != null) finish(over)
        t[Metric.ODO]?.takeIf { it > 0 }?.let { odo = it }
        val ride = tracker.ride
        if (ride != null) {
            if (ride !== before) storedMs = 0
            if (t.timeMs - storedMs >= 190 || t.timeMs < storedMs) { // 5 per second, with room for jitter
                storedMs = t.timeMs
                val f = newFix?.takeIf { t.timeMs - it.ms < 3_000 }
                newFix = null
                pending.addLast(Row(t.timeMs, t.values, f?.lat, f?.lon))
            }
            live.value = LiveRide(ride.startMs, ride.startMs, ride.distanceKm, ride.movingMs, ride.maxSpeed, ride.fuel?.let { it / 1000 * factor }, ride.hasRoute)
        }
        if (t.timeMs - flushedMs >= flushMs || t.timeMs < flushedMs) flush(t.timeMs)
        checkFault(t)
    }

    private fun onFix(f: Fix) {
        // Only while the bike is talking: afterwards the phone may be walking away from it.
        val withBike = f.ms - telemetryMs < 5_000
        if (withBike && f.accuracy < 30) goodFix = f
        if (f.accuracy > 50) return
        val ride = tracker.ride ?: return
        if (f.ms - ride.lastEngineOnMs > 60_000) return
        ride.addFix(f.ms, f.lat, f.lon)
        if (f.ms - telemetryMs < 2_000) newFix = f else pending.addLast(Row(f.ms, emptyMap(), f.lat, f.lon))
    }

    private fun checkFault(t: Telemetry) {
        val count = t[Metric.FAULTS] ?: return
        val now = if (count > 0) activeFaults + (t[Metric.FAULT_CODE]?.toInt() ?: 0) else emptySet()
        if (now == activeFaults) return
        db.write { w ->
            (now - activeFaults).forEach { code ->
                w.insertOrThrow("fault", null, ContentValues().apply {
                    put("ms", t.timeMs); put("code", code); put("odo", t[Metric.ODO] ?: odo)
                    put("snapshot", JSONObject(t.values.mapKeys { it.key.name }).toString())
                })
            }
            w.setMeta("active_faults", now.joinToString(",")) // so a restart does not log the same fault again
        }
        activeFaults = now
        version.update { it + 1 }
    }

    private fun flush(nowMs: Long) {
        flushedMs = nowMs
        val ride = tracker.ride
        if ((ride == null || pending.isEmpty()) && odo == savedOdo) return
        db.write { w ->
            if (ride != null) insert(w, ride)
            odo?.let { w.setMeta("odo", it.toString()) }
        }
        pending.clear()
        savedOdo = odo
    }

    private fun insert(w: android.database.sqlite.SQLiteDatabase, ride: RideMath) {
        w.execSQL("INSERT OR IGNORE INTO ride(id, end_ms, open, resting_volts) VALUES(?,?,1,?)", arrayOf<Any?>(ride.startMs, ride.startMs, ride.restingVolts))
        for (r in pending) {
            val v = ContentValues(r.values.size + 4)
            v.put("ride_id", ride.startMs); v.put("t", r.t); v.put("lat", r.lat); v.put("lon", r.lon)
            r.values.forEach { (m, x) -> v.put("\"${m.name}\"", x) }
            w.insertWithOnConflict("sample", null, v, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    private fun finish(r: RideMath) {
        live.value = null
        // If this fails the ride stays marked open and is rebuilt at next start; its rows must not leak into the next ride.
        try { save(r) } finally { pending.clear() }
        savedOdo = odo
        saveParked()
        version.update { it + 1 }
    }

    private fun save(r: RideMath) {
        db.write { w ->
            insert(w, r)
            w.delete("sample", "ride_id=? AND t>?", arrayOf(r.startMs.toString(), r.lastEngineOnMs.toString()))
            w.update("ride", ContentValues().apply {
                put("open", 0); put("end_ms", r.lastEngineOnMs)
                put("kind", (if (r.isWarmup) RideKind.WARMUP else RideKind.RIDE).name)
                put("distance_km", r.distanceKm); put("moving_ms", r.movingMs); put("idle_ms", r.idleMs)
                put("avg_speed", r.avgSpeed); put("max_speed", r.maxSpeed); put("max_rpm", r.maxRpm); put("fuel_ml", r.fuel)
                put("max_temp", r.maxTemp); put("min_volts", r.minVolts); put("hard_brakes", r.hardBrakes); put("best_0_60_ms", r.best0to60Ms)
                put("start_odo", r.startOdo); put("end_odo", r.endOdo); put("has_route", if (r.hasRoute) 1 else 0)
                put("cruise_temp", r.cruiseTemp); put("warmup_ms", r.warmupMs)
            }, "id=?", arrayOf(r.startMs.toString()))
            odo?.let { w.setMeta("odo", it.toString()) }
        }
    }

    private fun saveParked() {
        val f = goodFix ?: return
        db.write { it.setMeta("parked", JSONObject(mapOf("lat" to f.lat, "lon" to f.lon, "ms" to f.ms, "acc" to f.accuracy.toDouble())).toString()) }
        version.update { it + 1 }
    }

    /** Learned from fill-ups; refreshed by the store when a fill is added or removed. */
    @Volatile var factor = 1.0

    /** A ride still marked open means the app died. Rebuild it from its samples, then carry on with it or close it. */
    private fun recover() {
        activeFaults = db.meta("active_faults").orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toSet()
        val open = db.use { d -> d.rawQuery("SELECT id, resting_volts FROM ride WHERE open=1 ORDER BY id", null).list { it.getLong(0) to it.dbl("resting_volts") } }
        for ((id, volts) in open) {
            val m = RideMath(id, volts)
            db.use { d ->
                d.rawQuery("SELECT * FROM sample WHERE ride_id=? ORDER BY t", arrayOf(id.toString())).use { c ->
                    val cols = Metric.entries.map { it to c.getColumnIndexOrThrow(it.name) }
                    while (c.moveToNext()) {
                        val t = c.lng("t")!!
                        val lat = c.dbl("lat"); val lon = c.dbl("lon")
                        if (lat != null && lon != null) m.addFix(t, lat, lon)
                        val values = cols.mapNotNull { (k, i) -> if (c.isNull(i)) null else k to c.getDouble(i) }.toMap()
                        if (values.isNotEmpty()) m.add(Telemetry(t, values))
                    }
                }
            }
            if (id == open.last().first && System.currentTimeMillis() - m.lastEngineOnMs in 0 until STALL_MS) tracker.resume(m) else finish(m)
        }
    }
}
