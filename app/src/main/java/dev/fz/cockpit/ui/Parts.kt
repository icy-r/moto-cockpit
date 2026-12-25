package dev.fz.cockpit.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fz.cockpit.core.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.cos

/** Re-runs [load] whenever stored data or [keys] change. */
@Composable
fun <T> stored(initial: T, vararg keys: Any?, load: suspend RideStore.() -> T): State<T> {
    val v by Store.rides.version.collectAsStateWithLifecycle()
    return produceState(initial, v, *keys) { value = Store.rides.load() }
}

fun num(v: Double, decimals: Int = 0): String = String.format(Locale.US, "%,.${decimals}f", v)
fun Metric.show(v: Double): String = when (this) {
    Metric.GEAR -> if (v <= 0) "N" else num(v)
    Metric.BRAKE, Metric.ABS_FRONT, Metric.ABS_REAR, Metric.TC_ACTIVE, Metric.FI_LAMP -> if (v > 0) "On" else "Off"
    Metric.FAULT_CODE -> dtc(v.toInt())
    else -> num(v, decimals)
}
/** Standard two-byte trouble code notation, e.g. 0x0335 is P0335. */
fun dtc(code: Int) = "PCBU"[(code shr 14) and 3] + String.format(Locale.US, "%04X", code and 0x3FFF)

fun duration(ms: Long): String {
    val m = ms / 60_000
    return if (m >= 60) "${m / 60}h ${m % 60}m" else "$m min"
}
private val zone get() = ZoneId.systemDefault()
fun day(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
fun LocalDate.ms() = atStartOfDay(zone).toInstant().toEpochMilli()
fun clock(ms: Long): String = Instant.ofEpochMilli(ms).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm"))
fun dayName(ms: Long): String {
    val d = day(ms); val today = LocalDate.now()
    return when {
        d == today -> "Today"
        d == today.minusDays(1) -> "Yesterday"
        d.year == today.year -> d.format(DateTimeFormatter.ofPattern("EEE d MMM"))
        else -> d.format(DateTimeFormatter.ofPattern("d MMM yyyy"))
    }
}

/** Room for the floating bar at the end of every page. */
val NAV_SPACE = 128.dp

/** A panel. [onClick] makes the whole of it the button. */
@Composable
fun Tile(modifier: Modifier = Modifier, color: Color = Dusk, onClick: (() -> Unit)? = null, pad: androidx.compose.ui.unit.Dp = 20.dp, content: @Composable ColumnScope.() -> Unit) = Column(
    modifier.clip(RoundedCornerShape(28.dp)).background(color).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(pad), content = content,
)

@Composable
fun Icon(id: Int, tint: Color = Headlight, size: Int = 24) = Image(painterResource(id), null, Modifier.size(size.dp), colorFilter = ColorFilter.tint(tint))

@Composable
fun Page(title: String, onBack: (() -> Unit)? = null, action: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 20.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                if (onBack != null) TextButton(onBack, contentPadding = PaddingValues(end = 16.dp)) { Text("Back") }
                Text(title, style = MaterialTheme.typography.headlineLarge)
            }
            Box(Modifier.offset(x = 12.dp)) { action?.invoke() } // a text button's own padding, so its label meets the margin
        }
        content()
        Spacer(Modifier.height(NAV_SPACE))
    }
}

@Composable
fun Section(title: String, action: (@Composable () -> Unit)? = null) = Row(
    Modifier.fillMaxWidth().padding(top = 32.dp, bottom = 4.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
    Box(Modifier.offset(x = 12.dp)) { action?.invoke() } // a text button's own padding, so its label meets the margin
}

@Composable
fun Line(title: String, sub: String? = null, value: String? = null, valueColor: Color = Headlight, onClick: (() -> Unit)? = null, trailing: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).heightIn(min = 56.dp).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = Haze)
        }
        // Something to press never looks like a reading: blue label, or an arrow when there is no label.
        if (value != null) Text(value, style = if (onClick != null) MaterialTheme.typography.labelLarge else numeral(17.sp), color = if (onClick != null) Ice else valueColor, maxLines = 1)
        else if (onClick != null && trailing == null) Text("›", style = MaterialTheme.typography.titleLarge, color = Haze)
        trailing?.invoke()
    }
}

@Composable
fun Toggle(title: String, sub: String?, on: Boolean, set: (Boolean) -> Unit) =
    Line(title, sub, onClick = { set(!on) }) { Switch(on, null) }

@Composable
fun Figure(value: String, label: String, modifier: Modifier = Modifier, size: Int = 24) = Column(modifier) {
    val big = size > 34 // read on the move
    Text(value, style = numeral(size.sp), maxLines = 1, overflow = TextOverflow.Clip)
    Text(label, style = if (big) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodySmall, color = if (big) Headlight else Haze)
}

@Composable
fun Figures(items: List<Pair<String, String>>, columns: Int = 3, size: Int = 21) = Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
    items.chunked(columns).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            row.forEach { (v, l) -> Figure(v, l, Modifier.weight(1f), size) }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
fun Note(text: String) = Text(text, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = Haze)

/** How much of a service interval is used up; heats as it gets close. */
@Composable
fun WearBar(used: Float, modifier: Modifier = Modifier) = Canvas(modifier.fillMaxWidth().height(6.dp)) {
    val y = size.height / 2
    drawLine(Kerb, Offset(y, y), Offset(size.width - y, y), size.height, StrokeCap.Round)
    val u = used.coerceIn(0.01f, 1f); val n = 40
    for (i in 0 until (n * u).toInt().coerceAtLeast(1)) {
        val x0 = y + (size.width - 2 * y) * i / n; val x1 = y + (size.width - 2 * y) * (i + 1) / n
        drawLine(heat(((i.toFloat() / n) - .5f) * 2f), Offset(x0, y), Offset(x1, y), size.height, StrokeCap.Round)
    }
}

/** Route silhouette, coloured by speed. */
@Composable
fun RouteTrace(samples: List<Sample>, modifier: Modifier = Modifier) {
    val pts = remember(samples) { samples.filter { it.lat != null && it.lon != null } }
    Canvas(modifier.semantics { contentDescription = "Shape of the route" }) {
        if (pts.size < 2) return@Canvas
        val k = cos(Math.toRadians(pts[0].lat!!))
        val xs = pts.map { it.lon!! * k }; val ys = pts.map { -it.lat!! }
        val minX = xs.min(); val minY = ys.min(); val w = xs.max() - minX; val h = ys.max() - minY
        val pad = 4.dp.toPx(); val scale = minOf((size.width - 2 * pad) / w.coerceAtLeast(1e-6), (size.height - 2 * pad) / h.coerceAtLeast(1e-6))
        val ox = (size.width - w * scale) / 2; val oy = (size.height - h * scale) / 2
        val top = pts.maxOf { it.values[Metric.SPEED] ?: 0.0 }.coerceAtLeast(1.0)
        fun p(i: Int) = Offset((ox + (xs[i] - minX) * scale).toFloat(), (oy + (ys[i] - minY) * scale).toFloat())
        for (i in 1 until pts.size) drawLine(heat(((pts[i].values[Metric.SPEED] ?: 0.0) / top).toFloat()), p(i - 1), p(i), 2.5.dp.toPx(), StrokeCap.Round)
    }
}

/** Points are (x 0..1, y); null y is a gap in the data and stays a gap. [minSpan] keeps tiny differences from looking like cliffs. */
@Composable
fun Trace(
    points: List<Pair<Float, Double?>>, modifier: Modifier = Modifier, describe: String,
    colored: Boolean = false, other: List<Pair<Float, Double?>> = emptyList(), fromZero: Boolean = false, minSpan: Double = 0.0,
    cursor: Float? = null, onScrub: ((Float) -> Unit)? = null,
) {
    val all = remember(points, other) { (points + other).mapNotNull { it.second } }
    val gestures = if (onScrub == null) Modifier else Modifier
        .pointerInput(Unit) { detectTapGestures { onScrub((it.x / size.width).coerceIn(0f, 1f)) } }
        .pointerInput(Unit) { detectHorizontalDragGestures { c, _ -> onScrub((c.position.x / size.width).coerceIn(0f, 1f)) } }
    Canvas(modifier.fillMaxWidth().semantics { contentDescription = describe }.then(gestures)) {
        if (all.isEmpty()) return@Canvas
        val range = all.max() - all.min()
        val lo = if (fromZero) 0.0 else if (range < minSpan) (all.max() + all.min() - minSpan) / 2 else all.min()
        val span = (if (fromZero) all.max() else maxOf(range, minSpan)).takeIf { it > 1e-6 } ?: 1.0
        val pad = 4.dp.toPx()
        fun at(p: Pair<Float, Double?>) = Offset(p.first * size.width, (size.height - pad - (p.second!! - lo) / span * (size.height - 2 * pad)).toFloat())
        fun line(ps: List<Pair<Float, Double?>>, w: Float, color: (Double) -> Color) {
            for (i in 1 until ps.size) if (ps[i].second != null && ps[i - 1].second != null)
                drawLine(color(ps[i].second!!), at(ps[i - 1]), at(ps[i]), w, StrokeCap.Round)
        }
        drawLine(Kerb, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
        line(other, 1.5.dp.toPx()) { Haze.copy(alpha = .7f) }
        line(points, 2.dp.toPx()) { if (colored) heat(((it - lo) / span).toFloat()) else Ice }
        if (cursor != null) {
            drawLine(Headlight.copy(alpha = .6f), Offset(cursor * size.width, 0f), Offset(cursor * size.width, size.height), 1.dp.toPx())
            points.filter { it.second != null }.minByOrNull { kotlin.math.abs(it.first - cursor) }?.let { drawCircle(Headlight, 4.dp.toPx(), at(it)) }
        }
    }
}

@Composable
fun Bars(values: List<Double>, labels: List<String>, unit: String, modifier: Modifier = Modifier) {
    var picked by remember(values) { mutableStateOf<Int?>(null) }
    val top = values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
    Column(modifier) {
        Text(picked?.let { "${labels[it]}: ${num(values[it], 1)} $unit" } ?: values.indices.maxByOrNull { values[it] }?.takeIf { values[it] > 0 }?.let { "Most: ${num(values[it], 1)} $unit, ${labels[it]}. Tap a bar to read it." }.orEmpty(), style = MaterialTheme.typography.bodySmall, color = Haze)
        Canvas(
            Modifier.fillMaxWidth().height(120.dp).padding(top = 8.dp)
                .semantics { contentDescription = labels.zip(values).filter { it.second > 0 }.joinToString { "${it.first} ${num(it.second, 1)} $unit" } }
                .pointerInput(values) { detectTapGestures { picked = (it.x / size.width * values.size).toInt().coerceIn(values.indices) } },
        ) {
            val slot = size.width / values.size; val w = (slot * .62f).coerceAtMost(26.dp.toPx())
            values.forEachIndexed { i, v ->
                val h = (v / top * size.height).toFloat().coerceAtLeast(2.dp.toPx())
                val c = if (v <= 0) Kerb else if (picked == i) Headlight else if (picked == null) Ice else Ice.copy(alpha = .45f)
                drawRect(c, Offset(i * slot + (slot - w) / 2, size.height - h), Size(w, h))
            }
        }
        if (labels.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(labels.first(), style = MaterialTheme.typography.labelSmall, color = Haze)
            Text(labels.last(), style = MaterialTheme.typography.labelSmall, color = Haze)
        }
    }
}

/** Null below three values: too few to call anything usual. */
fun median(v: List<Double>): Double? = v.sorted().takeIf { it.size >= 3 }?.let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }

/** Pick a number instead of typing it. Tapping the chosen one clears it; Other opens a field. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Presets(title: String, options: List<Pair<String, Int>>, value: Int?, field: String, set: (Int?) -> Unit) = Column {
    var other by remember { mutableStateOf(value != null && options.none { it.second == value }) }
    Text(title, style = MaterialTheme.typography.titleSmall, color = Haze)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (name, n) -> FilterChip(!other && value == n, { set(if (!other && value == n) null else n); other = false }, { Text(name) }) }
        FilterChip(other, { other = !other; if (!other) set(null) }, { Text("Other") })
    }
    if (other) Field(field, value?.toString().orEmpty(), { v -> set(v.filter { it.isDigit() }.take(6).toIntOrNull()?.takeIf { it > 0 }) })
}
