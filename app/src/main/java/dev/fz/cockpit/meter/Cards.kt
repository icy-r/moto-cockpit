package dev.fz.cockpit.meter

import dev.fz.cockpit.core.Bike
import dev.fz.cockpit.core.LinkState
import dev.fz.cockpit.core.LiveRide
import dev.fz.cockpit.core.Metric
import dev.fz.cockpit.core.Prefs
import dev.fz.cockpit.core.ServiceItem
import dev.fz.cockpit.core.Store
import java.util.Locale
import kotlin.math.roundToInt

/** The meter's text fields hold 15 characters each. */
const val METER_WIDTH = 15

object MeterText {
    /** Drops emoji and other pictures the meter has no glyphs for, and squeezes whitespace. */
    fun tidy(s: String): String = buildString {
        var i = 0
        while (i < s.length) {
            val c = s.codePointAt(i); i += Character.charCount(c)
            val picture = c > 0xFFFF || when (Character.getType(c).toByte()) {
                Character.OTHER_SYMBOL -> c != '°'.code
                Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED, Character.ENCLOSING_MARK -> true
                else -> c in 0xFE00..0xFE0F
            }
            if (!picture) appendCodePoint(c)
        }
    }.replace(Regex("\\s+"), " ").trim()

    /** For song details: drops "(From the film ...)" and the comma left behind by a cut. */
    fun label(s: String): String = fit(s.replace(Regex("\\s*[(\\[].*$"), "").ifBlank { s }).trimEnd(',', '&', '-', ' ')

    /** Shortens at a word when that keeps most of the text. */
    fun fit(s: String, width: Int = METER_WIDTH): String {
        val t = tidy(s)
        if (t.length <= width) return t
        val cut = t.lastIndexOf(' ', width)
        return t.substring(0, if (cut >= width * 2 / 3) cut else width).trim()
    }

    /** Whole words per page; a longer word is split. Text beyond the last page ends in "..". */
    fun pages(s: String, width: Int = METER_WIDTH, max: Int = 4): List<String> {
        val out = mutableListOf<String>()
        var line = ""
        for (word in tidy(s).split(' ').flatMap { it.chunked(width) }) {
            if (line.isEmpty()) line = word
            else if (line.length + 1 + word.length <= width) line += " $word"
            else { out += line; line = word }
        }
        if (line.isNotEmpty()) out += line
        if (out.size <= max) return out
        return out.take(max - 1) + (out[max - 1].take(width - 2).trimEnd() + "..")
    }
}

/**
 * The bike redraws the music screen whenever its text changes, and a warming engine changes it every few seconds: too fast to read.
 * So the text stays put for [holdMs], unless it turns into another kind of card.
 */
class Steady(private val holdMs: Long = 30_000) {
    private var shown: Music? = null
    private var kind: Any? = null
    private var since = 0L

    fun hold(card: Music, kind: Any, nowMs: Long): Music {
        val old = shown
        if (old != null && kind == this.kind && nowMs - since < holdMs) return old
        shown = card; this.kind = kind; since = nowMs
        return card
    }

    fun reset() { shown = null }
}

/** Things the bike's display never tells on its own. */
object Cards {
    private fun n(v: Double, d: Int = 0) = String.format(Locale.US, "%.${d}f", v)

    /** Fills the music screen while nothing is playing. Top to bottom it shows album, title, artist; an empty album shows as dashes. */
    fun rideInfo(ride: LiveRide?, engineTemp: Double?, next: String?): Music {
        val temp = engineTemp?.let { "Engine ${n(it)}°C" }
        if (ride == null) return Music(album = "Moto Cockpit", title = next ?: "Ready to ride", artist = temp.orEmpty())
        val fuel = ride.fuelL?.takeIf { it > .05 && ride.distanceKm > 1 }?.let { "~${n(ride.distanceKm / it)} km/l" }
        val average = (ride.distanceKm / (ride.movingMs / 3_600_000.0)).takeIf { ride.movingMs > 60_000 }?.let { "Avg ${n(it)} km/h" }
        return Music(album = "Trip ${n(ride.distanceKm, 1)} km", title = fuel ?: average ?: "Riding", artist = temp.orEmpty())
    }

    /** Short enough for one line, e.g. "160 km left". Null when it is not close to due. */
    fun serviceLine(i: ServiceItem, odo: Double?, nowMs: Long): String? {
        val used = i.used(odo, nowMs) ?: return null
        if (used < .9) return null
        val km = i.kmLeft(odo); val days = i.daysLeft(nowMs)
        val byKm = km != null && (days == null || km / i.everyKm!! <= days / i.everyDays!!)
        val left = if (byKm) km!! else days ?: return null
        val unit = if (byKm) "km" else "days"
        return if (left >= 0) "${left.roundToInt()} $unit left" else "${(-left).roundToInt()} $unit over"
    }

    /** What is due, most urgent first. */
    suspend fun due(nowMs: Long): List<Pair<String, String>> {
        val odo = Bike.telemetry.value?.get(Metric.ODO) ?: Store.rides.odometer()
        return Store.rides.serviceItems().sortedByDescending { it.used(odo, nowMs) ?: 0.0 }
            .mapNotNull { i -> serviceLine(i, odo, nowMs)?.let { i.name to it } }
    }

    private var tempWarned = false

    /** Engine over the owner's limit: once, and again only after it has cooled 5 degrees below. */
    fun hot(temp: Double?, limit: Int?): Boolean {
        if (temp == null || limit == null) return false
        if (temp >= limit && !tempWarned) { tempWarned = true; return true }
        if (temp < limit - 5) tempWarned = false
        return false
    }
}
