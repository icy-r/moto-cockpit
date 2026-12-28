package dev.fz.cockpit.meter

import dev.fz.cockpit.core.Frame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime

class MeterTest {
    private val now = LocalDateTime.of(2026, 12, 24, 13, 5, 9)
    private fun Locals.of(id: Int) = first { it.first == id }.second
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun z(n: Int) = "00".repeat(n)
    private fun str(b: ByteArray) = String(b, Charsets.UTF_16BE).trimEnd('\u0000')
    private fun media(music: Music = Music(), flags: IntArray = IntArray(8)) = MeterFrames.media(now, 100, 4, true, flags, music)

    @Test fun rideCardHoldsStillLongEnoughToRead() {
        val s = Steady(30_000)
        // One degree every three seconds, as on the first real ride.
        val seen = (0..20).map { s.hold(Music(artist = "Engine ${30 + it}°C"), "riding", it * 3_000L).artist }
        assertEquals(listOf("Engine 30°C", "Engine 40°C", "Engine 50°C"), seen.distinct())
        assertEquals("another kind of card shows at once", "ready", s.hold(Music(title = "ready"), "parked", 61_000).title)
        s.reset() // music played in between
        assertEquals("fresh", s.hold(Music(title = "fresh"), "parked", 62_000).title)
    }

    @Test fun idleNaviIsStockPattern0() = assertEquals(
        "6005" + "05920800ff0000ff000000" + "059308" + z(8) + "059408fcff00fe55555555" + "05953d" + z(61) + "0598085555555555555555" + "004c",
        hex(Frame.build(0x60, MeterFrames.navi(null, false), 0)),
    )

    @Test fun idleTelIsStockPattern0() = assertEquals(
        "6105" + "058c1e" + z(30) + "058d1e" + z(30) + "058e1f" + z(31) + "058f1f" + z(31) + "05911f" + z(31) + "0021",
        hex(Frame.build(0x61, MeterFrames.tel(Tel()), 0)),
    )

    @Test fun mediaMatchesStockPattern0OutsideKnownFields() {
        val m = MeterFrames.media(now, 0, 0, false, IntArray(8), Music()).toMutableList()
        m[0] = 0x058A to ByteArray(8) // pattern 0 has no clock
        assertEquals(
            "6207" + "058a08" + z(8) + "058b080000005555555500" + "059a1e" + z(30) + "059b1e" + z(30) + "059c1e" + z(30) +
                "059d0800f83055ffffffff" + "059e08ffffffffffffffff" + "00", // stock's template checksum is stale; it recomputes on send
            hex(Frame.build(0x62, m, 0)).dropLast(2),
        )
    }

    @Test fun mediaFields() {
        val m = media(flags = intArrayOf(1, 2, 3, 0, 1, 0, 0, 2))
        assertEquals("07ea0c180d0509c8", hex(m.of(0x058A)))
        assertEquals("6c42805555555540", hex(m.of(0x058B)))
    }

    @Test fun tripResetIsNeverSent() {
        val texts = listOf("", "\uFFFF".repeat(40), "Reset 😀 trip")
        for (t in texts) for (f in 0..3) {
            val b = media(Music(t, t, t, true), IntArray(8) { f }).of(0x059D)
            assertEquals(0, b[2].toInt() and 0xC0)
            assertEquals("00f83055ffffffff", hex(b))
        }
    }

    @Test fun naviFields() {
        val n = MeterFrames.navi(Nav("Turn left", 4, Distance(2500, Distance.M), 75, Distance(123, Distance.KM)), true)
        assertEquals("100409c4ff000000", hex(n.of(0x0592)))
        assertEquals("04b4007b00000000", hex(n.of(0x0593)))
        assertEquals("fdff00fe55555555", hex(n.of(0x0594))) // music bit only, weather idle
        assertEquals("Turn left", str(n.of(0x0595).copyOfRange(1, 61)))
        assertEquals(0x40, MeterFrames.navi(Nav("x", next = Distance(12, Distance.KM)), false).of(0x0592)[7].toInt())
        assertEquals(0x30, MeterFrames.navi(Nav("x", rerouting = true), false).of(0x0592)[0].toInt())
    }

    @Test fun textPadsAndCutsLikeStock() {
        assertEquals(30, MeterFrames.text("hi", 15).size)
        assertEquals("123456789012345", str(MeterFrames.text("123456789012345", 15)))
        assertEquals("12345678901234", str(MeterFrames.text("1234567890123456", 15)))
        assertEquals("ආයුබෝවන්", str(MeterFrames.text("ආයුබෝවන්", 15)))
        assertEquals("1234567890123", str(MeterFrames.text("1234567890123😀456", 15))) // no half emoji
    }

    @Test fun messageGoesOutTwiceThenClears() {
        val s = MeterState()
        s.message("Ann", "Hello", intArrayOf(3, 4))
        val first = s.nextTel()
        assertEquals(Tel("", "", "Ann", "Hello", "", 1), first)
        assertEquals(first, s.nextTel())
        assertEquals(Tel(sequence = 2), s.nextTel())
        assertEquals(Tel(sequence = 2), s.nextTel())
        assertArrayEquals(intArrayOf(0, 0, 1, 1, 0, 0, 0, 0), s.takeFlags())
        assertArrayEquals(IntArray(8), s.takeFlags())
        repeat(20) { s.message("a", "$it", intArrayOf(3)); assert(s.nextTel().sequence in 1..15) }
    }

    @Test fun callFlagsFollowStock() {
        val s = MeterState()
        s.call(MeterState.Call.RINGING, "+94 77 123 4567")
        assertEquals(Tel(number = "+94 77 123 4567"), s.nextTel())
        assertArrayEquals(intArrayOf(1, 0, 0, 0, 0, 0, 0, 0), s.takeFlags())
        s.call(MeterState.Call.NONE)
        assertArrayEquals(IntArray(8), s.takeFlags()) // held until the cleared caller is out
        assertEquals(Tel(), s.nextTel())
        assertArrayEquals(intArrayOf(2, 1, 0, 0, 0, 0, 0, 0), s.takeFlags())
        s.call(MeterState.Call.RINGING, "Ann"); s.call(MeterState.Call.ACTIVE, "Ann")
        assertEquals("Ann", s.nextTel().caller)
        assertArrayEquals(intArrayOf(2, 0, 0, 0, 0, 0, 0, 1), s.takeFlags())
        s.call(MeterState.Call.NONE); s.nextTel()
        assertArrayEquals(intArrayOf(0, 0, 0, 0, 0, 0, 0, 2), s.takeFlags())
    }

    @Test fun mapsNotification() {
        assertEquals(
            Nav("Right Road", 4, Distance(2000, Distance.M), 72, Distance(523, Distance.KM)),
            MapsParser.parse("200 m", "Turn left onto Right Road", "1 hr 12 min · 52.3 km · 14:32 ETA"),
        )
        assertEquals(
            Nav("A9", 0, Distance(12, Distance.KM), 12, Distance(50, Distance.KM)),
            MapsParser.parse("1.2 km · Slight right onto A9", "12 min · 5 km · 2:32 PM ETA", null),
        )
        assertEquals(Distance(3000, Distance.FT), MapsParser.parse("300 ft", "Galle Rd", null)?.next)
        assertEquals(62, MapsParser.icon("At the roundabout, take the 2nd exit"))
        val round = MapsParser.parse("400 m · At the roundabout, take the 2nd exit onto Galle Rd", null, "Arrive 5:32 PM")!!
        assertEquals(2, round.exit); assertEquals("Galle Rd", round.instruction)
        assertEquals(0x12, MeterFrames.navi(round, false)[0].second[0].toInt())
        mapOf("Head southwest" to 40, "Turn right" to 1, "Sharp left" to 5, "Keep left" to 42, "Make a U-turn" to 41, "Merge" to 46, "Continue straight" to 7,
            "Your destination is on the right" to 74, "Arrive at Kandy" to 36, "Turn right onto Left Bank Rd" to 1).forEach { (say, code) -> assertEquals(say, code, MapsParser.icon(say)) }
        assertEquals(40, MapsParser.icon("Main St toward Turn left"))
        assertEquals(true, MapsParser.parse("Rerouting…", null, null)?.rerouting)
        assertNull(MapsParser.parse("Starting navigation", null, null))
        assertNull(MapsParser.parse(null, null, null))
    }

    /** Copied from a Pixel 7 on Android 16, 24 Dec 2026, with the road name changed. */
    @Test fun mapsNotificationSeenOnThePhone() {
        val nav = MapsParser.parse("Head northeast on Temple Rd", null, "Arrive 5:32 PM", "", 181_242, java.time.LocalTime.of(12, 37))!!
        assertEquals("Temple Rd", nav.instruction); assertEquals(40, nav.icon)
        assertEquals(295, nav.minutesLeft)
        assertEquals(Distance(1812, Distance.KM), nav.left)
        assertEquals(null, nav.next)
        val turn = MapsParser.parse("4.5 km · Turn left", null, "Arrive 5:32 PM", "4.5 km", 178_816, java.time.LocalTime.of(12, 39))!!
        assertEquals("Turn left", turn.instruction)
        assertEquals(4, turn.icon)
        assertEquals(Distance(45, Distance.KM), turn.next)
        assertEquals(20, MapsParser.parse("Turn left onto Temple Rd", null, "Arrive 12:10 AM", "300 m", 900, java.time.LocalTime.of(23, 50))!!.minutesLeft)
        assertEquals(Distance(3000, Distance.M), MapsParser.parse("Turn left onto Temple Rd", null, "Arrive 0:10", "300 m", 900, java.time.LocalTime.of(23, 50))!!.next)
    }

    /** Maps names only the destination on the last stretch. Seen in a rider's video, 28 Dec 2026; places changed. */
    @Test fun lastStretchShowsTheFlag() {
        val depot = "Central Bus Depot - Kandy"
        fun icon(title: String, chip: String?, left: Int, destination: String? = null) = MapsParser.parse(title, null, "Arrive 9:10 AM", chip, left, destination = destination)!!.icon
        assertEquals(36, icon("280 m · $depot", "280 m", 287))
        assertEquals(36, icon(depot, "60 m", 52))
        assertEquals(36, icon("1.2 km · 12 Temple Rd", "1.2 km", 1_251))
        assertEquals("known from before, distance gone", 36, icon(depot, "", 0, depot))
        assertEquals("a turn is still a turn", 4, icon("280 m · Turn left", "280 m", 290))
        assertEquals("setting off on a short straight trip", 40, icon("Head north on Temple Rd", "300 m", 300))
        assertEquals("a road, with more to ride after it", 40, icon("280 m · Galle Rd", "280 m", 5_000))
        assertEquals("nothing known about the distance left", 40, icon("280 m · Galle Rd", "280 m", 0))
        assertEquals("the whole name", "Hotel on the Beach", MapsParser.parse("280 m · Hotel on the Beach", null, "Arrive 9:10 AM", "280 m", 280)!!.instruction)
    }

    @Test fun textForTheMeter() {
        assertEquals("On my way", MeterText.tidy("On my way \uD83D\uDE0A\u2764\uFE0F "))
        assertEquals(listOf("Oil change due", "in 160 km."), MeterText.pages("Oil change due in 160 km."))
        val long = MeterText.pages("one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen")
        assertEquals(4, long.size); assertEquals(true, long.all { it.length <= METER_WIDTH }); assertEquals(true, long.last().endsWith(".."))
        assertEquals(emptyList<String>(), MeterText.pages(" "))
    }

    /** Seen on the bike: newest entry on top, lines are title, text, sender. */
    @Test fun longMessagesReadDownwards() {
        val s = MeterState()
        s.message("Amma", "Bring bread and milk on the way home", intArrayOf(3))
        val sent = List(12) { s.nextTel() }.filter { it.title.isNotEmpty() }.distinct()
        assertEquals(listOf("Amma 2/2|home|", "Amma 1/2|Bring bread and|milk on the way"), sent.map { "${it.title}|${it.text}|${it.sender}" })
        assertEquals(listOf(1, 2), sent.map { it.sequence })
    }

    @Test fun songLabels() {
        assertEquals("Vettaikaaran", MeterText.label("Vettaikaaran (Original Motion Picture Soundtrack)"))
        assertEquals("Vijay Antony", MeterText.label("Vijay Antony, Krish, Suchitra & Viveka"))
        assertEquals("(Intro)", MeterText.label("(Intro)"))
    }

    @Test fun weatherSlot() {
        val w = WeatherFeed.parse("""{"current":{"temperature_2m":30.6,"weather_code":61,"wind_speed_10m":3.1,"is_day":1},"hourly":{"precipitation_probability":[40,75]}}""")!!
        assertEquals(Weather(16, 31, 3, 75), w)
        assertArrayEquals(intArrayOf(16 shl 2, 0x73, 0, 94 shl 1), IntArray(4) { MeterFrames.navi(null, false, w)[2].second[it].toInt() and 0xFF })
        assertArrayEquals(intArrayOf(0xFC, 0xFF, 0, 0xFE), IntArray(4) { MeterFrames.navi(null, false)[2].second[it].toInt() and 0xFF })
        assertEquals(true, "latitude=6.12&longitude=80.99&" in WeatherFeed.url(6.12345, 80.98765))
    }
}
