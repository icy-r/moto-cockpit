package dev.fz.cockpit.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fz.cockpit.core.*
import kotlinx.coroutines.launch

@Composable
fun Health() {
    val t by Bike.telemetry.collectAsStateWithLifecycle()
    val odo by stored<Double?>(null) { odometer() }
    val items by stored(emptyList<ServiceItem>()) { serviceItems() }
    val history by stored(emptyList<ServiceRecord>()) { serviceHistory().sortedByDescending { it.ms } }
    val insights by stored(emptyList<Insight>()) { insights() }
    val faults by stored(emptyList<Fault>()) { faults().sortedByDescending { it.ms } }
    val fills by stored(emptyList<Fill>()) { fills().sortedByDescending { it.ms } }
    val factor by stored<Double?>(null) { fuelFactor() }
    val rides by stored(emptyList<Ride>()) { rides().sortedBy { it.startMs }.takeLast(60) }
    val trips by stored(emptyList<BikeTrip>()) { bikeTrips().filter { it.km >= .1 } } // standing still is not a trip
    val powered by stored<Long?>(null) { poweredSeconds() }
    var showUnset by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<Fill?>(null) }
    val now = System.currentTimeMillis(); val km = t?.get(Metric.ODO) ?: odo
    var edit by remember { mutableStateOf<ServiceItem?>(null) }
    var filling by remember { mutableStateOf(false) }
    var all by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Page("Health") {
        insights.forEach { i ->
            Tile(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                Text(i.title, style = MaterialTheme.typography.titleMedium, color = when (i.level) { Level.ACT -> Tail; Level.WATCH -> Sodium; Level.OK -> Headlight; Level.LEARNING -> Haze })
                Text(i.text, color = Haze)
            }
        }

        Tile(Modifier.fillMaxWidth()) {
            Text(if (faults.isEmpty()) "No faults recorded" else "Faults", style = MaterialTheme.typography.titleMedium, color = if (faults.isEmpty()) Headlight else Tail)
            if (faults.isEmpty()) Text("The app checks whenever the bike is connected.", color = Haze)
            faults.forEach { f ->
                Line(dtc(f.code), dayName(f.ms) + " at " + clock(f.ms) + listOf(Metric.SPEED, Metric.RPM, Metric.ENGINE_TEMP).mapNotNull { m -> f.snapshot[m]?.let { ", ${m.show(it)} ${m.unit}" } }.joinToString(""))
            }
        }

        Section("Service") { TextButton({ edit = ServiceItem(0, "", null, null, km, now) }) { Text("Add item") } }
        Tile(Modifier.fillMaxWidth()) {
            val (set, unset) = items.partition { it.isSet }
            set.sortedByDescending { it.used(km, now) ?: 0.0 }.forEach { ServiceRow(it, km, now) { edit = it } }
            if (unset.isNotEmpty()) Line("${unset.size} ${if (set.isEmpty()) "without an interval" else "more without an interval"}", if (showUnset) null else unset.take(3).joinToString(", ") { it.name } + if (unset.size > 3) "…" else "", if (showUnset) "Hide" else "Show", onClick = { showUnset = !showUnset })
            if (showUnset) unset.forEach { ServiceRow(it, km, now) { edit = it } }
        }

        // Short hops never warm the engine up, so they say nothing about temperature or fuel use.
        val trends = listOf<Triple<String, String, (Ride) -> Double?>>(
            Triple("Battery before starting", "V") { it.restingVolts },
            Triple("Hottest engine per ride", "°C") { r -> r.maxTemp.takeIf { r.distanceKm >= 3 } },
            Triple(if (factor == null) "Fuel use, estimated" else "Fuel use", "km/l") { r -> r.kmPerL.takeIf { r.distanceKm >= 3 } },
        ).filter { (_, _, f) -> rides.count { f(it) != null } >= 3 }
        if (trends.isNotEmpty()) {
            Section("Over your last ${rides.size} rides")
            trends.forEach { (name, unit, f) -> Tile(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                val v = rides.mapNotNull(f); val d = if (unit == "°C") 0 else 1
                Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp)) {
                    Text(name, Modifier.weight(1f)); Text("${num(v.last(), d)} $unit last ride, usually ${num(median(v)!!, d)}", style = MaterialTheme.typography.bodySmall, color = Haze)
                }
                Trace(v.mapIndexed { i, y -> i / (v.size - 1f) to y }, Modifier.height(64.dp), "$name, from ${num(v.min(), d)} to ${num(v.max(), d)} $unit",
                    other = listOf(0f to median(v), 1f to median(v)), minSpan = when (unit) { "V" -> 2.0; "°C" -> 30.0; else -> 15.0 })
            } }
        }

        Section("Fuel") { TextButton({ filling = true }) { Text("Add a fill-up") } }
        Note(if (factor == null) "Worked out by itself from what the injector sprays. Nothing to type. Two full tanks entered once would fine-tune it." else "Worked out by itself, fine-tuned with your fill-ups.")
        fills.take(5).forEach { f -> Line("${num(f.litres, 2)} litres", "${dayName(f.ms)} at ${num(f.odo)} km${if (f.full) ", full tank" else ""}", trailing = { TextButton({ removing = f }) { Text("Remove", color = Haze) } }) }

        if (trips.isNotEmpty()) {
            Section("Trips, measured by the bike")
            Note("From key on to key off. The bike reports a trip only when you next switch it on, so the first one here is your previous ride.")
            trips.take(10).forEach { b -> Line("${num(b.km, 1)} km", "The ride before you switched on ${dayName(b.reportedMs).let { d -> if (d == "Today" || d == "Yesterday") d.lowercase() else "on $d" }} at ${clock(b.reportedMs)}. ${num(b.fuelMl, if (b.fuelMl < 100) 1 else 0)} ml of fuel", b.kmPerL?.let { "${num(it, 1)} km/l" }) }
        }

        if (history.isNotEmpty()) {
            Section("Service history")
            history.take(if (all) Int.MAX_VALUE else 5).forEach { h -> Line(h.itemName, listOfNotNull(dayName(h.ms), h.odo?.let { "${num(it)} km" }, h.note.ifBlank { null }).joinToString(", "), h.cost?.let { num(it) }) }
            if (history.size > 5) TextButton({ all = !all }) { Text(if (all) "Show less" else "Show all ${history.size}") }
        }

        powered?.let { s ->
            Section("The bike's own records")
            Line("Electronics switched on", "Total since new", "${num(s / 3600.0)} h")
        }

        t?.let { now2 ->
            Section("Everything the bike is sending")
            Metric.entries.filter { it in now2.values }.forEach { m -> Line(m.label, if (m == Metric.TC_MODE) "Not confirmed yet" else null, value = "${m.show(now2[m]!!)} ${m.unit}".trim()) }
        }
    }
    edit?.let { ServiceDialog(it, km) { edit = null } }
    if (filling) FillDialog(km) { filling = false }
    removing?.let { f ->
        AlertDialog({ removing = null }, { TextButton({ removing = null; scope.launch { Store.rides.deleteFill(f.id) } }) { Text("Remove fill-up", color = Tail) } },
            dismissButton = { TextButton({ removing = null }) { Text("Keep it") } }, title = { Text("Remove this fill-up?") }, text = { Text("${num(f.litres, 2)} litres, ${dayName(f.ms)}. Fuel use is worked out again without it.") })
    }
}

@Composable
fun Field(label: String, value: String, set: (String) -> Unit, number: Boolean = true) = OutlinedTextField(
    value, set, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
    keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Decimal) else KeyboardOptions.Default,
)

private fun String.n() = replace(",", "").trim().toDoubleOrNull()?.takeIf { it >= 0 }

@Composable
private fun ServiceDialog(item: ServiceItem, km: Double?, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(item.name) }
    var everyKm by remember { mutableStateOf(item.everyKm) }
    var everyDays by remember { mutableStateOf(item.everyDays) }
    var lastKm by remember { mutableStateOf((item.lastKm ?: km)?.let { it.toLong().toString() }.orEmpty()) }
    var cost by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    fun run(f: suspend () -> Unit) { scope.launch { f(); close() } }
    AlertDialog(
        close,
        { TextButton({ run { Store.rides.saveServiceItem(item.copy(name = name.trim(), everyKm = everyKm, everyDays = everyDays, lastKm = lastKm.n(), lastMs = item.lastMs ?: System.currentTimeMillis())) } }, enabled = name.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(close) { Text("Cancel") } },
        title = { Text(item.name.ifBlank { "New service item" }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (item.id == 0L) Field("Name", name, { name = it }, number = false)
                Presets("Every how many km", listOf(1000, 3000, 5000, 10000).map { num(it.toDouble()) to it }, everyKm, "Kilometres") { everyKm = it }
                Presets("Or after how long", listOf("3 months" to 90, "6 months" to 180, "1 year" to 365), everyDays, "Days") { everyDays = it }
                Text("Your manual has the right numbers. Whichever comes first counts.", style = MaterialTheme.typography.bodySmall, color = Haze)
                Field("Last done at km", lastKm, { lastKm = it })
                if (item.id != 0L) {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp), color = Kerb)
                    Field("Cost, optional", cost, { cost = it }); Field("Note, optional", note, { note = it }, number = false)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button({ run { Store.rides.markServiced(item.id, System.currentTimeMillis(), km, cost.n(), note.trim()) } }) { Text("Done today") }
                        TextButton({ run { Store.rides.deleteServiceItem(item.id) } }) { Text("Remove item") }
                    }
                }
            }
        },
    )
}

@Composable
private fun FillDialog(km: Double?, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var odo by remember { mutableStateOf(km?.let { it.toLong().toString() }.orEmpty()) }
    var litres by remember { mutableStateOf("") }
    var cost by remember { mutableStateOf("") }
    var full by remember { mutableStateOf(true) }
    val l = litres.n()?.takeIf { it > 0 }; val o = odo.n()
    AlertDialog(
        close,
        { TextButton({ scope.launch { Store.rides.addFill(System.currentTimeMillis(), o!!, l!!, cost.n(), full); close() } }, enabled = l != null && o != null) { Text("Add fill-up") } },
        dismissButton = { TextButton(close) { Text("Cancel") } }, title = { Text("Fill-up") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Field("Litres", litres, { litres = it }); Field("Odometer, km", odo, { odo = it }); Field("Cost, optional", cost, { cost = it })
                Toggle("Filled to the top", null, full) { full = it }
            }
        },
    )
}
