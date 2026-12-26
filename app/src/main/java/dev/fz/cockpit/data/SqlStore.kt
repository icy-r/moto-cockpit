package dev.fz.cockpit.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import androidx.core.content.FileProvider
import dev.fz.cockpit.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private const val ENTRY = "cockpit.db"
private const val BIKE = "bike.txt"

fun SqlStore(c: Context): RideStore = SqlRideStore(c.applicationContext)

internal class SqlRideStore(private val c: Context) : RideStore {
    val realDb = Db(c, "cockpit.db")
    private val real = RecorderCore(realDb).also { Recorder.core = it }
    private val demoDb by lazy { Db(c, "demo.db") }
    private val demo by lazy { RecorderCore(demoDb) }

    private val db get() = if (Prefs.demo) demoDb else realDb
    private val core get() = if (Prefs.demo) demo else real

    override val version = MutableStateFlow(0)
    override val live = MutableStateFlow<LiveRide?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        Demo.open = { demoDb to demo }
        scope.launch {
            var watching: RecorderCore? = null
            var job: kotlinx.coroutines.Job? = null
            Prefs.version.collect {
                val now = core
                if (now === watching) return@collect
                watching = now
                job?.cancel()
                job = scope.launch {
                    combine(now.live, now.version) { l, _ -> l }.let { flow ->
                        launch { now.version.collect { version.update { it + 1 } } }
                        flow.collect { live.value = it }
                    }
                }
                launch(Dispatchers.IO) { runCatching { now.factor = factor() ?: 1.0 } }
            }
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
    private suspend fun change(block: () -> Unit) = io { block(); core.factor = factor() ?: 1.0; version.update { it + 1 } }
    private fun <T> query(sql: String, vararg args: Any, row: (Cursor) -> T): List<T> =
        db.use { d -> d.rawQuery(sql, Array(args.size) { args[it].toString() }).list(row) }

    private fun factor(): Double? = fuelFactor(
        loadFills(), query("SELECT id, fuel_ml, distance_km FROM ride WHERE open=0 AND fuel_ml IS NOT NULL") { RideFuel(it.getLong(0), it.getDouble(1) / 1000, it.getDouble(2)) },
    )

    private fun rideOf(r: Cursor, factor: Double) = Ride(
        id = r.lng("id")!!, startMs = r.lng("id")!!, endMs = r.lng("end_ms")!!, kind = RideKind.valueOf(r.str("kind")),
        distanceKm = r.dbl("distance_km")!!, movingMs = r.lng("moving_ms")!!, idleMs = r.lng("idle_ms")!!,
        avgSpeed = r.dbl("avg_speed")!!, maxSpeed = r.dbl("max_speed")!!, maxRpm = r.dbl("max_rpm")!!,
        fuelL = r.dbl("fuel_ml")?.let { it / 1000 * factor }, maxTemp = r.dbl("max_temp"), restingVolts = r.dbl("resting_volts"), minVolts = r.dbl("min_volts"),
        hardBrakes = r.lng("hard_brakes")!!.toInt(), best0to60Ms = r.lng("best_0_60_ms"), startOdo = r.dbl("start_odo"), endOdo = r.dbl("end_odo"),
        hasRoute = r.lng("has_route") == 1L, note = r.str("note"),
    )

    override suspend fun rides(fromMs: Long, toMs: Long, includeWarmups: Boolean) = io {
        val f = factor() ?: 1.0
        query("SELECT * FROM ride WHERE open=0 AND id>=? AND id<? ${if (includeWarmups) "" else "AND kind='RIDE'"} ORDER BY id DESC", fromMs, toMs) { rideOf(it, f) }
    }
    override suspend fun ride(id: Long) = io { val f = factor() ?: 1.0; query("SELECT * FROM ride WHERE open=0 AND id=?", id) { rideOf(it, f) }.firstOrNull() }

    override suspend fun samples(rideId: Long, max: Int) = io {
        val step = query("SELECT count(*) FROM sample WHERE ride_id=?", rideId) { it.getInt(0) }.first().let { (it + max - 1) / max }.coerceAtLeast(1)
        db.use { d ->
            d.rawQuery("SELECT * FROM sample WHERE ride_id=? ORDER BY t", arrayOf(rideId.toString())).use { r ->
                val (ti, la, lo) = listOf("t", "lat", "lon").map(r::getColumnIndexOrThrow)
                val cols = Metric.entries.map { it to r.getColumnIndexOrThrow(it.name) }
                buildList {
                    var lat: Double? = null; var lon: Double? = null
                    while (r.moveToNext()) {
                        // GPS sits on about one row in five: carry it to the row that is kept.
                        if (!r.isNull(la)) { lat = r.getDouble(la); lon = r.getDouble(lo) }
                        if ((r.position + 1) % step != 0 && !r.isLast) continue
                        if (size == max) removeAt(size - 1)
                        add(Sample(r.getLong(ti), cols.mapNotNull { (m, i) -> if (r.isNull(i)) null else m to r.getDouble(i) }.toMap(), lat, lon))
                        lat = null; lon = null
                    }
                }
            }
        }
    }

    override suspend fun totals(fromMs: Long, toMs: Long) = io {
        val f = factor() ?: 1.0
        query("SELECT count(*), total(distance_km), total(moving_ms), sum(fuel_ml), coalesce(max(max_speed),0) FROM ride WHERE open=0 AND kind='RIDE' AND id>=? AND id<?", fromMs, toMs) {
            Totals(it.getInt(0), it.getDouble(1), it.getDouble(2).toLong(), if (it.isNull(3)) null else it.getDouble(3) / 1000 * f, it.getDouble(4))
        }.first()
    }

    override suspend fun setNote(rideId: Long, note: String) = change { db.write { it.update("ride", ContentValues().apply { put("note", note) }, "id=?", arrayOf(rideId.toString())) } }
    override suspend fun deleteRide(rideId: Long) {
        check(live.value?.id != rideId) { "This ride is still being recorded" }
        change { db.write { it.delete("ride", "id=?", arrayOf(rideId.toString())) } }
    }

    override suspend fun odometer() = io { db.meta("odo")?.toDoubleOrNull() }
    override suspend fun parked() = io { db.meta("parked")?.let(::JSONObject)?.let { Parked(it.getDouble("lat"), it.getDouble("lon"), it.getLong("ms"), it.getDouble("acc").toFloat()) } }

    override suspend fun insights() = io {
        buildInsights(query("SELECT resting_volts, cruise_temp, fuel_ml, distance_km, warmup_ms FROM ride WHERE open=0 AND kind='RIDE' ORDER BY id") {
            val km = it.dbl("distance_km")!!
            val fuel = it.dbl("fuel_ml")?.takeIf { ml -> ml > 20 && km > 2 } // very short trips say nothing about fuel use
            RideVitals(it.dbl("resting_volts"), it.dbl("cruise_temp"), fuel?.let { ml -> km / (ml / 1000 * core.factor) }, it.lng("warmup_ms"))
        })
    }

    override suspend fun serviceItems() = io {
        query("SELECT * FROM service_item ORDER BY id") { ServiceItem(it.lng("id")!!, it.str("name"), it.lng("every_km")?.toInt(), it.lng("every_days")?.toInt(), it.dbl("last_km"), it.lng("last_ms")) }
    }
    override suspend fun saveServiceItem(item: ServiceItem) = change {
        require(item.name.isNotBlank()) { "Give it a name" }
        require((item.everyKm ?: 1) > 0 && (item.everyDays ?: 1) > 0) { "The interval must be more than zero" }
        val v = ContentValues().apply { put("name", item.name.trim()); put("every_km", item.everyKm); put("every_days", item.everyDays); put("last_km", item.lastKm); put("last_ms", item.lastMs) }
        db.write { if (item.id == 0L) it.insertOrThrow("service_item", null, v) else it.update("service_item", v, "id=?", arrayOf(item.id.toString())) }
    }
    override suspend fun deleteServiceItem(id: Long) = change { db.write { it.delete("service_item", "id=?", arrayOf(id.toString())) } }
    override suspend fun markServiced(itemId: Long, ms: Long, odo: Double?, cost: Double?, note: String) = change {
        db.write {
            it.execSQL("INSERT INTO service_record(item_id, item_name, ms, odo, cost, note) SELECT id, name, ?, ?, ?, ? FROM service_item WHERE id=?", arrayOf<Any?>(ms, odo, cost, note, itemId))
            // An older job entered late must not move the due date back.
            it.execSQL("UPDATE service_item SET last_ms=?, last_km=coalesce(?, last_km) WHERE id=? AND (last_ms IS NULL OR last_ms<=?)", arrayOf<Any?>(ms, odo, itemId, ms))
        }
    }
    override suspend fun serviceHistory() = io {
        query("SELECT * FROM service_record ORDER BY ms DESC") { ServiceRecord(it.lng("id")!!, it.lng("item_id")!!, it.str("item_name"), it.lng("ms")!!, it.dbl("odo"), it.dbl("cost"), it.str("note")) }
    }

    private fun loadFills() = query("SELECT * FROM fill ORDER BY ms DESC") { Fill(it.lng("id")!!, it.lng("ms")!!, it.dbl("odo")!!, it.dbl("litres")!!, it.dbl("cost"), it.lng("full") == 1L) }
    override suspend fun fills() = io { loadFills() }
    override suspend fun addFill(ms: Long, odo: Double, litres: Double, cost: Double?, full: Boolean) = change {
        require(litres > 0 && odo >= 0) { "Enter the litres and the odometer" }
        db.write { it.execSQL("INSERT INTO fill(ms, odo, litres, cost, full) VALUES(?,?,?,?,?)", arrayOf<Any?>(ms, odo, litres, cost, if (full) 1 else 0)) }
    }
    override suspend fun deleteFill(id: Long) = change { db.write { it.delete("fill", "id=?", arrayOf(id.toString())) } }
    override suspend fun fuelFactor() = io { factor() }

    override suspend fun faults() = io {
        query("SELECT * FROM fault ORDER BY ms DESC") { r ->
            val j = JSONObject(r.str("snapshot"))
            Fault(r.lng("id")!!, r.lng("ms")!!, r.lng("code")!!.toInt(), r.dbl("odo"), Metric.entries.filter { j.has(it.name) }.associateWith { j.getDouble(it.name) })
        }
    }

    override suspend fun bikeTrips() = io {
        // Fuel: 0.01 ml. Distance: 0.1 km. Both checked against a real ride.
        query("SELECT * FROM bike_trip ORDER BY ms DESC") { BikeTrip(it.lng("ms")!!, it.lng("fuel_raw")!! / 100.0, it.lng("km_raw")!! / 10.0) }
    }
    override suspend fun poweredSeconds() = io {
        query("SELECT data FROM bike_record WHERE id=? ORDER BY ms DESC LIMIT 1", 0xF1A1) { it.getBlob(0) }.firstOrNull()?.fold(0L) { v, b -> (v shl 8) or (b.toLong() and 0xFF) }
    }
    override suspend fun unknownChanges() = io {
        val newest = query("SELECT max(ms) FROM bike_record") { it.getLong(0) }.first()
        query("SELECT DISTINCT id FROM bike_record WHERE ms>? ORDER BY id", newest - 60_000) { it.getInt(0) }.filter { it !in KNOWN_RECORDS }.flatMap { id ->
            val (new, old) = query("SELECT data FROM bike_record WHERE id=? ORDER BY ms DESC LIMIT 2", id) { it.getBlob(0) }.takeIf { it.size == 2 } ?: return@flatMap emptyList()
            counterChanges(id, old, new)
        }
    }

    private fun exportFile(name: String): File {
        val dir = File(c.cacheDir, "export").apply { mkdirs() }
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000 }?.forEach { it.delete() }
        return File(dir, name)
    }
    private fun share(f: File): Uri = FileProvider.getUriForFile(c, "dev.fz.cockpit.files", f)
    private fun stamp(ms: Long) = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

    override suspend fun exportCsv(rideId: Long) = io {
        val out = exportFile("ride-${stamp(rideId)}.csv")
        val used = query("SELECT ${Metric.entries.joinToString { "count(\"${it.name}\")" }} FROM sample WHERE ride_id=?", rideId) { r -> Metric.entries.filterIndexed { i, _ -> r.getInt(i) > 0 } }.first()
        out.bufferedWriter().use { w ->
            w.write((listOf("Time", "Seconds", "Latitude", "Longitude") + used.map { if (it.unit.isEmpty()) it.label else "${it.label} (${it.unit})" }).joinToString(",") { "\"$it\"" } + "\n")
            db.use { d ->
                d.rawQuery("SELECT t, lat, lon ${used.joinToString("") { ", \"${it.name}\"" }} FROM sample WHERE ride_id=? ORDER BY t", arrayOf(rideId.toString())).use { r ->
                    while (r.moveToNext()) {
                        val t = r.getLong(0)
                        w.write("${Instant.ofEpochMilli(t)},${(t - rideId) / 1000.0}")
                        for (i in 1 until r.columnCount) w.write(if (r.isNull(i)) "," else ",${(if (i < 3) 1e7 else 1e3).let { k -> Math.round(r.getDouble(i) * k) / k }}")
                        w.write("\n")
                    }
                }
            }
        }
        share(out)
    }

    override suspend fun exportGpx(rideId: Long) = io {
        val points = query("SELECT t, lat, lon FROM sample WHERE ride_id=? AND lat IS NOT NULL ORDER BY t", rideId) { Triple(it.getLong(0), it.getDouble(1), it.getDouble(2)) }
        check(points.isNotEmpty()) { "This ride has no GPS route" }
        val out = exportFile("ride-${stamp(rideId)}.gpx")
        out.bufferedWriter().use { w ->
            w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"Moto Cockpit\" xmlns=\"http://www.topografix.com/GPX/1/1\"><trk><name>Ride ${stamp(rideId)}</name><trkseg>\n")
            points.forEach { (t, lat, lon) -> w.write("<trkpt lat=\"$lat\" lon=\"$lon\"><time>${Instant.ofEpochMilli(t)}</time></trkpt>\n") }
            w.write("</trkseg></trk></gpx>\n")
        }
        share(out)
    }

    // Backup and import always mean the real data, even while the demo is on.
    override suspend fun backup() = io {
        val copy = File(c.cacheDir, "backup.tmp")
        val out = exportFile("moto-cockpit-${stamp(System.currentTimeMillis())}.zip")
        try {
            realDb.copyTo(copy)
            ZipOutputStream(out.outputStream().buffered()).use { z ->
                bikeTag()?.let { z.putNextEntry(ZipEntry(BIKE)); z.write(it.toByteArray()) }
                z.putNextEntry(ZipEntry(ENTRY)); copy.inputStream().use { it.copyTo(z) }
            }
        } finally { copy.delete() }
        share(out)
    }

    /** Enough to tell two bikes apart, without putting the bike's ID in a file people share. */
    private fun bikeTag() = Prefs.pairing()?.let { p -> MessageDigest.getInstance("SHA-256").digest("bike ${p.ccuId}".toByteArray()).take(4).joinToString("") { "%02x".format(it) } }

    override suspend fun importBackup(from: Uri, anyBike: Boolean) = io {
        val tmp = c.getDatabasePath("import.tmp").apply { parentFile?.mkdirs() }
        try {
            var tag: String? = null
            ZipInputStream((c.contentResolver.openInputStream(from) ?: error("Could not open the file")).buffered()).use { z ->
                require(generateSequence { z.nextEntry }.any { if (it.name == BIKE) tag = String(z.readNBytes(64)); it.name == ENTRY }) { "This is not a cockpit backup" }
                tmp.outputStream().use { z.copyTo(it) }
            }
            Db.validate(tmp, realDb.use { Db.schema(it) })
            val mine = bikeTag()
            val same = if (tag == null || mine == null) null else tag == mine
            val empty = realDb.use { d -> d.rawQuery("SELECT 1 FROM ride UNION ALL SELECT 1 FROM service_record UNION ALL SELECT 1 FROM fill", null).use { !it.moveToFirst() } }
            if (!anyBike && (same == false || same == null && !empty)) throw OtherBike(certain = same == false)
            val added = kotlinx.coroutines.runBlocking { real.betweenRides { realDb.addFrom(tmp, sameBike = same != false) } }
            if (!Prefs.demo) real.factor = factor() ?: 1.0
            added
        } finally { Db.dropWal(tmp); tmp.delete() }
    }
}
