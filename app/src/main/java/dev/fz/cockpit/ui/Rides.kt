package dev.fz.cockpit.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.fz.cockpit.core.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private enum class Span(val label: String) { WEEK("7 days"), MONTH("30 days"), YEAR("12 months"), ALL("All") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Rides(open: (Long) -> Unit) {
    var span by rememberSaveable { mutableStateOf(Span.MONTH) }
    val today = LocalDate.now()
    val from = when (span) {
        Span.WEEK -> today.minusDays(6); Span.MONTH -> today.minusDays(29)
        Span.YEAR -> today.withDayOfMonth(1).minusMonths(11); Span.ALL -> LocalDate.of(2000, 1, 1)
    }
    val list by stored<List<Ride>?>(null, span) { rides(from.ms(), Long.MAX_VALUE).sortedByDescending { it.startMs } }
    val totals by stored<Totals?>(null, span) { totals(from.ms(), Long.MAX_VALUE) }
    val calibrated by stored(false) { fuelFactor() != null }
    // The same length of time, just before this one.
    val before by stored<Totals?>(null, span) {
        when (span) {
            Span.WEEK -> totals(from.minusDays(7).ms(), from.ms()); Span.MONTH -> totals(from.minusDays(30).ms(), from.ms())
            Span.YEAR -> totals(from.minusMonths(12).ms(), today.minusMonths(12).plusDays(1).ms()); Span.ALL -> null
        }
    }
    val every by stored<List<Ride>?>(null) { rides(includeWarmups = true).sortedByDescending { it.startMs } }
    val rides = list ?: return
    val none = (every ?: return).none { it.kind == RideKind.RIDE }

    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = NAV_SPACE)) {
        item {
            Text("Rides", Modifier.padding(top = 24.dp, bottom = 20.dp), style = MaterialTheme.typography.headlineLarge)
            if (!none) SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                Span.entries.forEachIndexed { i, s ->
                    SegmentedButton(s == span, { span = s }, SegmentedButtonDefaults.itemShape(i, Span.entries.size), icon = {}) { Text(s.label, maxLines = 1, style = MaterialTheme.typography.labelMedium) }
                }
            }
            if (rides.isEmpty()) {
                Text(if (none) "No rides yet" else "No rides in this time", Modifier.padding(top = if (none) 8.dp else 40.dp), style = MaterialTheme.typography.headlineSmall)
                Note("Start the engine with Bluetooth on. The ride saves itself about three minutes after you stop.")
                val starts = every.orEmpty().filter { it.kind == RideKind.WARMUP }
                if (none && starts.isNotEmpty()) {
                    Section("Engine starts recorded")
                    starts.take(10).forEach { w ->
                        val s = (w.durationMs / 1000).coerceAtLeast(1)
                        Line("${dayName(w.startMs)} at ${clock(w.startMs)}", listOfNotNull(if (s < 60) "Ran $s seconds" else "Ran ${duration(w.durationMs)}", w.maxTemp?.let { "hottest ${num(it)}°C" }).joinToString(", "))
                    }
                }
            } else {
                totals?.let { t ->
                    Spacer(Modifier.height(24.dp))
                    Figures(buildList {
                        add(num(t.km, 1) to "km"); add(duration(t.movingMs) to "moving"); add("${t.rides}" to if (t.rides == 1) "ride" else "rides")
                        t.fuelL?.takeIf { it > .05 }?.let { f ->
                            add(num(f, 1) to if (calibrated) "litres" else "litres, estimated")
                            add(num(t.km / f, 1) to if (calibrated) "km per litre" else "km/l, estimated")
                        }
                        add(num(t.maxSpeed) to "top km/h")
                    })
                    before?.takeIf { it.rides > 0 }?.let { b ->
                        Spacer(Modifier.height(10.dp))
                        Note("The ${if (span == Span.YEAR) "same time last year" else "${span.label} before"}: " + listOfNotNull("${num(b.km, 1)} km", "${b.rides} ${if (b.rides == 1) "ride" else "rides"}", b.fuelL?.takeIf { it > .05 }?.let { "${num(b.km / it, 1)} km/l" }).joinToString(", "))
                    }
                }
                Spacer(Modifier.height(24.dp))
                val (labels, values) = buckets(span, from, today, rides)
                Bars(values, labels, "km")
                Spacer(Modifier.height(16.dp))
            }
        }
        items(rides, key = { it.id }) { r ->
            Row(Modifier.fillMaxWidth().clickable { open(r.id) }.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${num(r.distanceKm, 1)} km", style = numeral(22.sp))
                    Text("${dayName(r.startMs)} at ${clock(r.startMs)}, ${duration(r.movingMs)}", style = MaterialTheme.typography.bodySmall, color = Haze)
                    Text(listOfNotNull(r.kmPerL?.let { "${num(it, 1)} km/l" }, "top ${num(r.maxSpeed)} km/h").joinToString(", "), style = MaterialTheme.typography.bodySmall, color = Haze)
                    if (r.note.isNotBlank()) Text(r.note, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
                if (r.hasRoute) { val s by stored(emptyList<Sample>(), r.id) { samples(r.id, 80) }; RouteTrace(s, Modifier.size(84.dp, 56.dp)) }
            }
            HorizontalDivider(color = Dusk)
        }
    }
}

private fun buckets(span: Span, from: LocalDate, today: LocalDate, rides: List<Ride>): Pair<List<String>, List<Double>> =
    if (span == Span.WEEK || span == Span.MONTH) {
        val days = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(today) }.toList()
        val km = rides.groupBy { day(it.startMs) }.mapValues { e -> e.value.sumOf { it.distanceKm } }
        days.map { it.format(DateTimeFormatter.ofPattern("d MMM")) } to days.map { km[it] ?: 0.0 }
    } else {
        val first = if (span == Span.ALL) day(rides.last().startMs).withDayOfMonth(1) else from
        val months = generateSequence(first) { it.plusMonths(1) }.takeWhile { !it.isAfter(today) }.toList()
        val km = rides.groupBy { day(it.startMs).withDayOfMonth(1) }.mapValues { e -> e.value.sumOf { it.distanceKm } }
        months.map { it.format(DateTimeFormatter.ofPattern("MMM yy")) } to months.map { km[it] ?: 0.0 }
    }
