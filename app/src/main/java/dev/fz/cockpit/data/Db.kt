package dev.fz.cockpit.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.fz.cockpit.core.Added
import dev.fz.cockpit.core.Metric
import dev.fz.cockpit.core.RideKind
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

private const val SCHEMA = 2
/** Added in version 2. Raw values as sent, so a wrong unit can be put right later without losing history. */
private val BIKE_TABLES = listOf(
    "CREATE TABLE bike_trip(ms INTEGER PRIMARY KEY, fuel_raw INTEGER NOT NULL, km_raw INTEGER NOT NULL)",
    "CREATE TABLE bike_record(id INTEGER NOT NULL, ms INTEGER NOT NULL, data BLOB NOT NULL, PRIMARY KEY(id, ms)) WITHOUT ROWID",
)
private val SERVICE = listOf(
    "Engine oil", "Chain clean & lube", "Chain slack", "Brake pads", "Brake fluid", "Tyres", "Air filter", "Spark plug", "General service",
)

/** One database file. Everyone goes through [use], so [copyTo] gets a complete file. */
internal class Db(private val c: Context, private val name: String) {
    private val lock = ReentrantReadWriteLock()
    private val helper = object : SQLiteOpenHelper(c, name, null, SCHEMA) {
        init { setWriteAheadLoggingEnabled(true) }
        override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE ride(id INTEGER PRIMARY KEY, end_ms INTEGER NOT NULL, open INTEGER NOT NULL, kind TEXT NOT NULL DEFAULT 'RIDE',
                distance_km REAL NOT NULL DEFAULT 0, moving_ms INTEGER NOT NULL DEFAULT 0, idle_ms INTEGER NOT NULL DEFAULT 0,
                avg_speed REAL NOT NULL DEFAULT 0, max_speed REAL NOT NULL DEFAULT 0, max_rpm REAL NOT NULL DEFAULT 0, fuel_ml REAL,
                max_temp REAL, resting_volts REAL, min_volts REAL, hard_brakes INTEGER NOT NULL DEFAULT 0, best_0_60_ms INTEGER,
                start_odo REAL, end_odo REAL, has_route INTEGER NOT NULL DEFAULT 0, cruise_temp REAL, warmup_ms INTEGER, note TEXT NOT NULL DEFAULT '')""",
            )
            db.execSQL("CREATE TABLE sample(ride_id INTEGER NOT NULL REFERENCES ride(id) ON DELETE CASCADE, t INTEGER NOT NULL, lat REAL, lon REAL, PRIMARY KEY(ride_id, t)) WITHOUT ROWID")
            db.execSQL("CREATE TABLE service_item(id INTEGER PRIMARY KEY, name TEXT NOT NULL, every_km INTEGER, every_days INTEGER, last_km REAL, last_ms INTEGER)")
            // No foreign key: deleting an item must not erase what was done and paid.
            db.execSQL("CREATE TABLE service_record(id INTEGER PRIMARY KEY, item_id INTEGER NOT NULL, item_name TEXT NOT NULL, ms INTEGER NOT NULL, odo REAL, cost REAL, note TEXT NOT NULL)")
            db.execSQL("CREATE TABLE fill(id INTEGER PRIMARY KEY, ms INTEGER NOT NULL, odo REAL NOT NULL, litres REAL NOT NULL, cost REAL, full INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE fault(id INTEGER PRIMARY KEY, ms INTEGER NOT NULL, code INTEGER NOT NULL, odo REAL, snapshot TEXT NOT NULL)")
            db.execSQL("CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
            BIKE_TABLES.forEach(db::execSQL)
            SERVICE.forEach { db.insertOrThrow("service_item", null, ContentValues().apply { put("name", it) }) }
        }

        override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) { if (from < 2) BIKE_TABLES.forEach(db::execSQL) }

        override fun onOpen(db: SQLiteDatabase) {
            val have = db.rawQuery("PRAGMA table_info(sample)", null).list { it.getString(1) }
            Metric.entries.filter { it.name !in have }.forEach { db.execSQL("ALTER TABLE sample ADD COLUMN \"${it.name}\" REAL") }
        }
    }

    fun <T> use(block: (SQLiteDatabase) -> T): T = lock.read { block(helper.writableDatabase) }

    fun <T> write(block: (SQLiteDatabase) -> T): T = use { db ->
        db.beginTransactionNonExclusive()
        try { block(db).also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }

    fun meta(k: String): String? = use { db -> db.rawQuery("SELECT v FROM meta WHERE k=?", arrayOf(k)).list { it.getString(0) }.firstOrNull() }

    fun copyTo(out: File) = lock.write {
        helper.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { if (!it.moveToFirst() || it.getInt(0) != 0) throw IOException("The database is busy, try again") }
        c.getDatabasePath(name).copyTo(out, overwrite = true)
    }

    /**
     * Adds what [from], a validated backup, has and this database lacks. Nothing here is removed; all of it lands or none of it.
     * Rides are matched by their start time. [sameBike] false keeps the other bike's odometer out.
     */
    fun addFrom(from: File, sameBike: Boolean): Added = SQLiteDatabase.openDatabase(from.path, null, SQLiteDatabase.OPEN_READWRITE).use { src ->
        write { db ->
            fun has(sql: String, vararg args: Any?) = db.rawQuery(sql, Array(args.size) { args[it].toString() }).use { it.moveToFirst() }
            fun each(sql: String, vararg args: String, row: (Cursor) -> Unit) = src.rawQuery(sql, args).use { while (it.moveToNext()) row(it) }
            var rides = 0; var other = 0

            // A ride still being recorded when the backup was made is left out: a later backup has all of it.
            val unfinished = src.rawQuery("SELECT count(*) FROM ride WHERE open=1", null).list { it.getInt(0) }.first()
            each("SELECT * FROM ride WHERE open=0") { r ->
                val id = r.lng("id")!!
                if (has("SELECT 1 FROM ride WHERE id=?", id)) {
                    db.execSQL("UPDATE ride SET note=? WHERE id=? AND note=''", arrayOf<Any?>(r.str("note"), id))
                    return@each
                }
                db.insertOrThrow("ride", null, r.row())
                each("SELECT * FROM sample WHERE ride_id=?", id.toString()) { db.insertOrThrow("sample", null, it.row()) }
                rides++
            }

            // Ids are counted separately on each phone, so jobs are matched by name.
            val items = HashMap<Long, Long>()
            each("SELECT * FROM service_item ORDER BY id") { r ->
                val here = db.rawQuery("SELECT id FROM service_item WHERE name=? COLLATE NOCASE", arrayOf(r.str("name"))).list { it.getLong(0) }.firstOrNull()
                items[r.lng("id")!!] = here ?: db.insertOrThrow("service_item", null, r.row("id")).also { other++ }
                if (here != null) {
                    db.execSQL("UPDATE service_item SET every_km=coalesce(every_km, ?), every_days=coalesce(every_days, ?) WHERE id=?", arrayOf<Any?>(r.lng("every_km"), r.lng("every_days"), here))
                    r.lng("last_ms")?.let { db.execSQL("UPDATE service_item SET last_ms=?, last_km=coalesce(?, last_km) WHERE id=? AND (last_ms IS NULL OR last_ms<?)", arrayOf<Any?>(it, r.dbl("last_km"), here, it)) }
                }
            }
            each("SELECT * FROM service_record ORDER BY id") { r ->
                if (has("SELECT 1 FROM service_record WHERE ms=? AND item_name=?", r.lng("ms"), r.str("item_name"))) return@each
                // 0 is never a job's id: the job was deleted, its history was not.
                db.insertOrThrow("service_record", null, r.row("id", "item_id").apply { put("item_id", items[r.lng("item_id")!!] ?: 0L) }); other++
            }
            each("SELECT * FROM fill ORDER BY id") { r -> if (!has("SELECT 1 FROM fill WHERE ms=?", r.lng("ms"))) { db.insertOrThrow("fill", null, r.row("id")); other++ } }
            each("SELECT * FROM fault ORDER BY id") { r -> if (!has("SELECT 1 FROM fault WHERE ms=? AND code=?", r.lng("ms"), r.lng("code"))) { db.insertOrThrow("fault", null, r.row("id")); other++ } }

            // The bike repeats these to every phone, so a value equal to the one before or after it is not news.
            if (src.version >= 2) {
                each("SELECT * FROM bike_trip ORDER BY ms") { r ->
                    val ms = r.lng("ms")!!
                    val near = listOf("ms<=$ms ORDER BY ms DESC", "ms>=$ms ORDER BY ms").flatMap { w -> db.rawQuery("SELECT ms, fuel_raw, km_raw FROM bike_trip WHERE $w LIMIT 1", null).list { Triple(it.getLong(0), it.getLong(1), it.getLong(2)) } }
                    if (near.none { it.first == ms || it.second == r.lng("fuel_raw") && it.third == r.lng("km_raw") }) { db.insertOrThrow("bike_trip", null, r.row()); other++ }
                }
                each("SELECT * FROM bike_record ORDER BY id, ms") { r ->
                    val ms = r.lng("ms")!!; val data = r.getBlob(r.getColumnIndexOrThrow("data"))
                    val near = listOf("ms<=$ms ORDER BY ms DESC", "ms>=$ms ORDER BY ms").flatMap { w -> db.rawQuery("SELECT ms, data FROM bike_record WHERE id=${r.lng("id")} AND $w LIMIT 1", null).list { it.getLong(0) to it.getBlob(1) } }
                    if (near.none { it.first == ms || it.second.contentEquals(data) }) db.insertOrThrow("bike_record", null, r.row()) // not counted: the rider never sees these as entries
                }
            }

            fun metas(k: String) = listOf(db, src).map { d -> d.rawQuery("SELECT v FROM meta WHERE k=?", arrayOf(k)).list { it.getString(0) }.firstOrNull() }
            val (odo, theirs) = metas("odo").map { it?.toDoubleOrNull() }
            if (theirs != null && (odo == null || sameBike && theirs > odo)) db.setMeta("odo", theirs.toString())
            val (parked, there) = metas("parked")
            if (there != null && (parked == null || sameBike && JSONObject(there).getLong("ms") > JSONObject(parked).getLong("ms"))) db.setMeta("parked", there)
            Added(rides, other, unfinished)
        }
    }

    companion object {
        private val SAMPLE_KEYS = setOf("ride_id", "t", "lat", "lon")

        fun schema(db: SQLiteDatabase): Set<String> = db.rawQuery("SELECT type, name, sql FROM sqlite_master WHERE NOT (type = 'table' AND name = 'android_metadata')", null)
            .list { if (it.getString(1) == "sample") "sample is a ${it.getString(0)}" else "${it.getString(0)} ${it.getString(1)} ${it.getString(2)}" }.toSet()

        fun dropWal(f: File) { File(f.path + "-wal").delete(); File(f.path + "-shm").delete() }

        /** Throws unless [f] is an intact database made by this app, no newer than this version. */
        fun validate(f: File, expected: Set<String>) {
            val head = ByteArray(16)
            f.inputStream().use { it.read(head) }
            require(String(head, Charsets.US_ASCII) == "SQLite format 3\u0000") { "This is not a cockpit backup" }
            try {
                // The default handler would delete the file on corruption; here it just means "not valid".
                SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READWRITE) { }.use { db ->
                    require(db.version in 1..SCHEMA) { "This backup was made by a newer version of the app" }
                    require(db.rawQuery("PRAGMA integrity_check", null).list { it.getString(0) } == listOf("ok")) { "This backup is damaged" }
                    // Same objects, same definitions, nothing extra such as triggers. Only sample differs: it gains metric columns over time.
                    // A version 1 backup lacks the bike tables; [addFrom] skips them.
                    val wanted = if (db.version < 2) expected.filterNot { it.startsWith("table bike_") }.toSet() else expected
                    require(schema(db) == wanted) { "This is not a cockpit backup" }
                    val columns = db.rawQuery("PRAGMA table_info(sample)", null).list { it.getString(1) }
                    require(columns.containsAll(SAMPLE_KEYS) && (columns - SAMPLE_KEYS).all { n -> Metric.entries.any { it.name == n } }) { "This is not a cockpit backup" }
                    // Values the app parses when it shows them: one bad row would crash it at every start, with no way back.
                    require(runCatching {
                        db.rawQuery("SELECT DISTINCT kind FROM ride", null).list { RideKind.valueOf(it.getString(0)) }
                        db.rawQuery("SELECT snapshot FROM fault", null).list { r -> JSONObject(r.getString(0)).let { o -> o.keys().forEach { o.getDouble(it) } } }
                        db.rawQuery("SELECT v FROM meta WHERE k='parked'", null).list { r -> JSONObject(r.getString(0)).let { o -> o.getLong("ms"); listOf("lat", "lon", "acc").forEach { o.getDouble(it) } } }
                    }.isSuccess) { "This backup is damaged" }
                }
            } finally { dropWal(f) }
        }
    }
}

internal fun SQLiteDatabase.setMeta(k: String, v: String) = execSQL("INSERT OR REPLACE INTO meta VALUES(?,?)", arrayOf(k, v))
internal inline fun <T> Cursor.list(row: (Cursor) -> T): List<T> = use { buildList { while (moveToNext()) add(row(this@list)) } }
internal fun Cursor.dbl(name: String): Double? = getColumnIndexOrThrow(name).let { if (isNull(it)) null else getDouble(it) }
internal fun Cursor.lng(name: String): Long? = getColumnIndexOrThrow(name).let { if (isNull(it)) null else getLong(it) }
internal fun Cursor.str(name: String): String = getString(getColumnIndexOrThrow(name))
/** The current row as it stands, for copying between databases. */
private fun Cursor.row(vararg without: String) = ContentValues(columnCount).also { v ->
    for (i in 0 until columnCount) {
        val name = getColumnName(i)
        if (name in without) continue
        val k = "\"$name\""
        when (getType(i)) {
            Cursor.FIELD_TYPE_NULL -> v.putNull(k)
            Cursor.FIELD_TYPE_INTEGER -> v.put(k, getLong(i))
            Cursor.FIELD_TYPE_FLOAT -> v.put(k, getDouble(i))
            // SQLite stores anything anywhere, and reading a blob as text throws: let one in and the app could not open.
            Cursor.FIELD_TYPE_BLOB -> { require(name == "data") { "This backup is damaged" }; v.put(k, getBlob(i)) }
            else -> v.put(k, getString(i))
        }
    }
}
