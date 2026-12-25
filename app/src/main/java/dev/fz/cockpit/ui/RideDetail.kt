package dev.fz.cockpit.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.fz.cockpit.core.*
import dev.fz.cockpit.data.withGear
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression.*
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import androidx.compose.ui.graphics.toArgb
import kotlin.math.abs
import kotlin.math.hypot

private val charted = listOf(Metric.SPEED, Metric.RPM, Metric.THROTTLE, Metric.ENGINE_TEMP, Metric.BATTERY, Metric.GEAR, Metric.LOAD)

private fun List<Sample>.geared() = map { it.copy(values = it.values.withGear(Prefs.bikeModel)) }

fun share(c: Context, uri: Uri, type: String) = c.startActivity(
    Intent.createChooser(Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null),
)

@Composable
fun RideDetail(id: Long, back: () -> Unit) {
    val c = LocalContext.current; val scope = rememberCoroutineScope()
    val r = stored<Ride?>(null, id) { ride(id) }.value ?: return
    val samples by stored(emptyList<Sample>(), id) { samples(id, 1200).geared() }
    val calibrated by stored(false) { fuelFactor() != null }
    // What is normal for this bike: the middle value of the other proper rides.
    val usual by stored<Pair<Double?, Double?>>(null to null, id) {
        val o = rides().filter { it.id != id && it.distanceKm >= 3 }
        median(o.mapNotNull { it.kmPerL }) to median(o.mapNotNull { it.maxTemp })
    }
    var cursor by remember { mutableStateOf<Float?>(null) }
    var otherId by remember { mutableStateOf<Long?>(null) }
    val other by stored<Ride?>(null, otherId) { otherId?.let { ride(it) } }
    val otherSamples by stored(emptyList<Sample>(), otherId) { otherId?.let { samples(it, 1200) }.orEmpty().geared() }
    var picking by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    fun export(type: String, make: suspend () -> Uri) = scope.launch { runCatching { share(c, make(), type) }.onFailure { problem = "Export failed: ${it.message}" } }

    val span = (r.endMs - r.startMs).coerceAtLeast(1)
    val here = cursor?.let { f -> samples.minByOrNull { abs(it.tMs - (r.startMs + f * span)) } }

    Page(dayName(r.startMs), back) {
        Text("${clock(r.startMs)} to ${clock(r.endMs)}", color = Haze)
        if (r.note.isNotBlank()) Text(r.note, Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(20.dp))
        if (r.hasRoute && samples.size > 1) RouteMap(samples, here, Modifier.fillMaxWidth().height(300.dp))
        else Note("No GPS on this ride, so there is no map. The bike's own data is all here.")

        Spacer(Modifier.height(24.dp))
        Figures(facts(r, calibrated, usual.first, usual.second))

        Section("Through the ride")
        Text(
            here?.let { s -> charted.mapNotNull { m -> s.values[m]?.let { "${m.show(it)} ${m.unit}".trim() } }.take(4).joinToString("   ").let { "${clock(s.tMs)}   $it" } }
                ?: "Drag across a chart to see that moment on the map.",
            style = MaterialTheme.typography.bodySmall, color = Haze,
        )
        charted.forEach { m ->
            val pts = remember(samples, m) { series(r, samples, m) }
            if (pts.any { it.second != null }) {
                val v = pts.mapNotNull { it.second }
                Row(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 6.dp)) {
                    Text(m.label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Text("${m.show(v.min())} to ${m.show(v.max())} ${m.unit}", style = MaterialTheme.typography.bodySmall, color = Haze)
                }
                Trace(
                    pts, Modifier.height(if (m == Metric.SPEED) 96.dp else 60.dp), "${m.label} from ${m.show(v.min())} to ${m.show(v.max())} ${m.unit}",
                    colored = m == Metric.SPEED || m == Metric.RPM, fromZero = m == Metric.SPEED || m == Metric.RPM,
                    other = remember(other, otherSamples, m) { other?.let { series(it, otherSamples, m) }.orEmpty() },
                    minSpan = when (m) { Metric.BATTERY -> 2.0; Metric.ENGINE_TEMP -> 30.0; else -> 0.0 },
                    cursor = cursor, onScrub = { cursor = it },
                )
            }
        }

        val gears = remember(samples) { samples.mapNotNull { it.values[Metric.GEAR]?.toInt() }.filter { it > 0 }.groupingBy { it }.eachCount().toSortedMap() }
        if (gears.isNotEmpty()) {
            Section("Time in each gear")
            Note("Estimated from engine speed and road speed.")
            val sum = gears.values.sum().toFloat()
            gears.forEach { (g, n) -> Line("Gear $g", value = "${num(100.0 * n / sum)}%") }
        }

        Section("Compare") {
            TextButton({ if (other == null) picking = true else otherId = null }) { Text(if (other == null) "Pick a ride" else "Stop comparing") }
        }
        other?.let { o ->
            Note("The grey line in the charts is ${dayName(o.startMs).lowercase()} at ${clock(o.startMs)}. Both rides are stretched to the same width.")
            facts(r, calibrated).zip(facts(o, calibrated)).filter { it.first.second == it.second.second }.forEach { (a, b) -> Line(a.second, value = "${a.first}  /  ${b.first}") }
        }

        Section("This ride")
        Line(if (r.note.isBlank()) "Add a note" else "Edit note", onClick = { editing = true })
        Line("Export spreadsheet", "CSV with every recorded value", onClick = { export("text/csv") { Store.rides.exportCsv(id) } })
        if (r.hasRoute) Line("Export route", "GPX for map apps", onClick = { export("application/gpx+xml") { Store.rides.exportGpx(id) } })
        Line("Delete ride", onClick = { deleting = true })
    }

    if (picking) {
        val list by stored(emptyList<Ride>()) { rides().filter { it.id != id }.sortedByDescending { it.startMs } }
        AlertDialog({ picking = false }, {}, dismissButton = { TextButton({ picking = false }) { Text("Cancel") } }, title = { Text("Compare with") }, text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(list) { o -> Line("${num(o.distanceKm, 1)} km", "${dayName(o.startMs)} at ${clock(o.startMs)}", onClick = { otherId = o.id; picking = false }) }
            }
        })
    }
    if (deleting) AlertDialog({ deleting = false }, { TextButton({ deleting = false; scope.launch { Store.rides.deleteRide(id); back() } }) { Text("Delete ride", color = Tail) } },
        dismissButton = { TextButton({ deleting = false }) { Text("Keep it") } }, title = { Text("Delete this ride?") }, text = { Text("Its route and every recorded value go with it. This cannot be undone.") })
    if (editing) {
        var text by remember { mutableStateOf(r.note) }
        AlertDialog({ editing = false }, { TextButton({ editing = false; scope.launch { Store.rides.setNote(id, text.trim()) } }) { Text("Save note") } },
            dismissButton = { TextButton({ editing = false }) { Text("Cancel") } }, title = { Text("Note") }, text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth()) })
    }
    problem?.let { AlertDialog({ problem = null }, { TextButton({ problem = null }) { Text("OK") } }, text = { Text(it) }) }
}

private fun facts(r: Ride, calibrated: Boolean, usualKmPerL: Double? = null, usualTemp: Double? = null) = buildList {
    add(num(r.distanceKm, 1) to "km"); add(duration(r.movingMs) to "moving"); add(duration(r.idleMs) to "standing")
    add(num(r.avgSpeed) to "average km/h"); add(num(r.maxSpeed) to "top km/h"); if (r.maxRpm > 0) add(num(r.maxRpm) to "highest rpm")
    r.kmPerL?.let { add(num(it, 1) to (if (calibrated) "km per litre" else "km/l, estimated") + usualKmPerL?.let { u -> ", usually ${num(u, 1)}" }.orEmpty()) }
    r.fuelL?.let { add(num(it, 2) to if (calibrated) "litres" else "litres, estimated") }
    r.maxTemp?.let { add("${num(it)}°C" to "hottest engine" + usualTemp?.let { u -> ", usually ${num(u)}°" }.orEmpty()) }
    add("${r.hardBrakes}" to "hard stops")
    r.best0to60Ms?.let { add("${num(it / 1000.0, 1)} s" to "best 0 to 60") }
}

private fun series(r: Ride, s: List<Sample>, m: Metric): List<Pair<Float, Double?>> {
    val span = (r.endMs - r.startMs).coerceAtLeast(1).toFloat()
    return s.map { ((it.tMs - r.startMs) / span).coerceIn(0f, 1f) to it.values[m] }
}

/** Fixed map: page scrolling wins over panning. */
@Composable
private fun RouteMap(samples: List<Sample>, here: Sample?, modifier: Modifier) {
    val c = LocalContext.current; val owner = LocalLifecycleOwner.current
    val pts = remember(samples) { samples.filter { it.lat != null && it.lon != null } }
    if (pts.size < 2) return
    var dot by remember { mutableStateOf<GeoJsonSource?>(null) }
    val view = remember { MapLibre.getInstance(c); MapView(c).apply { onCreate(null) } }
    DisposableEffect(owner, view) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> view.onStart(); Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause(); Lifecycle.Event.ON_STOP -> view.onStop(); else -> {}
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose {
            owner.lifecycle.removeObserver(obs)
            if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
            if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStop()
            view.onDestroy()
        }
    }
    LaunchedEffect(view, pts) {
        view.getMapAsync { map ->
            map.uiSettings.setAllGesturesEnabled(false)
            map.setStyle(Style.Builder().fromUri("https://tiles.openfreemap.org/styles/fiord")) { style ->
                val line = LineString.fromLngLats(pts.map { Point.fromLngLat(it.lon!!, it.lat!!) })
                style.addSource(GeoJsonSource("route", line, GeoJsonOptions().withLineMetrics(true)))
                val common = arrayOf(lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND))
                style.addLayer(LineLayer("casing", "route").withProperties(lineColor(Night.toArgb()), lineWidth(9f), *common))
                style.addLayer(LineLayer("trail", "route").withProperties(lineWidth(5f), lineGradient(interpolate(linear(), lineProgress(), *stops(pts))), *common))
                val at = GeoJsonSource("here"); style.addSource(at)
                style.addLayer(CircleLayer("here", "here").withProperties(circleRadius(7f), circleColor(Headlight.toArgb()), circleStrokeColor(Night.toArgb()), circleStrokeWidth(3f)))
                dot = at
            }
            val b = LatLngBounds.Builder().apply { pts.forEach { include(LatLng(it.lat!!, it.lon!!)) } }.build()
            view.post { map.moveCamera(if (b.latitudeSpan < 1e-4 && b.longitudeSpan < 1e-4) CameraUpdateFactory.newLatLngZoom(b.center, 15.0) else CameraUpdateFactory.newLatLngBounds(b, 70)) }
        }
    }
    LaunchedEffect(here, dot) { if (here?.lat != null && here.lon != null) dot?.setGeoJson(Point.fromLngLat(here.lon, here.lat)) }
    AndroidView({ view }, modifier)
}

/** Gradient stops must strictly increase along the line. */
private fun stops(pts: List<Sample>): Array<Stop> {
    val d = DoubleArray(pts.size)
    val k = kotlin.math.cos(Math.toRadians(pts[0].lat!!))
    for (i in 1 until pts.size) d[i] = d[i - 1] + hypot(pts[i].lat!! - pts[i - 1].lat!!, (pts[i].lon!! - pts[i - 1].lon!!) * k)
    val total = d.last().coerceAtLeast(1e-9); val top = pts.maxOf { it.values[Metric.SPEED] ?: 0.0 }.coerceAtLeast(1.0)
    val out = mutableListOf<Stop>(); var last = -1.0
    for (i in pts.indices) {
        val f = d[i] / total
        if (f - last > .004) { out += stop(f.toFloat(), color(heat(((pts[i].values[Metric.SPEED] ?: 0.0) / top).toFloat()).toArgb())); last = f }
    }
    if (out.size < 2) out += stop(1f, color(Ice.toArgb()))
    return out.toTypedArray()
}
