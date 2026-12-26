package dev.fz.cockpit.ui

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.fz.cockpit.core.Label
import dev.fz.cockpit.core.Pairing
import dev.fz.cockpit.core.Prefs
import dev.fz.cockpit.core.bikeIdIn
import dev.fz.cockpit.core.parseLabel
import dev.fz.cockpit.core.readQr
import dev.fz.cockpit.link.BikeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Photos differ in size and sharpness, so a few sizes are tried. Null when no pairing code is found. */
private fun labelIn(c: Context, photo: Uri): Label? = listOf(2200, 1600, 3200, 1200).firstNotNullOfOrNull { max ->
    val b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, photo)) { d, info, _ ->
        val k = minOf(1.0, max / maxOf(info.size.width, info.size.height).toDouble())
        d.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
    readQr(b.width, b.height, px)?.let(::parseLabel)
}

/** First-run setup and pairing editor. Works with any Yamaha SCCU2 bike (CCU ID starting 0008). */
@SuppressLint("MissingPermission")
@Composable
fun PairingScreen(existing: Pairing? = null, onDone: () -> Unit, onCancel: (() -> Unit)? = null) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val adapter = remember(c) { c.getSystemService(BluetoothManager::class.java)?.adapter }
    var perms by remember { mutableStateOf(hasLinkPermissions(c)) }
    val askPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perms = hasLinkPermissions(c) }
    val askBt = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }

    var bikeName by remember(existing) { mutableStateOf(if (existing != null) Prefs.bikeName else "My bike") }
    var mac by remember(existing) { mutableStateOf(existing?.mac.orEmpty()) }
    var ccu by remember(existing) { mutableStateOf(existing?.ccuId.orEmpty()) }
    var passkey by remember(existing) { mutableStateOf(existing?.passkey.orEmpty()) }
    var uuid by remember(existing) { mutableStateOf(existing?.phoneUuid ?: Prefs.newPhoneUuid()) }
    var advanced by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var answered by remember { mutableStateOf<Set<String>?>(null) } // addresses that gave this bike's ID; null before the first search
    var error by remember { mutableStateOf<String?>(null) }

    var labelNote by remember { mutableStateOf<String?>(null) }

    fun readLabel(photo: Uri, after: () -> Unit = {}) {
        labelNote = "Reading the photo…"
        scope.launch {
            val label = withContext(Dispatchers.IO) { runCatching { labelIn(c, photo) }.getOrNull().also { after() } }
            if (label == null) { labelNote = "No pairing code found. Hold the phone closer, keep the whole code in the picture and avoid glare."; return@launch }
            if (ccu != label.ccuId) { mac = ""; answered = null } // an address belongs to one bike
            ccu = label.ccuId; passkey = label.passkey; error = null
            labelNote = "Got the bike ID and passkey."
            if (mac.isBlank() && perms && adapter?.isEnabled == true) scanning = true
        }
    }
    val shot = remember(c) { File(c.cacheDir, "export/label.jpg") }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) readLabel(Uri.fromFile(shot)) { shot.delete() } else shot.delete() // the photo shows the passkey: never keep it
    }
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { it?.let { uri -> readLabel(uri) } }

    DisposableEffect(scanning, ccu) { // a new ID starts a full new search
        var scanner: android.bluetooth.le.BluetoothLeScanner? = null
        var callback: ScanCallback? = null
        if (scanning) {
            val a = adapter; answered = emptySet()
            if (!perms || a?.isEnabled != true) {
                scanning = false
            } else {
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val name = runCatching { result.device.name }.getOrNull() ?: result.scanRecord?.deviceName ?: return
                        if (bikeIdIn(name) == ccu) result.device.address?.let { answered = answered.orEmpty() + it }
                    }
                    override fun onScanFailed(errorCode: Int) { scanning = false }
                }
                scanner = a.bluetoothLeScanner
                runCatching { scanner?.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb) }
                    .onFailure { error = "Could not start scanning: ${it.message}"; scanning = false }
                callback = cb
            }
        }
        onDispose { if (scanner != null && callback != null) runCatching { scanner?.stopScan(callback) } }
    }
    // Decided only when the search is over: a name can be copied, so a second device with this ID means neither is trusted.
    LaunchedEffect(scanning, ccu) {
        if (!scanning) return@LaunchedEffect
        delay(10_000)
        scanning = false
        answered?.let { if (it.size == 1) mac = it.first() else if (it.size > 1) mac = "" }
    }

    val macOk = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}").matches(mac.trim())
    val ccuOk = ccu.trim().uppercase().let { it.length == 14 && it.all { ch -> ch in '0'..'9' || ch in 'A'..'F' } }
    val supported = ccu.trim().uppercase().startsWith("0008")
    val passOk = passkey.length == 6 && passkey.all { it.code in 33..126 }
    val uuidOk = uuid.trim().let { it.length == 32 && it.all { ch -> ch.isDigit() || ch in 'a'..'f' || ch in 'A'..'F' } }
    val ready = macOk && ccuOk && supported && passOk && uuidOk && !scanning

    Page(if (existing == null) "Pair your bike" else "Bike pairing", onBack = onCancel) {
        Note("Moto Cockpit connects directly to your bike over Bluetooth. It does not need Y-Connect or a Yamaha account to record rides. Works with Yamaha SCCU2 bikes (bike ID starting with 0008).")

        if (!perms) {
            Section("Permission")
            Tile(Modifier.fillMaxWidth()) {
                Text("Allow nearby devices and location so the app can find the bike and record routes.")
                Button({ askPerms.launch(arrayOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN, ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION, POST_NOTIFICATIONS)) }, Modifier.padding(top = 12.dp).heightIn(min = 48.dp)) { Text("Allow access") }
            }
        }

        Section("Pairing code")
        Tile(Modifier.fillMaxWidth()) {
            Text("The bike's Bluetooth unit has a QR code with its ID and passkey. It is a small black box marked COMMUN.CONT.UNIT, usually under the seat. Your owner's manual shows where.")
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button({
                    shot.parentFile?.mkdirs()
                    runCatching { takePhoto.launch(FileProvider.getUriForFile(c, "dev.fz.cockpit.files", shot)) }.onFailure { labelNote = "No camera app found. Choose a photo instead." }
                }, Modifier.heightIn(min = 48.dp)) { Text("Take a photo") }
                TextButton({ pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, Modifier.heightIn(min = 48.dp)) { Text("Choose a photo") }
            }
            Text(labelNote ?: "The photo is read on this phone and goes nowhere else.", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodySmall, color = Haze)
        }

        Section("Your bike")
        Tile(Modifier.fillMaxWidth()) {
            Text(
                when {
                    ccuOk && !supported -> "This bike is not supported. The app works with SCCU2 bikes only, with an ID starting with 0008."
                    scanning -> "Looking for your bike. Keep the ignition on."
                    (answered?.size ?: 0) > 1 -> "Two devices are using your bike's ID. One may be pretending to be your bike, so the app will not connect. Move somewhere else and look again."
                    macOk && ccuOk -> if (existing != null && mac == existing.mac) "Paired with this bike." else "Found your bike."
                    !ccuOk -> "Take the photo first. The app then finds your bike by itself."
                    answered != null -> "Your bike did not answer. Turn the ignition on, stay next to it, and check that no other phone is connected to it."
                    else -> "Turn the ignition on, then look for your bike."
                },
            )
            if (ccuOk && supported && !macOk && perms) Button(
                { if (adapter?.isEnabled != true) askBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) else scanning = true },
                Modifier.padding(top = 12.dp).heightIn(min = 48.dp), enabled = !scanning,
            ) { Text(if (adapter?.isEnabled != true) "Turn on Bluetooth" else "Look for my bike") }
            Spacer(Modifier.height(12.dp))
            Field("Name for this bike", bikeName, { bikeName = it.take(24) }, number = false)
        }

        Section("Enter by hand") {
            TextButton({ advanced = !advanced }) { Text(if (advanced) "Hide" else "Show") }
        }
        if (advanced) {
            Tile(Modifier.fillMaxWidth()) {
                Field("Bike ID (14 characters)", ccu, { ccu = it.uppercase().filter { ch -> ch in '0'..'9' || ch in 'A'..'F' }.take(14); mac = ""; answered = null; scanning = false }, number = false)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    passkey, { passkey = it.filter { ch -> ch.code in 33..126 }.take(6) },
                    Modifier.fillMaxWidth(), label = { Text("Passkey (6 characters)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                Spacer(Modifier.height(8.dp))
                Field("Bike address (MAC)", mac, { mac = it.uppercase().take(17) }, number = false)
                Spacer(Modifier.height(8.dp))
                Field("Phone ID (32 characters)", uuid, { uuid = it.lowercase().filter { ch -> ch in '0'..'9' || ch in 'a'..'f' }.take(32) }, number = false)
                TextButton({ uuid = Prefs.newPhoneUuid() }, Modifier.padding(top = 8.dp)) { Text("Generate new phone ID") }
                Note("Keep the phone ID as it is, unless you are moving a Y-Connect pairing from this same phone.")
            }
        }

        if (existing != null) {
            Section("Forget") {
                TextButton({ dev.fz.cockpit.link.Wake.turnOff(c); Prefs.forgetPairing(); BikeService.start(c); onDone() }) { Text("Remove this bike") }
            }
        }

        error?.let { Text(it, Modifier.padding(top = 10.dp), color = Tail) }

        Button(
            onClick = {
                runCatching {
                    Prefs.savePairing(Pairing(mac.trim().uppercase(), ccu.trim().uppercase(), passkey, uuid.trim().lowercase()))
                }.onSuccess {
                    Prefs.setBikeName(bikeName.ifBlank { "My bike" })
                    Prefs.set { putBoolean("demo", false) }
                    BikeService.start(c)
                    onDone()
                }.onFailure { error = it.message ?: "Check the fields and try again." }
            },
            enabled = ready,
            modifier = Modifier.fillMaxWidth().padding(top = 18.dp).heightIn(min = 52.dp),
        ) { Text(if (existing == null) "Pair bike" else "Save pairing") }

        if (existing == null) {
            TextButton({ Prefs.set { putBoolean("demo", true) }; BikeService.start(c); onDone() }, Modifier.fillMaxWidth().padding(top = 4.dp)) { Text("Try demo mode first") }
        }
    }
}

@Suppress("unused")
private fun granted(c: Context, p: String) = ContextCompat.checkSelfPermission(c, p) == android.content.pm.PackageManager.PERMISSION_GRANTED
