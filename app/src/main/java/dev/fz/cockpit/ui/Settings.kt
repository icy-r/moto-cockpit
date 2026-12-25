package dev.fz.cockpit.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
import androidx.activity.compose.rememberLauncherForActivityResult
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    var restoring by remember { mutableStateOf<Uri?>(null) }
    var editingName by remember { mutableStateOf(false) }
    var nameDraft by remember { mutableStateOf("") }
    var canRead by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) { canRead = c.packageName in NotificationManagerCompat.getEnabledListenerPackages(c); onPauseOrDispose {} }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { restoring = it }

    key(version) {
        Page("Settings", back) {
            Section("Bike")
            Tile(Modifier.fillMaxWidth()) {
                Line(Prefs.bikeName, "Name shown on the home screen", value = "Edit", onClick = { nameDraft = Prefs.bikeName; editingName = true })
                Prefs.pairing()?.let { p -> Line("Pairing", "${p.ccuId} · ${p.mac}", value = "Change", onClick = openPairing) }
                Toggle("Connect by itself", "Watches for the bike in the background", Prefs.linkEnabled) { Prefs.set { putBoolean("link", it) }; BikeService.start(c) }
                if (Prefs.shortKeyWorks) Line("Pair again", "Only if the bike stops accepting this phone. Do it next to the bike.", onClick = { Prefs.set { remove("shortOk") }; BikeService.start(c) })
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
                Line("Restore a backup", "Replaces what is here now", onClick = { restore.launch(arrayOf("application/zip", "application/octet-stream")) })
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
    restoring?.let { uri ->
        AlertDialog({ restoring = null }, { TextButton({ restoring = null; scope.launch { message = runCatching { Store.rides.restore(uri) }.fold({ "Backup restored." }, { "Not restored, nothing was changed. ${it.message.orEmpty()}" }) } }) { Text("Restore backup") } },
            dismissButton = { TextButton({ restoring = null }) { Text("Cancel") } }, title = { Text("Replace current data?") }, text = { Text("Rides and service history on this phone are replaced by the backup.") })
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
