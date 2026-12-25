package dev.fz.cockpit.link

import dev.fz.cockpit.core.BikeInfo
import dev.fz.cockpit.core.Button
import dev.fz.cockpit.core.Frame
import dev.fz.cockpit.core.Lifetime
import dev.fz.cockpit.core.Metric
import dev.fz.cockpit.core.Telemetry

const val AUTH = 0xAA
const val AUTH_REPLY = 0x5A
private val INCOMING = setOf(0x59, AUTH_REPLY, 0x6A, 0x6B, 0x6C)
private const val MAX_FRAME = 1024
private const val MAX_LOCALS = 0x18

/** Notifications may split or merge frames. Feed bytes in arrival order; complete, checksum-valid frames come out. */
class Reassembler(private val onDropped: (ByteArray) -> Unit = {}) {
    private var buf = ByteArray(0)
    var bad = 0L
        private set

    fun append(bytes: ByteArray): List<Frame> {
        buf += bytes
        val out = mutableListOf<Frame>()
        var pos = 0
        var garbageFrom = -1
        fun endGarbage() {
            if (garbageFrom >= 0) { bad++; onDropped(buf.copyOfRange(garbageFrom, pos)); garbageFrom = -1 }
        }
        while (pos < buf.size) {
            val end = if (u(pos) in INCOMING) frameEnd(pos) else -1
            if (end == 0) break // could still become a frame: wait for more bytes
            if (end < 0) { if (garbageFrom < 0) garbageFrom = pos; pos++; continue }
            endGarbage()
            out += parse(pos, end)
            pos = end
        }
        endGarbage()
        buf = buf.copyOfRange(pos, buf.size)
        return out
    }

    private fun u(i: Int) = buf[i].toInt() and 0xFF

    /** Index after the frame, 0 when incomplete, -1 when this cannot be a frame. */
    private fun frameEnd(start: Int): Int {
        if (start + 1 >= buf.size) return 0
        val count = u(start + 1)
        if (count !in 1..MAX_LOCALS) return -1
        var p = start + 2
        repeat(count) {
            if (p + 2 >= buf.size) return 0
            p += 3 + u(p + 2)
            if (p - start > MAX_FRAME) return -1
        }
        if (p + 2 > buf.size) return 0
        var sum = 0
        for (i in start until p + 2) sum += u(i)
        return if (sum and 0xFF == 0) p + 2 else -1
    }

    private fun parse(start: Int, end: Int): Frame {
        val locals = LinkedHashMap<Int, ByteArray>()
        var p = start + 2
        repeat(u(start + 1)) {
            val len = u(p + 2)
            locals[(u(p) shl 8) or u(p + 1)] = buf.copyOfRange(p + 3, p + 3 + len)
            p += 3 + len
        }
        return Frame(u(start), locals, u(end - 2))
    }
}

private fun Frame.u(id: Int, offset: Int): Int? = locals[id]?.getOrNull(offset)?.let { it.toInt() and 0xFF }
private fun Frame.number(id: Int, len: Int): Long? =
    locals[id]?.takeIf { it.size >= len }?.take(len)?.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }

/**
 * Values in 0x6B and 0x6C. Offsets and formulas follow what the stock app shows.
 * INJECTED here is the bike's momentary rate in ml/s; [Merger] turns it into the running total.
 */
fun decode(f: Frame): Map<Metric, Double> = when (f.start) {
    0x6B -> decodeRecord(f)
    0x6C -> decodeCan(f)
    else -> emptyMap()
}

private fun decodeRecord(f: Frame): Map<Metric, Double> = buildMap {
    fun put(m: Metric, offset: Int, skipZero: Boolean = false, scale: (Int) -> Double) {
        val raw = f.u(0x0001, offset) ?: return
        if (!skipZero || raw != 0) put(m, scale(raw))
    }
    val hi = f.u(0x0001, 0)
    val lo = f.u(0x0001, 1)
    if (hi != null && lo != null) put(Metric.RPM, (hi * 256 + lo).toDouble())
    put(Metric.SPEED, 2) { it.toDouble() }
    put(Metric.INJECTION_TIME, 3) { it * 0.5 }
    // skipZero: raw 0 would mean -30 degrees, 0 V, a vacuum and so on, so it is padding, not a reading.
    put(Metric.IGNITION, 4, skipZero = true) { it - 30.0 }
    put(Metric.ISC, 5) { it * 0.5 }
    // Seen at power-up: 0 and 1 (0.07 V). The electronics could not be talking below about 6 V, so it is not a reading.
    f.u(0x0001, 6)?.let { it * 18.75 / 256 }?.takeIf { it >= 6 }?.let { put(Metric.BATTERY, it) }
    put(Metric.THROTTLE, 8) { it * 125.0 / 256 }
    put(Metric.GRIP, 10) { it * 125.0 / 256 }
    put(Metric.O2, 11) { it * 5.0 / 256 }
    put(Metric.ENGINE_TEMP, 14, skipZero = true) { it - 30.0 }
    put(Metric.AIR_TEMP, 15, skipZero = true) { it - 30.0 }
    put(Metric.INTAKE_PRESSURE, 16, skipZero = true) { it * 127.0 / 256 }
    put(Metric.ATMOSPHERE, 18, skipZero = true) { it * 127.0 / 256 }
    // Offset 19 is "gear position OR neutral switch" (raw - 128): ambiguous, so it is not used for GEAR.
    put(Metric.BRAKE, 21) { ((it shr 4) and 1).toDouble() }
    put(Metric.FAULTS, 23) { it.toDouble() }
    if ((f.u(0x0001, 23) ?: 0) > 0) {
        val a = f.u(0x0001, 24)
        val b = f.u(0x0001, 25)
        if (a != null && b != null) put(Metric.FAULT_CODE, (a * 256 + b).toDouble())
    }
    put(Metric.LOAD, 27) { it * 100.0 / 255 }
    // Not stock's formula (raw - 100): the unused second bank rests at 128, so 128 is neutral, as in standard OBD.
    put(Metric.FUEL_TRIM_SHORT, 29, skipZero = true) { (it - 128) * 100.0 / 128 }
    put(Metric.FUEL_TRIM_LONG, 30, skipZero = true) { (it - 128) * 100.0 / 128 }
    f.number(0x0048, 4)?.takeIf { it > 0 }?.let { put(Metric.ODO, it / 10.0) }
}

/**
 * CAN bytes. Several IDs carry the same value on different bike generations, so the first non-zero one wins.
 * Stock's SCCU2 code reads only the lamp and the injection from here: gear, ABS, traction and brake pressure
 * are UNPROVEN on this bike and stay hidden by [Merger] until they are non-zero once.
 */
private fun decodeCan(frame: Frame): Map<Metric, Double> = buildMap {
    // Seen on the bike: a CAN message it does not have arrives filled with FE.
    val f = Frame(frame.start, frame.locals.filterValues { b -> b.any { it != 0xFE.toByte() } }, frame.counter)
    fun put(m: Metric, vararg candidates: Int?) {
        val present = candidates.filterNotNull()
        if (present.isNotEmpty()) put(m, (present.firstOrNull { it != 0 } ?: 0).toDouble())
    }
    fun bits(id: Int, offset: Int, mask: Int): Int? = f.u(id, offset)?.let { (it and mask) shr Integer.numberOfTrailingZeros(mask) }
    fun pair(id: Int, offset: Int): Int? = f.u(id, offset)?.let { h -> f.u(id, offset + 1)?.let { h * 256 + it } }

    put(Metric.GEAR, bits(0x0245, 0, 0xE0), bits(0x0383, 1, 0xE0), bits(0x0209, 0, 0xE0), bits(0x027C, 0, 0xE0), bits(0x0209, 1, 0x07), bits(0x027C, 1, 0x07))
    pair(0x0260, 0)?.let { put(Metric.BRAKE_FRONT, it / 32.0) } // unit assumed to be bar
    pair(0x0260, 2)?.let { put(Metric.BRAKE_REAR, it / 32.0) }
    put(Metric.ABS_FRONT, bits(0x0268, 2, 0x02))
    put(Metric.ABS_REAR, bits(0x0268, 2, 0x01))
    put(Metric.TC_ACTIVE, bits(0x0215, 2, 0x20), bits(0x0279, 2, 0x20))
    put(Metric.TC_MODE, bits(0x02BC, 0, 0x0F), bits(0x0209, 0, 0x1E), bits(0x027C, 0, 0x1E))
    put(Metric.RIDE_MODE, bits(0x02BC, 0, 0x30), bits(0x0209, 1, 0xC0), bits(0x027C, 1, 0xC0))
    // Steady or blinking. Stock ANDs the two IDs, which hides the lamp when the bike sends only one of them.
    put(Metric.FI_LAMP, f.u(0x023A, 0)?.let { if (it and 0x0C != 0) 1 else 0 }, f.u(0x0383, 0)?.let { if (it and 0x0C != 0) 1 else 0 })
    val injection = listOfNotNull(pair(0x023E, 0), pair(0x0512, 0))
    if (injection.isNotEmpty()) put(Metric.INJECTED, (injection.firstOrNull { it != 0 } ?: 0) / 100.0)
}

/** 0x6A static records laid over what is already known. */
fun decodeInfo(f: Frame, known: BikeInfo): BikeInfo {
    fun text(id: Int): String? = f.locals[id]?.takeIf { b -> b.any { it.toInt() != 0 } }?.let { b ->
        if (b.all { it in 0x20..0x7E }) String(b, Charsets.US_ASCII).trim() else b.joinToString("") { "%02X".format(it) }
    }
    return BikeInfo(
        vin = text(0xF190) ?: known.vin,
        model = text(0xF197) ?: known.model,
        software = text(0xF194) ?: known.software,
    )
}

/** Raw fuel and distance of the previous key-on, from 0x6A. Null when the engine did not run then. */
fun decodeTrip(f: Frame): Pair<Long, Long>? = f.number(0xF701, 4)?.takeIf { it > 0 }?.let { it to (f.number(0xF702, 4) ?: 0) }

/** The bike's own long-term records. The VIN and other identity fields are left out on purpose. */
fun records(f: Frame): Map<Int, ByteArray> = f.locals.filterKeys { it in 0xFF60..0xFF7F || it == 0xF1A1 || it == 0xF1A2 }

/** 0x59 lifetime records and the key-on count in 0x6A. Anything not in this frame is kept from [known]. */
fun decodeLifetime(f: Frame, known: Lifetime): Lifetime {
    fun sum(id: Int, offset: Int, count: Int, size: Int): Long? = f.locals[id]?.takeIf { it.size >= offset + count * size }
        ?.let { b -> (0 until count).sumOf { i -> (0 until size).fold(0L) { v, k -> (v shl 8) or (b[offset + i * size + k].toLong() and 0xFF) } } }
    return known.copy(
        starts = sum(0xFF65, 32, 12, 2)?.toInt() ?: known.starts, // starts by engine temperature, twelve bands
        engineSecondsA = sum(0xFF60, 0, 15, 4) ?: known.engineSecondsA,
        engineSecondsB = sum(0xFF61, 0, 10, 4) ?: known.engineSecondsB,
        keyOns = f.number(0xF1A2, 2)?.toInt() ?: known.keyOns,
    )
}

/** Combines 0x6B and 0x6C into one picture and drops what has stopped arriving. */
class Merger {
    private val latest = HashMap<Metric, Pair<Double, Long>>()
    private val proven = HashSet<Metric>()
    private var fuelMl = 0.0
    private var fuelMs = 0L

    /** New connection: forget old readings, keep the fuel total rising. */
    fun reset() { latest.clear(); fuelMs = 0 }

    fun merge(values: Map<Metric, Double>, nowMs: Long): Telemetry {
        for ((m, raw) in values) {
            var v = raw
            if (m == Metric.INJECTED) {
                // Stock divides a 3 s sum of samples by the sample rate and treats the result as ml, so a sample is ml/s.
                if (fuelMs > 0) fuelMl += raw * (nowMs - fuelMs).coerceIn(0, 1000) / 1000.0
                fuelMs = nowMs
                v = fuelMl
            }
            if (raw != 0.0) proven += m
            if (m in UNPROVEN && m !in proven) continue
            latest[m] = v to nowMs
        }
        latest.values.removeAll { nowMs - it.second > STALE_MS }
        return Telemetry(nowMs, latest.mapValues { it.value.first })
    }

    private companion object {
        const val STALE_MS = 3000L
        /** An all-zero value may be padding for a sensor this bike lacks: hidden until it has been non-zero once. */
        val UNPROVEN = setOf(
            Metric.GEAR, Metric.GRIP, Metric.O2, Metric.ISC, Metric.LOAD, Metric.INJECTION_TIME, Metric.INJECTED,
            Metric.BRAKE, Metric.BRAKE_FRONT, Metric.BRAKE_REAR, Metric.ABS_FRONT, Metric.ABS_REAR,
            Metric.TC_ACTIVE, Metric.TC_MODE, Metric.RIDE_MODE, Metric.FI_LAMP,
        )
    }
}

/** Handlebar presses in 0x6B, reported when a value changes. The first value after connecting is only a baseline. */
class Buttons {
    private val last = HashMap<Int, Int>()

    fun reset() = last.clear()

    fun read(f: Frame): List<Button> = if (f.start != 0x6B) emptyList() else MAP.mapNotNull { (id, codes) ->
        val now = f.u(id, 0) ?: return@mapNotNull null
        val before = last.put(id, now)
        if (before == null || before == now) null else codes[now]
    }

    private companion object {
        val MAP = mapOf(
            0x0117 to mapOf(1 to Button.NEXT, 2 to Button.PREVIOUS, 3 to Button.PLAY_PAUSE, 4 to Button.PLAY_PAUSE),
            0x011D to mapOf(5 to Button.VOLUME_UP, 6 to Button.VOLUME_DOWN),
            0x0119 to mapOf(0 to Button.CALL_END, 1 to Button.CALL_ANSWER),
        )
    }
}

/** Reconnect form (full = false) blanks the bike ID and passkey, exactly like the stock app. */
fun authPayload(full: Boolean, ccuId: String, passkey: String, phoneUuid: String): ByteArray =
    ((if (full) ccuId + passkey else "0".repeat(20)) + phoneUuid).toByteArray(Charsets.US_ASCII) + (if (full) 1 else 0).toByte()
