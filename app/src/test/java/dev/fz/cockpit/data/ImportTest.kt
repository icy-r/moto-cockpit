package dev.fz.cockpit.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import dev.fz.cockpit.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ImportTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val bikeA = Pairing("AA:BB:CC:DD:EE:01", "0123456789ABCD", "abc123", "0".repeat(32))
    private val bikeB = Pairing("AA:BB:CC:DD:EE:02", "0123456789ABCE", "abc123", "0".repeat(32))

    /** Two of these are two phones: each has its own database. */
    private inner class Phone(val name: String) {
        private val c = object : ContextWrapper(app) {
            override fun getDatabasePath(n: String) = File(app.filesDir, "$name/$n").apply { parentFile!!.mkdirs() }
            override fun getApplicationContext(): Context = this
        }
        val store = SqlRideStore(c)
        val db get() = store.realDb
        fun ride(id: Long, note: String = "", open: Int = 0) = db.write {
            it.execSQL("INSERT INTO ride(id, end_ms, open, note, distance_km, fuel_ml) VALUES(?,?,?,?,2.9,57.5)", arrayOf<Any?>(id, id + 100, open, note))
            for (t in 0..2) it.execSQL("INSERT INTO sample(ride_id, t, lat, \"SPEED\") VALUES(?,?,?,?)", arrayOf<Any?>(id, id + t, if (t == 0) 6.5 else null, 40.25 + t))
        }
        fun sql(s: String) = db.write { it.execSQL(s) }
        fun ask(s: String) = db.use { d -> d.rawQuery(s, null).list { r -> (0 until r.columnCount).joinToString("|") { i -> r.getString(i) ?: "-" } } }
        fun dump() = listOf("ride", "sample", "service_item", "service_record", "fill", "fault", "bike_trip", "meta").associateWith { ask("SELECT * FROM $it") } + ("bike_record" to ask("SELECT id, ms, hex(data) FROM bike_record"))
        /** The backup as a plain file, optionally the way version 1.3.2 wrote it. */
        fun backup(tagged: Boolean = true): Uri = runBlocking {
            val out = File(app.filesDir, "$name-${System.nanoTime()}.zip")
            val export = File(app.cacheDir, "export").apply { deleteRecursively() }
            runCatching { store.backup() } // FileProvider remembers the folder of the test before; only the file matters here
            val made = export.listFiles()!!.single()
            ZipInputStream(made.inputStream()).use { z -> ZipOutputStream(out.outputStream()).use { o ->
                generateSequence { z.nextEntry }.forEach { if (tagged || it.name != "bike.txt") { o.putNextEntry(ZipEntry(it.name)); z.copyTo(o) } }
            } }
            Uri.fromFile(out)
        }
        fun import(u: Uri, any: Boolean = false) = runBlocking { store.importBackup(u, any) }
    }

    @Before fun setUp() { Prefs.init(app); Prefs.savePairing(bikeA) }

    @Test fun addsWhatIsMissingAndKeepsTheRest() {
        val a = Phone("a"); val b = Phone("b")
        a.ride(1000, "from a"); a.ride(2000, "both")
        b.ride(2000); b.ride(3000, "only b")
        a.sql("INSERT INTO fill(ms, odo, litres, full) VALUES(10, 100, 5, 1)"); b.sql("INSERT INTO fill(ms, odo, litres, full) VALUES(20, 200, 6, 1)")
        a.sql("INSERT INTO fault(ms, code, snapshot) VALUES(5, 7, '{}')")
        a.sql("INSERT INTO meta VALUES('odo', '2300.0')"); b.sql("INSERT INTO meta VALUES('odo', '2262.0')")
        val before = b.dump()

        assertEquals(Added(1, 2, 0), b.import(a.backup()))

        assertEquals(listOf("1000|from a", "2000|both", "3000|only b"), b.ask("SELECT id, note FROM ride ORDER BY id"))
        assertEquals(listOf("1000|6.5|40.25", "1001|-|41.25", "1002|-|42.25"), b.ask("SELECT t, lat, SPEED FROM sample WHERE ride_id=1000 ORDER BY t"))
        assertEquals(listOf("10", "20"), b.ask("SELECT ms FROM fill ORDER BY ms"))
        assertEquals(listOf("2300.0"), b.ask("SELECT v FROM meta WHERE k='odo'"))
        assertTrue(b.dump()["sample"]!!.containsAll(before["sample"]!!))
        assertEquals(3, runBlocking { b.store.rides(0, Long.MAX_VALUE, true) }.size)
    }

    @Test fun importingTwiceAndBackAgainAddsNothing() {
        val a = Phone("a"); val b = Phone("b")
        a.ride(1000); b.ride(3000)
        a.sql("INSERT INTO service_item(name) VALUES('Clutch cable')")
        a.sql("INSERT INTO service_record(item_id, item_name, ms, note) VALUES(1, 'Engine oil', 50, '')")
        a.sql("INSERT INTO bike_record VALUES(1, 100, x'01')")
        val file = a.backup()
        b.import(file)
        val once = b.dump()
        assertEquals(Added(0, 0, 0), b.import(file))
        assertEquals(once, b.dump())
        assertEquals(Added(1, 0, 0), a.import(b.backup()))
        assertEquals(Added(0, 0, 0), b.import(a.backup()))
        assertEquals(once, b.dump())
    }

    @Test fun serviceJobsAreMatchedByName() {
        val a = Phone("a"); val b = Phone("b")
        a.sql("INSERT INTO service_item(id, name) VALUES(10, 'Clutch cable')"); b.sql("INSERT INTO service_item(id, name) VALUES(10, 'Battery')")
        a.sql("INSERT INTO service_record(item_id, item_name, ms, note) VALUES(10, 'Clutch cable', 50, 'new')")
        a.sql("UPDATE service_item SET every_km=500, last_ms=90, last_km=20 WHERE name='Engine oil'")
        b.sql("UPDATE service_item SET every_km=900, last_ms=40, last_km=10 WHERE name='Engine oil'")
        a.sql("UPDATE service_item SET last_ms=5, last_km=1 WHERE name='Tyres'"); b.sql("UPDATE service_item SET last_ms=6, last_km=2 WHERE name='Tyres'")
        b.import(a.backup())
        assertEquals(listOf("Battery", "Clutch cable"), b.ask("SELECT name FROM service_item WHERE id>=10 ORDER BY id"))
        assertEquals(listOf("Clutch cable"), b.ask("SELECT i.name FROM service_record r JOIN service_item i ON i.id=r.item_id"))
        assertEquals(listOf("900|90|20"), b.ask("SELECT every_km, last_ms, last_km FROM service_item WHERE name='Engine oil'"))
        assertEquals(listOf("6|2"), b.ask("SELECT last_ms, last_km FROM service_item WHERE name='Tyres'"))
    }

    @Test fun theBikesRepeatedValuesAreKeptOnce() {
        val a = Phone("a"); val b = Phone("b")
        b.sql("INSERT INTO bike_trip VALUES(100, 57, 30)"); b.sql("INSERT INTO bike_trip VALUES(300, 58, 30)")
        a.sql("INSERT INTO bike_trip VALUES(110, 57, 30)"); a.sql("INSERT INTO bike_trip VALUES(200, 99, 40)"); a.sql("INSERT INTO bike_trip VALUES(290, 58, 30)")
        assertEquals(1, b.import(a.backup()).other)
        assertEquals(listOf("100|57", "200|99", "300|58"), b.ask("SELECT ms, fuel_raw FROM bike_trip ORDER BY ms"))
    }

    @Test fun asksWhenTheBikeIsAnotherOneOrUnknown() {
        val a = Phone("a"); val b = Phone("b"); val fresh = Phone("fresh")
        a.ride(1000); a.sql("INSERT INTO meta VALUES('odo', '9000.0')"); b.ride(3000); b.sql("INSERT INTO meta VALUES('odo', '2262.0')")
        val tagged = a.backup(); val old = a.backup(tagged = false)
        val before = b.dump()
        assertFalse(assertThrows(OtherBike::class.java) { b.import(old) }.certain)
        Prefs.savePairing(bikeB)
        assertTrue(assertThrows(OtherBike::class.java) { b.import(tagged) }.certain)
        assertEquals(before, b.dump())
        assertEquals(1, b.import(tagged, any = true).rides)
        assertEquals(listOf("2262.0"), b.ask("SELECT v FROM meta WHERE k='odo'"))
        assertEquals("an empty phone has nothing to mix", 1, fresh.import(old).rides)
    }

    @Test fun leavesOutAnUnfinishedRideAndRefusesOtherFiles() {
        val a = Phone("a"); val b = Phone("b")
        b.ride(3000)
        a.ride(1000); a.ride(2000, open = 1)
        val file = a.backup()
        assertEquals(Added(1, 0, 1), b.import(file))
        val before = b.dump()
        val junk = File(app.filesDir, "junk.zip").apply { ZipOutputStream(outputStream()).use { it.putNextEntry(ZipEntry("cockpit.db")); it.write(ByteArray(5000)) } }
        assertThrows(IllegalArgumentException::class.java) { b.import(Uri.fromFile(junk)) }
        assertEquals(before, b.dump())
    }

    @Test fun aFailureHalfWayChangesNothing() {
        val a = Phone("a"); val b = Phone("b")
        a.ride(1000); b.ride(3000)
        a.sql("INSERT INTO fault(ms, code, snapshot) VALUES(5, 7, '{}')"); a.sql("INSERT INTO meta VALUES('parked', 'not json')"); b.sql("INSERT INTO meta VALUES('parked', '{\"ms\":1}')")
        val before = b.dump(); val file = File(app.filesDir, "copy.db").also(a.db::copyTo)
        assertThrows(org.json.JSONException::class.java) { b.db.addFrom(file, sameBike = true) } // past the checks, on purpose
        assertEquals(before, b.dump())
    }

    @Test fun refusesValuesTheAppCouldNotShow() {
        val b = Phone("b"); b.ride(3000)
        val before = b.dump()
        listOf(
            "UPDATE ride SET kind='FLIGHT'",
            "UPDATE ride SET note=x'00'",
            "UPDATE ride SET distance_km=x'00'",
            "INSERT INTO fill(ms, odo, litres, full) VALUES(1, x'00', 5, 1)",
            "INSERT INTO fault(ms, code, snapshot) VALUES(5, 7, 'x')",
            "INSERT INTO fault(ms, code, snapshot) VALUES(5, 7, '{\"RPM\":\"x\"}')",
            "INSERT INTO meta VALUES('parked', '{\"ms\":1}')",
        ).forEachIndexed { i, bad ->
            val a = Phone("a$i"); a.ride(1000); a.sql(bad)
            val file = a.backup()
            assertThrows(bad, IllegalArgumentException::class.java) { b.import(file) }
        }
        assertEquals(before, b.dump())
        val good = Phone("good"); good.ride(1000)
        good.sql("INSERT INTO fault(ms, code, snapshot) VALUES(5, 7, '{\"RPM\":3000}')"); good.sql("INSERT INTO meta VALUES('parked', '{\"lat\":6.5,\"lon\":79.9,\"ms\":1,\"acc\":4}')")
        assertEquals(Added(1, 1, 0), b.import(good.backup()))
    }

    /** The service stops its timer on [RecorderCore.idle], so it must never be true while a ride still has to be closed. */
    @Test fun idleOnlyWhenNoRideIsOpen() = runBlocking {
        val core = RecorderCore(Phone("a").db)
        suspend fun idleAfterTick(ms: Long, up: Boolean): Boolean { core.tick(ms, up); core.exclusive { }; return core.idle }
        assertTrue(idleAfterTick(1_000, false))
        assertFalse(idleAfterTick(2_000, true))
        for (i in 0..20) core.telemetry(Telemetry(3_000L + i * 500, mapOf(Metric.RPM to 3000.0, Metric.SPEED to 30.0, Metric.ODO to 2262.0)))
        assertFalse("bike gone, ride still open", idleAfterTick(14_000, false))
        assertTrue("ride closed", idleAfterTick(14_000 + STALL_MS, false))
    }
}
