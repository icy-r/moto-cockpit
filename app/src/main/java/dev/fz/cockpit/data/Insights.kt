package dev.fz.cockpit.data

import dev.fz.cockpit.core.Insight
import dev.fz.cockpit.core.Level
import java.util.Locale
import kotlin.math.roundToInt

private const val LEARN = 10

/** One finished ride's comparable figures, oldest first. */
class RideVitals(val restingVolts: Double?, val cruiseTemp: Double?, val kmPerL: Double?, val warmupMs: Long?)

/** Compares the bike only with its own past. No absolute limits: those belong to the manual. */
fun buildInsights(rides: List<RideVitals>): List<Insight> {
    if (rides.size < LEARN) return listOf(Insight("Learning your bike", "${rides.size} of $LEARN rides recorded. After that, changes from normal show up here.", Level.LEARNING))
    fun line(title: String, values: List<Double>, higherIsWorse: Boolean, noise: Double, show: (Double) -> String, worse: String, check: String): Insight? {
        if (values.isEmpty()) return null // the bike does not send it
        val t = trend(values, higherIsWorse, noise) ?: return Insight(title, "Needs ${LEARN - values.size} more rides to know what is normal.", Level.LEARNING)
        val figures = "${show(t.now)} lately, usually ${show(t.usual)}."
        return Insight(title, if (t.level == Level.OK) "Normal. $figures" else "$worse $figures $check", t.level)
    }
    return listOfNotNull(
        line("Battery at rest", rides.mapNotNull { it.restingVolts }, false, 0.1, { "%.1f V".format(Locale.US, it) }, "Lower than usual.", "Check the terminals and charge, especially if starting feels slow."),
        line("Engine temperature", rides.mapNotNull { it.cruiseTemp }, true, 3.0, { "${it.roundToInt()} °C" }, "Running hotter than usual at cruising speed.", "Check the oil level. Hot weather can also cause this."),
        line("Fuel use", rides.mapNotNull { it.kmPerL }, false, 2.0, { "%.1f km/l".format(Locale.US, it) }, "Using more fuel than usual.", "Check tyre pressure, chain and air filter. More city riding can also cause this."),
        line("Warm-up", rides.mapNotNull { it.warmupMs?.div(60_000.0) }, true, 0.5, { "%.1f min".format(Locale.US, it) }, "Taking longer to warm up than usual.", "Cold weather can cause this."),
    )
}
