package dev.fz.cockpit.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.fz.cockpit.core.Metric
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

/** One database file. Everyone goes through [use], so [replaceWith] can swap the file safely. */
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

    /** [new] must sit in the databases folder and be validated already. The old file is kept as NAME.before-restore. */
    fun replaceWith(new: File) = lock.write {
        val live = c.getDatabasePath(name)
        val old = File(live.path + ".before-restore")
        helper.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { if (!it.moveToFirst() || it.getInt(0) != 0) throw IOException("The database is busy, try again") }
        helper.close()
        old.delete()
        if (!live.renameTo(old)) throw IOException("Could not set the current data aside")
        try {
            dropWal(live)
            if (!new.renameTo(live)) throw IOException("Could not put the backup in place")
            helper.writableDatabase
        } catch (e: Exception) {
            helper.close(); dropWal(live); live.delete(); old.renameTo(live)
            throw e
        }
        Unit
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
                    // A version 1 backup lacks the bike tables; opening it after the swap adds them.
                    val wanted = if (db.version < 2) expected.filterNot { it.startsWith("table bike_") }.toSet() else expected
                    require(schema(db) == wanted) { "This is not a cockpit backup" }
                    val columns = db.rawQuery("PRAGMA table_info(sample)", null).list { it.getString(1) }
                    require(columns.containsAll(SAMPLE_KEYS) && (columns - SAMPLE_KEYS).all { n -> Metric.entries.any { it.name == n } }) { "This is not a cockpit backup" }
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
