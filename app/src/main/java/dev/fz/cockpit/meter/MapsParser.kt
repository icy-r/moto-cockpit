package dev.fz.cockpit.meter

import java.time.LocalTime
import kotlin.math.abs

/**
 * Reads Google Maps' ongoing navigation notification. Seen on Android 16 at the start of a route: title "Head northeast on X",
 * subText "Arrive 5:32 PM", progressMax = route length in metres. Before a turn: title "4.5 km · Turn left",
 * chip "4.5 km". On the last stretch only the destination's name: "280 m · Bus Depot", and from about 50 m no distance either.
 * shortcut: English wording only for arrows; other languages still get text and distance.
 */
object MapsParser {
    private val DISTANCE = Regex("""(?<![\d.,])(\d+(?:[.,]\d+)?)\s?(km|mi|ft|m)(?![\p{L}\d])""")
    private val HOURS = Regex("""(\d+)\s?(?:hr|h)(?![\p{L}])""")
    private val MINUTES = Regex("""(\d+)\s?min(?![\p{L}])""")
    private val UNITS = mapOf("m" to Distance.M, "km" to Distance.KM, "ft" to Distance.FT, "mi" to Distance.MI)

    // Meter arrow codes: Google's published Maneuver values matched to the bike's arrows.
    // First match wins. Most are anchored at the start so "Turn left onto Right Road" cannot mislead.
    // shortcut: roundabouts and U-turns assume left-hand traffic (clockwise); add the other set to ride abroad
    private val ICONS = listOf(
        Regex("roundabout|traffic circle") to 62,
        Regex("^(?:make a )?u-?turn\\b") to 41,
        Regex("destination.*\\bleft\\b") to 73, Regex("destination.*\\bright\\b") to 74, Regex("^arrive|destination") to ARRIVE,
        Regex("^(?:turn )?slight(?:ly)? left\\b") to 3, Regex("^(?:turn )?slight(?:ly)? right\\b") to 0,
        Regex("^(?:turn |take a |make a )?sharp left\\b") to 5, Regex("^(?:turn |take a |make a )?sharp right\\b") to 2,
        Regex("^(?:turn )?left\\b") to 4, Regex("^(?:turn )?right\\b") to 1,
        Regex("^keep left\\b") to 42, Regex("^keep right\\b") to 43,
        Regex("^(?:at|use) .*\\bleft lanes?\\b|^(?:take|at) the .*fork.*\\bleft\\b") to 44, Regex("^(?:at|use) .*\\bright lanes?\\b|^(?:take|at) the .*fork.*\\bright\\b") to 45,
        Regex("^merge left\\b") to 47, Regex("^merge right\\b") to 48, Regex("^merge\\b") to 46,
        Regex("^take (?:the )?exit|^exit\\b") to 23, Regex("^take the .*ramp\\b") to 18,
        Regex("ferry") to 59,
        Regex("^(?:continue|(?:go|head) straight)\\b") to 7,
        Regex("^head\\b") to DEPART,
    )
    /** Stock's code for setting off, and for anything it does not recognise. */
    private const val DEPART = 40
    /** The chequered flag. */
    const val ARRIVE = 36
    private val EXIT = Regex("""(\d{1,2})(?:st|nd|rd|th) exit""")
    private val ROAD = Regex("""\s(?:onto|on|toward|towards)\s+(.+)$""")

    private val ARRIVAL = Regex("""\b(\d{1,2})[:.](\d{2})(?:[\s\u00a0\u202f]?([AaPp])\.?[Mm])?""")

    /** [chip] is the status bar chip text, [metresLeft] comes from the notification's progress bar, [destination] is its name once known. */
    fun parse(title: String?, text: String?, subText: String?, chip: String? = null, metresLeft: Int? = null, now: LocalTime = LocalTime.now(), destination: String? = null): Nav? {
        val lines = listOfNotNull(title, text).map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.any { it.contains("rerouting", true) }) return Nav("Rerouting", rerouting = true)
        val summary = subText?.takeIf { isSummary(it) || ARRIVAL.containsMatchIn(it) } ?: lines.firstOrNull { isSummary(it) }
        val guide = lines.filter { it != summary }
        val next = (listOfNotNull(chip) + guide).firstNotNullOfOrNull { distance(it) }
        val instruction = guide.map { it.withoutLeadingDistance() }.filter { it.isNotEmpty() }.joinToString(" ")
        if (next == null && (instruction.isEmpty() || summary == null)) return null // "Starting navigation" and the like
        val hours = summary?.let { HOURS.find(it) }?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val minutes = summary?.let { MINUTES.find(it) }?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val left = summary?.let { distance(it) } ?: metresLeft?.takeIf { it > 0 }?.let { if (it >= 1000) Distance(Math.round(it / 100.0).toInt(), Distance.KM) else Distance(it * 10, Distance.M) }
        val exit = EXIT.find(instruction)?.groupValues?.get(1)?.toInt()?.coerceAtMost(15) ?: 0
        val icon = known(instruction) ?: if (instruction.isNotEmpty() && (instruction == destination || lastStretch(next, left))) ARRIVE else DEPART
        // Like stock, the text line carries the road; the arrow already says which way. A destination keeps its whole name.
        return Nav(ROAD.find(instruction)?.groupValues?.get(1)?.takeIf { icon != ARRIVE } ?: instruction, icon, next, (hours * 60 + minutes).takeIf { it > 0 } ?: minutesUntil(summary, now), left, exit = exit)
    }

    /** The next point is the end of the route. Leaves room for rounding: Maps shows "1.2 km" for anything up to 1,250 m. */
    private fun lastStretch(next: Distance?, left: Distance?): Boolean {
        if (next == null || left == null) return false
        val slack = if (next.unit == Distance.KM || next.unit == Distance.MI) 100.0 else 30.0
        return abs(next.metres - left.metres) <= maxOf(slack, left.metres / 20)
    }

    private fun minutesUntil(s: String?, now: LocalTime): Int {
        val (h, m, half) = ARRIVAL.find(s ?: return 0)?.destructured ?: return 0
        val hour = when (half.lowercase()) { "p" -> h.toInt() % 12 + 12; "a" -> h.toInt() % 12; else -> h.toInt() }
        if (hour > 23 || m.toInt() > 59) return 0
        return Math.floorMod(hour * 60 + m.toInt() - now.hour * 60 - now.minute, 24 * 60)
    }

    private fun isSummary(s: String) = s.contains("ETA") || MINUTES.containsMatchIn(s) || HOURS.containsMatchIn(s)

    private fun distance(s: String): Distance? = DISTANCE.find(s)?.let {
        val value = it.groupValues[1].replace(',', '.').toDouble()
        Distance(Math.round(value * 10).toInt(), UNITS.getValue(it.groupValues[2]))
    }

    private fun String.withoutLeadingDistance(): String {
        val m = DISTANCE.find(this)
        val rest = if (m != null && m.range.first == 0) substring(m.range.last + 1) else this
        return rest.trim(' ', '·', '-', '–', '•', '\u00a0', ':')
    }

    fun icon(instruction: String) = known(instruction) ?: DEPART

    private fun known(instruction: String): Int? {
        val s = instruction.lowercase()
        return ICONS.firstOrNull { it.first.containsMatchIn(s) }?.second
    }
}
