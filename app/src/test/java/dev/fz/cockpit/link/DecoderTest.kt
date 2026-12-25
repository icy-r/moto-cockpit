package dev.fz.cockpit.link

import dev.fz.cockpit.core.BikeInfo
import dev.fz.cockpit.core.Button
import dev.fz.cockpit.core.Frame
import dev.fz.cockpit.core.Metric
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DecoderTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** 0x0001 with known raw bytes at the offsets of ble-local-id-layout.tsv. */
    private val record = ByteArray(33).also {
        fun set(offset: Int, v: Int) { it[offset] = v.toByte() }
        set(0, 0x0F); set(1, 0xA0) // 4000 rpm
        set(2, 64); set(6, 189); set(8, 51); set(14, 128); set(15, 62); set(18, 203)
        set(21, 0x10); set(23, 1); set(24, 0x01); set(25, 0x18); set(27, 128)
    }
    private val frame6B = Frame.build(0x6B, listOf(0x0001 to record, 0x0048 to bytes(0, 0, 0x58, 0x62), 0x0117 to bytes(0)), 7)

    @Test fun roundTrip() {
        assertEquals(0, frame6B.sumOf { it.toInt() and 0xFF } and 0xFF)
        val f = Reassembler().append(frame6B).single()
        assertEquals(0x6B, f.start)
        assertEquals(7, f.counter)
        assertArrayEquals(record, f.locals[0x0001])
    }

    @Test fun splitAndMergedNotifications() {
        val r = Reassembler()
        val stream = frame6B + frame6B + frame6B
        val got = stream.asList().chunked(20).flatMap { r.append(it.toByteArray()) }
        assertEquals(3, got.size)
        assertEquals(2, Reassembler().append(frame6B + frame6B).size)
        assertEquals(0, r.bad)
    }

    @Test fun recoversAfterCorruption() {
        val r = Reassembler()
        val broken = frame6B.clone().also { it[10] = (it[10] + 1).toByte() }
        val got = r.append(bytes(1, 2, 3) + frame6B + broken + frame6B)
        // A start byte inside garbage may hold the tail back until more data comes.
        val more = got + r.append(frame6B) + r.append(ByteArray(1100)) + r.append(frame6B)
        assertTrue("got ${more.size}", more.size >= 3)
        assertTrue(more.all { it.locals[0x0001].contentEquals(record) })
        assertTrue(r.bad >= 2)
    }

    @Test fun decodesRecord() {
        val v = decode(Reassembler().append(frame6B).single())
        assertEquals(4000.0, v[Metric.RPM]!!, 0.0)
        assertEquals(64.0, v[Metric.SPEED]!!, 0.0)
        assertEquals(189 * 18.75 / 256, v[Metric.BATTERY]!!, 1e-9)
        assertEquals(51 * 125.0 / 256, v[Metric.THROTTLE]!!, 1e-9)
        assertEquals(98.0, v[Metric.ENGINE_TEMP]!!, 0.0)
        assertEquals(32.0, v[Metric.AIR_TEMP]!!, 0.0)
        assertEquals(203 * 127.0 / 256, v[Metric.ATMOSPHERE]!!, 1e-9)
        assertEquals(1.0, v[Metric.BRAKE]!!, 0.0)
        assertEquals(280.0, v[Metric.FAULT_CODE]!!, 0.0)
        assertEquals(2262.6, v[Metric.ODO]!!, 1e-9)
        assertNull("padding is not a reading", v[Metric.FUEL_TRIM_SHORT])
        assertNull("not in a 0x6B frame", v[Metric.GEAR])
    }

    @Test fun mergesHidesPaddingAndExpires() {
        val m = Merger()
        val can = Frame(0x6C, mapOf(0x0260 to ByteArray(8), 0x023E to bytes(0, 50), 0x0245 to bytes(0x60)), 0)
        m.merge(decode(can), 1000)
        val t = m.merge(decode(can), 1500)
        assertNull("all-zero brake pressure may be padding", t[Metric.BRAKE_FRONT])
        assertEquals(3.0, t[Metric.GEAR]!!, 0.0)
        assertEquals("0.5 ml/s for 0.5 s", 0.25, t[Metric.INJECTED]!!, 1e-9)
        val later = m.merge(mapOf(Metric.SPEED to 10.0), 5000)
        assertEquals(setOf(Metric.SPEED), later.values.keys)
        assertEquals("a gap adds at most one second", 0.75, m.merge(decode(can), 9000)[Metric.INJECTED]!!, 1e-9)
    }

    @Test fun buttonsFireOnChangeOnly() {
        val b = Buttons()
        fun f(music: Int, tel: Int) = Frame(0x6B, mapOf(0x0117 to bytes(music), 0x0119 to bytes(tel)), 0)
        assertEquals(emptyList<Button>(), b.read(f(0, 0)))
        assertEquals(listOf(Button.NEXT), b.read(f(1, 0)))
        assertEquals(emptyList<Button>(), b.read(f(1, 0)))
        assertEquals(listOf(Button.CALL_ANSWER), b.read(f(0, 1)))
    }

    @Test fun info() {
        val f = Frame(0x6A, mapOf(0xF190 to "ME1TEST0000000000".toByteArray(), 0xF701 to bytes(0, 0, 4, 0xA3), 0xF702 to bytes(0, 0, 0, 21), 0xF1A2 to bytes(2, 0x19)), 0)
        val i = decodeInfo(f, BikeInfo(model = "kept"))
        assertEquals("ME1TEST0000000000", i.vin)
        assertEquals("kept", i.model)
        assertEquals(1187L to 21L, decodeTrip(f))
        assertNull("engine did not run", decodeTrip(Frame(0x6A, mapOf(0xF701 to ByteArray(4), 0xF702 to ByteArray(4)), 0)))
        assertEquals("the VIN is never stored", setOf(0xF1A2), records(f).keys)
    }

    /** Expected values printed by tools/yconnect_proto.py. */
    @Test fun authMatchesReferenceTool() {
        val uuid = "0123456789abcdef0123456789abcdef"
        assertEquals(
            "aa017f0035303030383030303030303030303031323334353630313233343536373839616263646566303132333435363738396162636465660100ff",
            hex(Frame.build(AUTH, listOf(0x7F00 to authPayload(true, "00080000000000", "123456", uuid)), 0)),
        )
        assertEquals(
            "aa017f00353030303030303030303030303030303030303030303132333435363738396162636465663031323334353637383961626364656600011c",
            hex(Frame.build(AUTH, listOf(0x7F00 to authPayload(false, "00080000000000", "123456", uuid)), 1)),
        )
    }

    private fun real(hex: String) = Reassembler().append(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()).single()

    /** Captured from the bike on 24 Dec 2026: ignition on, engine off. */
    @Test fun realFramesFromTheBike() {
        val a = decode(real("6B05000121000000002800002200000011001D3B3A0000CB808000640000000000008072808000480400005862011D01FF011701FF011901FFCA40"))
        assertEquals(2262.6, a[Metric.ODO]!!, 1e-9)
        assertEquals(0.0, a[Metric.RPM]!!, 1e-9)
        assertEquals(29.0, a[Metric.ENGINE_TEMP]!!, 1e-9)
        assertEquals(0.0, a[Metric.FUEL_TRIM_SHORT]!!, 1e-9)
        assertEquals(null, a[Metric.BATTERY])
        fun battery(raw: Int) = decode(Frame(0x6B, mapOf(0x0001 to ByteArray(33).also { it[6] = raw.toByte() }), 0))[Metric.BATTERY]
        assertEquals("0.07 V at power-up is not a reading", null, battery(1))
        assertEquals("a hard crank still counts", 9.89, battery(135)!!, 0.01)
        val b = decode(real("6C18022601FE022E010002A303000800059001FE020903020000020A0100021503FEFEFE021603FEFEFE023A0100023E020000024501FE02AA07FEFEFEFEFEFEFE02AB03FEFEFE026008FEFEFEFEFEFEFEFE026804FEFEFEFE055501FE040401FE02B102FEFE02BA05FEFEFEFEFE03BA08FEFEFEFEFEFEFEFE027A02FEFE038302FEFE02BC03FEFEFE020401FEE5A6"))
        for (m in listOf(Metric.BRAKE_FRONT, Metric.BRAKE_REAR, Metric.ABS_FRONT, Metric.ABS_REAR)) assertEquals(null, b[m])
        assertEquals(0.0, b[Metric.GEAR] ?: 0.0, 1e-9)
    }

    @Test fun lifetimeCounters() {
        val starts = ByteArray(70); listOf(134, 119, 101, 54, 5).forEachIndexed { i, v -> starts[32 + (6 + i) * 2 + 1] = v.toByte() }
        val a = decodeLifetime(Frame(0x59, mapOf(0xFF65 to starts), 0), dev.fz.cockpit.core.Lifetime())
        assertEquals(413, a.starts)
        val run = ByteArray(70).also { it[3] = 100; it[59] = 20; it[60] = 99 } // byte 60 on is not part of the counters
        val b = decodeLifetime(Frame(0x59, mapOf(0xFF60 to run), 0), a)
        assertEquals(120L, b.engineSecondsA); assertEquals(413, b.starts); assertEquals(null, b.engineHours)
    }

    @Test fun keyOffDoesNotLoop() {
        assertEquals(20_000L, reconnectPause(refused = false, wasLive = true, engineRan = false, failures = 0))
        assertEquals(1_000L, reconnectPause(refused = false, wasLive = true, engineRan = true, failures = 0)) // dropped mid-ride
        assertEquals(16_000L, reconnectPause(refused = false, wasLive = false, engineRan = false, failures = 9))
    }
}
