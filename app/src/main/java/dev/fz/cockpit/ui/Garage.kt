package dev.fz.cockpit.ui

import android.Manifest.permission.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.fz.cockpit.R
import java.time.LocalDate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fz.cockpit.core.*
import dev.fz.cockpit.link.BikeService

private val linkPermissions = arrayOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN, ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
private fun granted(c: Context, p: String) = ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED
fun hasLinkPermissions(c: Context) = linkPermissions.all { granted(c, it) }

@Composable
fun Garage(openRide: (Long) -> Unit, openSettings: () -> Unit, openHealth: () -> Unit, openRides: () -> Unit, openPairing: () -> Unit) {
    val link by Bike.link.collectAsStateWithLifecycle()
    val t by Bike.telemetry.collectAsStateWithLifecycle()
    val life by Bike.lifetime.collectAsStateWithLifecycle()
    val prefs by Prefs.version.collectAsStateWithLifecycle()
    val odo by stored<Double?>(null, prefs) { odometer() }
    val items by stored(emptyList<ServiceItem>(), prefs) { serviceItems() }
    val insights by stored(emptyList<Insight>(), prefs) { insights() }
    val all by stored(emptyList<Ride>(), prefs) { rides(includeWarmups = true).sortedBy { it.startMs } }
    val parked by stored<Parked?>(null, prefs) { parked() }
    val now = System.currentTimeMillis()
    val km = t?.get(Metric.ODO) ?: odo
    val rides = all.filter { it.kind == RideKind.RIDE }
    val next = items.filter { it.isSet }.maxByOrNull { it.used(km, now) ?: 0.0 }
    val used = next?.used(km, now)
    val alert = insights.firstOrNull { it.level == Level.ACT }
    val gap = Arrangement.spacedBy(10.dp)

    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp), verticalArrangement = gap) {
        Row(Modifier.fillMaxWidth().padding(start = 10.dp, top = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) { // one below the other: both can be long
                Text(Prefs.bikeName, style = MaterialTheme.typography.headlineLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                LinkChip(link)
            }
            Box(Modifier.padding(start = 8.dp).size(48.dp).clip(CircleShape).clickable(onClick = openSettings).semantics { contentDescription = "Settings" }, Alignment.Center) { Icon(R.drawable.ic_settings) }
        }

        Hero(
            km, link == LinkState.LIVE,
            when {
                Prefs.demo -> "Demo mode: these rides are invented"
                (t?.get(Metric.FAULTS) ?: 0.0) > 0 -> "The bike reports a fault. See Health."
                alert != null -> alert.text
                used != null && used >= .9 -> "${next.name}: ${left(next, km, now)}"
                link == LinkState.LIVE -> "No faults reported"
                else -> "Turn the ignition on to connect"
            },
        )
        Setup(link, openPairing)

        if (rides.isEmpty()) { // the first days: lead with what the bike already knows
            LifeTile(life, km)
            FirstRideTile(all.size, openRides)
        }
        Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = gap) {
            BatteryTile(t?.get(Metric.BATTERY), all, Modifier.weight(1f).fillMaxHeight(), openHealth)
            EngineTile(t?.get(Metric.ENGINE_TEMP), all.lastOrNull(), Modifier.weight(1f).fillMaxHeight(), openHealth)
        }
        if (rides.isNotEmpty()) { WeekTile(rides, openRides); LifeTile(life, km) }
        rides.lastOrNull()?.let { r -> RideTile(r) { openRide(r.id) } }
        Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = gap) {
            ServiceTile(next, used, km, now, Modifier.weight(1f).fillMaxHeight(), openHealth)
            ParkedTile(parked, Modifier.weight(1f).fillMaxHeight())
        }
        Spacer(Modifier.height(NAV_SPACE))
    }
}

@Composable
private fun LinkChip(link: LinkState) {
    val live = link == LinkState.LIVE
    Row(Modifier.clip(CircleShape).background(Dusk).padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (live) Ice else Haze))
        Text(if (live) "Connected" else link.text, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelMedium, color = if (live) Headlight else Haze)
    }
}

/** The light trail again: it runs while the bike is connected and rests as a still photograph otherwise. */
@Composable
private fun Hero(km: Double?, live: Boolean, status: String) {
    val run = if (live) rememberInfiniteTransition(label = "trail").animateFloat(0f, 1f, infiniteRepeatable(tween(4200, easing = LinearEasing)), label = "trail").value else .62f
    Box(Modifier.fillMaxWidth().height(236.dp).clip(RoundedCornerShape(36.dp)).background(Brush.linearGradient(listOf(Kerb, Dusk, Night)))) {
        Canvas(Modifier.fillMaxSize()) {
            val a = Offset(-.05f * size.width, 1.02f * size.height); val b = Offset(.75f * size.width, .98f * size.height)
            val c = Offset(1.12f * size.width, .52f * size.height); val d = Offset(.56f * size.width, .05f * size.height)
            fun at(u: Float): Offset { val v = 1 - u; return a * (v * v * v) + b * (3 * v * v * u) + c * (3 * v * u * u) + d * (u * u * u) }
            val n = 90
            for (lane in 0..2) for (i in 0 until n) {
                val u = i / n.toFloat()
                val behind = ((run + lane * .21f - u) % 1f + 1f) % 1f // distance behind this lane's light
                val glow = (1f - behind * 1.5f).coerceIn(.10f, 1f)
                val shift = Offset(0f, (lane - 1) * 17.dp.toPx() * (1 - u * .85f))
                drawLine(lerp(Dusk, heat(1f - u), glow), at(u) + shift, at((i + 1.3f) / n) + shift, (5.dp.toPx() * (1 - u) + 1.2.dp.toPx()), StrokeCap.Round)
            }
        }
        Column(Modifier.padding(24.dp)) {
            Text(km?.let { num(it) } ?: "No reading yet", style = numeral(if (km != null) 58.sp else 26.sp))
            Text("km together", color = Haze)
        }
        Text(status, Modifier.align(Alignment.BottomStart).padding(14.dp).clip(CircleShape).background(Night.copy(alpha = .82f)).padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun TileHead(title: String, color: Color = Haze) = Text(title, style = MaterialTheme.typography.titleSmall, color = color)

@Composable
private fun BatteryTile(live: Double?, rides: List<Ride>, modifier: Modifier, open: () -> Unit) = Tile(modifier, onClick = open) {
    val last = rides.lastOrNull { it.restingVolts != null }
    TileHead("Battery")
    val v = live ?: last?.restingVolts
    Text(v?.let { "${num(it, 1)}\u00A0V" } ?: "Starts with the engine", Modifier.padding(top = 6.dp), style = if (v != null) numeral(30.sp) else MaterialTheme.typography.bodyMedium)
    if (v != null) Text(if (live != null) "Right now" else "Before last start", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = Haze)
    val rest = rides.mapNotNull { it.restingVolts }.takeLast(20)
    if (rest.size >= 3) Trace(rest.mapIndexed { i, y -> i / (rest.size - 1f) to y }, Modifier.padding(top = 12.dp).height(40.dp), "Battery before each start", minSpan = 2.0)
    Spacer(Modifier.weight(1f))
    last?.minVolts?.takeIf { it >= 6 }?.let { Text("Lowest at last start ${num(it, 1)}\u00A0V", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodySmall, color = Haze) }
}

@Composable
private fun EngineTile(live: Double?, last: Ride?, modifier: Modifier, open: () -> Unit) = Tile(modifier, onClick = open) {
    val shown = live ?: last?.maxTemp
    TileHead("Engine")
    Box(Modifier.fillMaxWidth().padding(top = 8.dp).height(104.dp), Alignment.Center) {
        val f by animateFloatAsState(((shown ?: 0.0) / 140).toFloat().coerceIn(0f, 1f), tween(700), label = "temp")
        Canvas(Modifier.size(104.dp)) {
            val w = 9.dp.toPx(); val box = Size(size.width - w, size.height - w); val o = Offset(w / 2, w / 2)
            drawArc(Kerb, 135f, 270f, false, o, box, style = Stroke(w, cap = StrokeCap.Round))
            val steps = 40
            for (i in 0 until (steps * f).toInt()) drawArc(heat(i / steps.toFloat()), 135f + 270f * i / steps, 270f / steps + 1f, false, o, box, style = Stroke(w, cap = StrokeCap.Round))
        }
        Text(shown?.let { "${num(it)}°" } ?: "", style = numeral(26.sp))
    }
    Text(if (live != null) "Right now" else if (shown != null) "Hottest last time" else "Shows when connected", style = MaterialTheme.typography.bodySmall, color = Haze)
}

@Composable
private fun WeekTile(rides: List<Ride>, open: () -> Unit) = Tile(Modifier.fillMaxWidth(), onClick = open) {
    val days = (6 downTo 0).map { LocalDate.now().minusDays(it.toLong()) }
    val km = rides.groupBy { day(it.startMs) }.mapValues { e -> e.value.sumOf { it.distanceKm } }
    val values = days.map { km[it] ?: 0.0 }; val top = values.max().coerceAtLeast(1.0)
    Row(verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
            TileHead("Last 7 days")
            Text("${num(values.sum(), 1)} km", Modifier.padding(top = 6.dp), style = numeral(30.sp))
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 16.dp).height(84.dp).semantics { contentDescription = "Distance per day" }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        days.zip(values).forEach { (d, v) ->
            Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Kerb.copy(alpha = .5f)), Alignment.BottomCenter) {
                    if (v > 0) Box(Modifier.fillMaxWidth().fillMaxHeight((v / top).toFloat().coerceAtLeast(.12f)).clip(RoundedCornerShape(10.dp)).background(Ice))
                }
                Text(d.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH), Modifier.padding(top = 5.dp), style = MaterialTheme.typography.labelSmall, color = if (d == days.last()) Headlight else Haze, maxLines = 1)
            }
        }
    }
}

@Composable
private fun FirstRideTile(starts: Int, open: () -> Unit) = Tile(Modifier.fillMaxWidth(), onClick = open) {
    TileHead("Rides")
    Text("No ride yet", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.headlineSmall)
    Text((if (starts > 0) "$starts engine ${if (starts == 1) "start" else "starts"} recorded. " else "") + "Rides save themselves, with the phone in your pocket.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = Haze)
}

/** From the bike's own memory, including everything before this app existed. */
@Composable
private fun LifeTile(l: Lifetime, km: Double?) {
    val hours = l.engineHours ?: return
    Tile(Modifier.fillMaxWidth()) {
        TileHead("Since new")
        Spacer(Modifier.height(12.dp))
        Figures(buildList {
            add(num(hours) to "engine hours"); l.starts?.let { add(num(it.toDouble()) to "starts") }
            if (km != null && hours > 1) add(num(km / hours) to "average km/h")
            if (km != null && l.starts != null && l.starts > 0) add(num(km / l.starts, 1) to "km per start")
            l.starts?.takeIf { it > 0 }?.let { add(num(hours * 60 / it) to "min per start") }
            l.keyOns?.let { add(num(it.toDouble()) to "times switched on") }
        })
    }
}

@Composable
private fun RideTile(r: Ride, open: () -> Unit) = Tile(Modifier.fillMaxWidth(), onClick = open) {
    val s by stored(emptyList<Sample>(), r.id) { samples(r.id, 200) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            TileHead("Last ride")
            Text("${num(r.distanceKm, 1)} km", Modifier.padding(vertical = 6.dp), style = numeral(34.sp))
            Text("${dayName(r.startMs)} at ${clock(r.startMs)}", style = MaterialTheme.typography.bodySmall, color = Haze)
            Text("${duration(r.movingMs)}, top ${num(r.maxSpeed)} km/h", style = MaterialTheme.typography.bodySmall, color = Haze)
        }
        if (r.hasRoute) RouteTrace(s, Modifier.size(150.dp, 112.dp))
    }
}

@Composable
private fun ServiceTile(next: ServiceItem?, used: Double?, km: Double?, now: Long, modifier: Modifier, open: () -> Unit) = Tile(modifier, Ice, open) {
    TileHead("Next service", Night)
    Text(next?.name ?: "Not set up", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.headlineSmall, color = Night)
    Spacer(Modifier.weight(1f).heightIn(min = 14.dp))
    Text(if (next != null) left(next, km, now) else "Tap to set your intervals", style = MaterialTheme.typography.bodyMedium, color = Night)
    if (used != null) Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(8.dp).clip(CircleShape).background(Night.copy(alpha = .2f))) {
        Box(Modifier.fillMaxWidth(used.toFloat().coerceIn(.02f, 1f)).fillMaxHeight().clip(CircleShape).background(Night))
    }
}

@Composable
private fun ParkedTile(p: Parked?, modifier: Modifier) {
    val c = LocalContext.current
    Tile(modifier, onClick = p?.let { { runCatching { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${it.lat},${it.lon}?q=${it.lat},${it.lon}(${Prefs.bikeName})"))) }; Unit } }) {
        TileHead("Parked")
        Text(p?.let { "${dayName(it.ms)}, ${clock(it.ms)}" } ?: "Not known yet", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.weight(1f).heightIn(min = 14.dp))
        Text(if (p != null) "Tap to walk there" else "Saved when you switch off", style = MaterialTheme.typography.bodyMedium, color = Haze)
    }
}

fun left(i: ServiceItem, km: Double?, now: Long): String {
    val k = i.kmLeft(km); val d = i.daysLeft(now)
    val byKm = k != null && (d == null || k / i.everyKm!! <= d / i.everyDays!!)
    return when {
        byKm -> if (k!! >= 0) "${num(k)} km to go" else "${num(-k)} km over"
        d != null -> if (d >= 0) "${num(d)} days to go" else "${num(-d)} days over"
        else -> "needs an odometer reading"
    }
}

@Composable
fun ServiceRow(i: ServiceItem, km: Double?, now: Long, onClick: () -> Unit) =
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row { Text(i.name, Modifier.weight(1f)); Text(if (i.isSet) left(i, km, now) else "Set interval", color = Haze) }
        if (i.isSet) WearBar((i.used(km, now) ?: 0.0).toFloat())
    }

/** Shows only the next thing that is actually blocking the connection. */
@Composable
private fun Setup(link: LinkState, openPairing: () -> Unit) {
    val c = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        tick++; if (hasLinkPermissions(c)) BikeService.start(c)
    }
    val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val step: Triple<String, String, () -> Unit>? = remember(tick, link) {
        when {
            !hasLinkPermissions(c) -> Triple("Allow Bluetooth and location to connect to the bike and record routes.", "Allow access") {
                ask.launch(linkPermissions + POST_NOTIFICATIONS + READ_PHONE_STATE + ANSWER_PHONE_CALLS)
            }
            link == LinkState.NEEDS_SETUP -> Triple("Pair your bike to start recording rides.", "Pair bike") { openPairing() }
            link == LinkState.BLUETOOTH_OFF -> Triple("Bluetooth is off, so rides will not record.", "Open Bluetooth settings") { c.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            !granted(c, ACCESS_BACKGROUND_LOCATION) -> Triple("Choose \"Allow all the time\" for location so rides record with the phone in your pocket.", "Set location access") { background.launch(ACCESS_BACKGROUND_LOCATION) }
            link == LinkState.OTHER_PHONE -> Triple("The bike is not answering this phone. It seems to answer only the phone paired with it last. To use this one, stand next to the bike with the ignition on: the app then sends the passkey once more.", "Use this phone") { Prefs.pairAgain(); BikeService.start(c) }
            link == LinkState.REFUSED -> Triple("The bike refused the connection. Y-Connect may still be holding it: force stop Y-Connect, turn the ignition off and on, and check the pairing details.", "Pairing settings") { openPairing() }
            else -> null
        }
    }
    step?.let { (text, button, go) ->
        Tile(Modifier.fillMaxWidth()) { Text(text); Button(go, Modifier.padding(top = 12.dp).heightIn(min = 48.dp)) { Text(button) } }
    }
}
