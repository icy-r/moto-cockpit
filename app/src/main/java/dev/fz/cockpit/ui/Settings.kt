package dev.fz.cockpit.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fz.cockpit.core.*
import dev.fz.cockpit.link.BikeService
import dev.fz.cockpit.link.Wake
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat

@Composable
fun Settings(back: () -> Unit, openPairing: () -> Unit) {
    val version by Prefs.version.collectAsStateWithLifecycle()
    val stats by Bike.stats.collectAsStateWithLifecycle()
    val info by Bike.info.collectAsStateWithLifecycle()
    val c = LocalContext.current; val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var pickApps by remember { mutableStateOf(false) }
    val hottest by stored<Double?>(null) { rides().filter { it.distanceKm >= 3 }.mapNotNull { it.maxTemp }.maxOrNull() } // short hops never get properly hot
    val moved by stored(emptyList<CounterChange>()) { unknownChanges() }
    var showMoved by remember { mutableStateOf(false) }
    var editingLimit by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<Pair<Uri, OtherBike>?>(null) }
    var editingName by remember { mutableStateOf(false) }
    var nameDraft by remember { mutableStateOf("") }
    var canRead by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) { canRead = c.packageName in NotificationManagerCompat.getEnabledListenerPackages(c); onPauseOrDispose {} }
    fun import(uri: Uri, anyBike: Boolean = false) = scope.launch {
        message = try {
            val a = Store.rides.importBackup(uri, anyBike)
            val what = listOfNotNull(
                "${a.rides} ${if (a.rides == 1) "ride" else "rides"}".takeIf { a.rides > 0 },
                "${a.other} other ${if (a.other == 1) "entry" else "entries"}".takeIf { a.other > 0 },
            )
            (if (what.isEmpty()) "Everything in this backup is already here." else "Added ${what.joinToString(" and ")}. Nothing was removed.") +
                if (a.unfinished > 0) " A ride that was still being recorded was left out. Make a new backup to include it." else ""
        } catch (e: OtherBike) { asking = uri to e; null }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { "Not imported, nothing was changed. ${e.message.orEmpty()}" }
    }
    val approve = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { } // Android reports the answer to Wake
    val pickBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> import(uri) } }

    Page("Settings", back) {
        Section("Bike")
        Tile(Modifier.fillMaxWidth()) {
            Line(Prefs.bikeName, "Name shown on the home screen", value = "Edit", onClick = { nameDraft = Prefs.bikeName; editingName = true })
            Prefs.pairing()?.let { p -> Line("Pairing", "${p.ccuId} · ${p.mac}", value = "Change", onClick = openPairing) }
            Toggle("Connect by itself", "Watches for the bike in the background", Prefs.linkEnabled) { Prefs.set { putBoolean("link", it) }; BikeService.start(c) }
            if (Prefs.linkEnabled && Prefs.pairing() != null && Wake.supported(c)) {
                val on = remember(version) { Wake.on(c) }
                Toggle("Let Android wake the app", if (on) "The app stops while the bike is away. " + (Prefs.wokenMs?.let { "Last woken ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(it)}." } ?: "Not woken yet: try it parked.")
                    else "Uses less battery, but may connect late or not at all on some phones. Try it parked first.", on) {
                    if (it) Wake.turnOn(c, { s -> approve.launch(IntentSenderRequest.Builder(s).build()) }) { problem -> problem?.let { p -> message = p }; BikeService.start(c) }
                    else { Wake.turnOff(c); BikeService.start(c) }
                }
            }
            if (Prefs.shortKeyWorks) Line("Pair again", "After using another phone, or if the bike stops accepting this one. Do it next to the bike.", onClick = { Prefs.pairAgain(); BikeService.start(c) })
            info.model?.let { Line("Model code", value = it) }
            info.software?.let { Line("Bike software", value = it) }
        }
        Section("Bike display")
        Tile(Modifier.fillMaxWidth()) {
            Toggle("Send to the bike's display", "Clock, calls, messages and music. Try it parked first.", Prefs.meterEnabled) { Prefs.set { putBoolean("meter", it) } }
            Line("Notification access", if (canRead) "Allowed. Also lets the handlebar buttons control music." else "Needed for messages, calls and handlebar music buttons", onClick = { c.startActivity(Intent(ACTION_NOTIFICATION_LISTENER_SETTINGS)) }, value = if (canRead) "On" else "Off")
            Line("Apps that can show messages", value = "${Prefs.messageApps.size}", onClick = { pickApps = true })
            Toggle("Ride stats on the music screen", "Trip, fuel use and engine temperature while no music is playing", Prefs.rideInfo) { Prefs.set { putBoolean("rideInfo", it) } }
            Toggle("Weather on the bike", "Needs internet. Sends your position, to about 1 km, to open-meteo.com", Prefs.weather) { Prefs.set { putBoolean("weather", it) } }
            Line("Clear messages on the bike", "Connect the bike first", onClick = { dev.fz.cockpit.meter.Meter.clearMessages() })
            Line("Send a test message", "Shows how messages look on the bike", onClick = { dev.fz.cockpit.meter.Meter.test() })
            Toggle("Google Maps directions", "Shows the next turn while Maps is navigating", Prefs.mirrorNavigation) { Prefs.set { putBoolean("nav", it) } }
        }
        Section("Warnings")
        Tile(Modifier.fillMaxWidth()) {
            Line("Warn when the engine gets hot", hottest?.let { "Your hottest ride so far reached ${num(it)}°C" } ?: "Best set after a few normal rides", Prefs.tempLimit?.let { "$it°C" } ?: "Off", onClick = { editingLimit = true })
        }
        Section("Your data")
        Tile(Modifier.fillMaxWidth()) {
            Line("Back up everything", "One file you can keep anywhere", onClick = { scope.launch { runCatching { share(c, Store.rides.backup(), "application/zip") }.onFailure { message = "Backup failed: ${it.message}" } } })
            Line("Import a backup", "Adds what is missing here. Nothing is removed.", onClick = { pickBackup.launch(arrayOf("application/zip", "application/octet-stream")) })
        }
        Section("Advanced")
        Tile(Modifier.fillMaxWidth()) {
            Toggle("Record raw bike messages", "Helps work out what each value means", Prefs.capture) { Prefs.set { putBoolean("capture", it) } }
            if (stats.good > 0) Line("Live data updates", "From the bike, since it connected" + if (stats.bad > 0) ". ${num(stats.bad.toDouble())} damaged and ignored" else "", num(stats.good.toDouble()))
        if (moved.isNotEmpty()) {
            Line("Unexplained counters that moved", "Compared with the time before", if (showMoved) "Hide" else "${moved.size}", Ice, onClick = { showMoved = !showMoved })
            if (showMoved) moved.forEach { Line("Record %04X, number ${it.position}".format(it.record), "${num(it.before.toDouble())} to ${num(it.after.toDouble())}", "%+,d".format(it.after - it.before)) }
        }
            Toggle("Demo mode", "An invented ride, kept apart from your real data", Prefs.demo) { Prefs.set { putBoolean("demo", it) }; BikeService.start(c) }
        }
        Section("App details")
        Tile(Modifier.fillMaxWidth()) {
            Line("Version", value = remember { c.packageManager.getPackageInfo(c.packageName, 0).versionName.orEmpty() })
            Line("Check for a newer version", "Opens the download page on GitHub. Install over this app to keep your rides.", onClick = {
                runCatching { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/icy-r/moto-cockpit/releases/latest"))) }.onFailure { message = "No browser found on this phone." }
            })
        }
    }
    if (editingName) AlertDialog(
        { editingName = false },
        { TextButton({ Prefs.setBikeName(nameDraft.ifBlank { "My bike" }); editingName = false }) { Text("Save") } },
        dismissButton = { TextButton({ editingName = false }) { Text("Cancel") } },
        title = { Text("Bike name") },
        text = { OutlinedTextField(nameDraft, { nameDraft = it.take(24) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name") }) },
    )
    if (editingLimit) {
        var limit by remember { mutableStateOf(Prefs.tempLimit) }
        val h = hottest?.let { kotlin.math.ceil(it / 5).toInt() * 5 }
        AlertDialog(
            { editingLimit = false },
            { TextButton({ Prefs.set { putInt("tempLimit", limit ?: 0) }; editingLimit = false }) { Text("Save") } },
            dismissButton = { TextButton({ editingLimit = false }) { Text("Cancel") } },
            title = { Text("Warn when the engine gets hot") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Presets("Warn at", h?.let { listOf(it + 5, it + 10, it + 15) }.orEmpty().map { "$it°C" to it }, limit, "Temperature, °C") { limit = it }
                    Text((hottest?.let { "Your hottest ride so far reached ${num(it)}°C. " } ?: "Suggestions appear here after your first real ride. ") + "With nothing chosen, the warning is off.", color = Haze)
                }
            },
        )
    }
    if (pickApps) AppPicker { pickApps = false }
    asking?.let { (uri, e) ->
        AlertDialog({ asking = null }, { TextButton({ asking = null; import(uri, anyBike = true) }) { Text("Add anyway") } },
            dismissButton = { TextButton({ asking = null }) { Text("Cancel") } },
            title = { Text(if (e.certain) "This is from another bike" else "Is this the same bike?") },
            text = { Text((if (e.certain) "Its rides and history will be mixed with this bike's" else "This backup can't be matched to your bike. If it is from another one, the two will be mixed") + ", and that can't be undone. Nothing here is removed.") })
    }
    message?.let { AlertDialog({ message = null }, { TextButton({ message = null }) { Text("OK") } }, text = { Text(it) }) }
}

@Composable
private fun AppPicker(close: () -> Unit) {
    val c = LocalContext.current
    var chosen by remember { mutableStateOf(Prefs.messageApps) }
    val apps by produceState(emptyList<Pair<String, String>>()) {
        value = withContext(Dispatchers.IO) {
            val pm = c.packageManager
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.ResolveInfoFlags.of(0))
                .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
        }
    }
    AlertDialog(close, { TextButton({ Prefs.set { putStringSet("apps", chosen) }; close() }) { Text("Save") } }, dismissButton = { TextButton(close) { Text("Cancel") } },
        title = { Text("Apps that can show messages") }, text = {
            LazyColumn(Modifier.heightIn(max = 440.dp)) {
                items(apps, { it.first }) { (pkg, name) -> Line(name, onClick = { chosen = if (pkg in chosen) chosen - pkg else chosen + pkg }) { Checkbox(pkg in chosen, null) } }
            }
        })
}
