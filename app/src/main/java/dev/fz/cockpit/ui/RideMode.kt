package dev.fz.cockpit.ui

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fz.cockpit.core.*
import dev.fz.cockpit.data.withGear

/** Glanceable only. Swipe sideways for another layout. */
@Composable
fun RideMode(onExit: () -> Unit) {
    val t by Bike.telemetry.collectAsStateWithLifecycle()
    val link by Bike.link.collectAsStateWithLifecycle()
    val live by Store.rides.live.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    DisposableEffect(activity) {
        activity?.immersive(true)
        onDispose { activity?.immersive(false) }
    }
    val pages = rememberPagerState { 3 }
    Box(Modifier.fillMaxSize().background(Night)) {
        val now = t?.let { it.copy(values = it.values.withGear(Prefs.bikeModel)) }
        if (now == null) {
            Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(link.text, style = MaterialTheme.typography.headlineMedium)
                Note("Turn the ignition on. This screen fills in by itself.")
                TextButton(onExit) { Text("Close ride view") }
            }
        } else {
            HorizontalPager(pages, Modifier.fillMaxSize()) { page ->
                when (page) { 0 -> Street(now, live); 1 -> AllData(now); else -> Minimal(now) }
            }
            if ((now[Metric.SPEED] ?: 0.0) < 5) TextButton(onExit, Modifier.align(Alignment.TopEnd).safeDrawingPadding()) { Text("Close") }
            Warnings(now, Modifier.align(Alignment.TopCenter).safeDrawingPadding())
        }
    }
}

private fun Activity.immersive(on: Boolean) {
    val c = WindowCompat.getInsetsController(window, window.decorView)
    if (on) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    } else {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        c.show(WindowInsetsCompat.Type.systemBars())
    }
}

@Composable
private fun Warnings(t: Telemetry, modifier: Modifier) {
    val limit = Prefs.tempLimit; val temp = t[Metric.ENGINE_TEMP]
    val text = when {
        limit != null && temp != null && temp >= limit -> "Engine at ${num(temp)}°C, over your ${limit}°C limit"
        (t[Metric.FAULTS] ?: 0.0) > 0 -> "The bike reports a fault" + (t[Metric.FAULT_CODE]?.takeIf { it > 0 }?.let { ": ${dtc(it.toInt())}" } ?: "")
        else -> null
    }
    var dismissed by remember { mutableStateOf<String?>(null) }
    val kind = text?.substringBefore(' ')
    if (text != null && dismissed != kind) Text(
        text, modifier.padding(top = 56.dp, start = 16.dp, end = 16.dp).background(Tail).clickable { dismissed = kind }.padding(horizontal = 20.dp, vertical = 14.dp),
        color = Night, style = MaterialTheme.typography.titleLarge,
    )
}

@Composable
private fun Street(t: Telemetry, live: LiveRide?) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val landscape = maxWidth > maxHeight
    RpmRoad(t[Metric.RPM], Modifier.fillMaxSize(), landscape)
    val speedSize = if (landscape) 94.sp else 118.sp
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp)) {
        if (!landscape) Spacer(Modifier.weight(.62f))
        t[Metric.SPEED]?.let {
            Text(num(it), style = numeral(speedSize), softWrap = false, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Text("km/h", style = MaterialTheme.typography.titleLarge, color = Haze)
                t[Metric.RPM]?.let { r -> Text("${num(r)} rpm", style = numeral(20.sp), color = Haze, softWrap = false) }
                t[Metric.GEAR]?.let { g -> Text("gear ${num(g)}", style = numeral(20.sp), softWrap = false) }
            }
        }
        Spacer(Modifier.weight(1f))
        val readouts = buildList {
            t[Metric.ENGINE_TEMP]?.let { add("${num(it)}°" to "engine") }
            if (live != null) {
                add(num(live.distanceKm, 1) to "km this ride")
                add((if (live.movingMs < 3_600_000) "%d:%02d".format(live.movingMs / 60_000, live.movingMs / 1000 % 60) else duration(live.movingMs)) to "moving")
                live.fuelL?.takeIf { it > .02 && live.distanceKm > .5 }?.let { add(num(live.distanceKm / it, 1) to "km/l, estimated") }
            }
            t[Metric.BATTERY]?.let { add(num(it, 1) to "volts") } // only until the ride itself fills the four places
        }
        Figures(readouts.take(4), if (landscape) 4 else 2, if (landscape) 36 else 38)
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun Minimal(t: Telemetry) = Box(Modifier.fillMaxSize()) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val s = minOf(maxWidth / 2.1f, maxHeight / 1.2f)
        Text(num(t[Metric.SPEED] ?: return@BoxWithConstraints), style = numeral(s.value.sp), softWrap = false, maxLines = 1)
    }
    t[Metric.RPM]?.let { r ->
        val f by animateFloatAsState((r / RPM_TOP).toFloat().coerceIn(0f, 1f), tween(180, easing = LinearEasing), label = "rpm")
        Canvas(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(14.dp)) {
            val n = 80
            for (i in 0 until (n * f).toInt()) drawLine(revHeat(i / n.toFloat()), Offset(size.width * i / n, size.height / 2), Offset(size.width * (i + 1) / n, size.height / 2), size.height)
        }
    }
}


@Composable
private fun AllData(t: Telemetry) = LazyVerticalGrid(
    GridCells.Adaptive(150.dp), Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp),
    contentPadding = PaddingValues(top = 56.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(22.dp), horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    items(Metric.entries.filter { it in t.values }) { m -> Figure(m.show(t[m]!!), if (m.unit.isEmpty()) m.label else "${m.label}, ${m.unit}", size = 30) }
}

/** Same scale as the bike's own rev counter: 0 to 12,000, red from 9,000. */
private const val RPM_TOP = 12_000.0
private const val REDLINE = 9_000.0
private fun revHeat(f: Float) = heat((f * RPM_TOP / REDLINE).toFloat())

/** Engine speed as a road at night: the bend lights up towards the horizon as revs climb. */
@Composable
private fun RpmRoad(rpm: Double?, modifier: Modifier, landscape: Boolean) {
    if (rpm == null) return
    val top = RPM_TOP
    val f by animateFloatAsState((rpm / top).toFloat().coerceIn(0f, 1f), tween(180, easing = LinearEasing), label = "rpm")
    val measurer = rememberTextMeasurer(16)
    val style = numeral(15.sp).copy(color = Haze)
    Canvas(modifier.semantics { contentDescription = "Engine speed ${num(rpm)} rpm" }) {
        val a: Offset; val b: Offset; val c: Offset; val d: Offset
        if (landscape) {
            a = Offset(-.02f * size.width, .60f * size.height); b = Offset(.62f * size.width, .64f * size.height)
            c = Offset(1.12f * size.width, .48f * size.height); d = Offset(.66f * size.width, .07f * size.height)
        } else {
            a = Offset(-.08f * size.width, .65f * size.height); b = Offset(.92f * size.width, .64f * size.height)
            c = Offset(1.16f * size.width, .34f * size.height); d = Offset(.22f * size.width, .12f * size.height)
        }
        fun at(u: Float): Offset { val v = 1 - u; return a * (v * v * v) + b * (3 * v * v * u) + c * (3 * v * u * u) + d * (u * u * u) }
        val near = (if (landscape) 46.dp else 62.dp).toPx(); val far = 9.dp.toPx()
        fun width(u: Float) = near + (far - near) * (1 - (1 - u) * (1 - u))
        val n = 120
        // Glow is mixed into the background, not translucent: overlapping see-through strokes would show as a weave.
        fun DrawScope.run(to: Float, grow: Float, mix: Float, lit: Boolean) {
            for (i in 0 until (n * to).toInt()) {
                val u = i / n.toFloat(); val u1 = (i + 1.35f) / n
                drawLine(if (lit) lerp(Night, revHeat(u), mix) else if (u >= REDLINE / RPM_TOP) lerp(Kerb, Tail, .35f) else Kerb, at(u), at(u1.coerceAtMost(1f)), width(u) * grow, StrokeCap.Butt)
            }
        }
        for (g in 0..5) run(f, 1.75f - g * .13f, .03f + g * .035f, true)
        run(1f, 1f, 1f, false)
        run(f, 1f, 1f, true)
        val thousands = (top / 1000).toInt()
        for (k in 1 until thousands) {
            val u = k / thousands.toFloat(); val p = at(u); val q = at(u + .01f)
            val dir = (q - p).let { it / it.getDistance() }; val normal = Offset(-dir.y, dir.x)
            drawLine(Night, p - normal * (width(u) / 2), p + normal * (width(u) / 2), 2.dp.toPx())
            run {
                val txt = measurer.measure(k.toString(), style)
                val o = p + normal * (width(u) / 2 + 16.dp.toPx())
                if (o.x > 20 && o.x < size.width - 20) drawText(txt, topLeft = Offset(o.x - txt.size.width / 2, o.y - txt.size.height / 2))
            }
        }
    }
}
