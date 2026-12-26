package dev.fz.cockpit.link

import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.BLUETOOTH_CONNECT
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.PowerManager
import android.util.Log
import dev.fz.cockpit.MainActivity
import dev.fz.cockpit.R
import dev.fz.cockpit.core.Bike
import dev.fz.cockpit.core.Frame
import dev.fz.cockpit.core.LinkState
import dev.fz.cockpit.core.LinkStats
import dev.fz.cockpit.core.Metric
import dev.fz.cockpit.core.Pairing
import dev.fz.cockpit.core.Prefs
import dev.fz.cockpit.data.Recorder
import dev.fz.cockpit.meter.Meter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.UUID

private const val TAG = "BikeService"
private val SERVICE = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
private val TO_BIKE = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
private val FROM_BIKE = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

/** Only the display frames (navigation, calls and messages, media) may be sent on request. */
private val SENDABLE = setOf(0x60, 0x61, 0x62)

/** This many unanswered reconnect keys in a row mean the bike has been paired with another phone since: it answers only the last one. */
const val IGNORED_LIMIT = 3
/** Rare on purpose: every try takes the bike's only connection away from the phone it does answer. */
const val OTHER_PHONE_PAUSE_MS = 600_000L

/**
 * How long to wait before connecting again. After key-off the bike's radio stays awake for about 15 s: it accepts the phone,
 * streams for 2 s and hangs up. So with the engine stopped the app waits that out; with the engine running it hurries back.
 */
fun reconnectPause(refused: Boolean, wasLive: Boolean, engineRan: Boolean, failures: Int): Long = when {
    refused -> 60_000L
    wasLive && !engineRan -> 20_000L
    else -> 1000L shl failures.coerceAtMost(4)
}

/** Keeps the bike connected. All link state is touched on [one], a single-threaded view, so it needs no locks. */
class BikeService : Service() {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val one = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + one)
    /** Poked when settings, permissions or Bluetooth change. */
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val adapter: BluetoothAdapter? by lazy { getSystemService(BluetoothManager::class.java)?.adapter }
    private val capture by lazy { Capture(File(filesDir, "capture")) }
    private val merger = Merger()
    private val buttons = Buttons()
    private val counters = IntArray(256)
    private var running = false
    @Volatile private var lastStart = 0
    @Volatile private var engineOn = false
    private var ignored = 0

    private val bluetoothChanges = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { wake.trySend(Unit) }
    }

    override fun onBind(i: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        alive = true
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("link", "Bike connection", NotificationManager.IMPORTANCE_LOW))
        registerReceiver(bluetoothChanges, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (!goForeground()) { stopSelf(); return START_NOT_STICKY }
        wake.trySend(Unit)
        if (!running) {
            running = true
            Wake.disarm(this)
            scope.launch { keepConnected() }
            scope.launch {
                fun up() = Bike.link.value == LinkState.LIVE || Prefs.demo
                while (isActive) {
                    Recorder.onTick(System.currentTimeMillis(), up()); capture.flush(); delay(1000)
                    // Most of the day the bike is away: no timer then, or the phone pays for it in battery.
                    if (!Recorder.idle || up()) continue
                    val back = withTimeoutOrNull(Wake.STOP_AFTER_MS) { combine(Bike.link, Prefs.version) { _, _ -> up() }.first { it } }
                    if (back == null && Wake.maySleep(Bike.link.value) && Wake.on(this@BikeService) && Wake.arm(this@BikeService)) {
                        if (stopSelfResult(lastStart)) break // refused if a new start is on its way
                        Wake.disarm(this@BikeService)
                    }
                }
            }
            scope.launch { Prefs.version.collect { wake.trySend(Unit) } }
            scope.launch { Bike.link.collect { getSystemService(NotificationManager::class.java).notify(1, notification()) } }
            Meter.start(this, CoroutineScope(scope.coroutineContext + Dispatchers.Default))
        }
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        unregisterReceiver(bluetoothChanges)
        scope.cancel()
        super.onDestroy()
    }

    /** The location type is refused when started from the background without "allow all the time": go on without it. */
    private fun goForeground(): Boolean {
        val types = listOfNotNull(
            (ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION).takeIf { granted(ACCESS_FINE_LOCATION) },
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        return types.any { type ->
            runCatching { startForeground(1, notification(), type) }.onFailure { Log.w(TAG, "startForeground($type)", it) }.isSuccess
        }
    }

    private fun notification(): Notification = Notification.Builder(this, "link")
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle(if (Prefs.demo) "Demo mode" else Bike.link.value.text)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .build()

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Null when a connection may be attempted, otherwise the state to show. */
    private fun blocker(): LinkState? = when {
        !Prefs.linkEnabled || Prefs.demo -> LinkState.OFF
        Prefs.pairing() == null -> LinkState.NEEDS_SETUP
        !granted(BLUETOOTH_CONNECT) -> LinkState.NEEDS_PERMISSION
        adapter?.isEnabled != true -> LinkState.BLUETOOTH_OFF
        else -> null
    }

    private suspend fun keepConnected() = coroutineScope {
        var failures = 0
        while (isActive) {
            val blocked = blocker()
            if (blocked != null) {
                if (!Prefs.demo) Bike.link.value = blocked // in demo mode the demo owns the live state
                if (!Prefs.linkEnabled && !Prefs.demo) { stopSelf(); return@coroutineScope }
                failures = 0
                wake.receive()
                continue
            }
            var wasLive = false
            engineOn = false
            val pairing = Prefs.pairing()!!
            val session = launch {
                try {
                    session(pairing) { wasLive = true }
                } catch (e: TimeoutCancellationException) {
                    Log.i(TAG, "link ended: a step timed out")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) { // lost link, withdrawn permission, Bluetooth stack trouble: all mean "try again later"
                    Log.i(TAG, "link ended: $e")
                }
            }
            while (session.isActive) select {
                session.onJoin {}
                wake.onReceive { if (blocker() != null) session.cancelAndJoin() }
            }
            failures = if (wasLive) 0 else failures + 1
            if (blocker() == null) {
                val refused = Bike.link.value == LinkState.REFUSED
                val other = !refused && ignored >= IGNORED_LIMIT
                if (!refused) Bike.link.value = if (other) LinkState.OTHER_PHONE else LinkState.WAITING
                withTimeoutOrNull(if (other) OTHER_PHONE_PAUSE_MS else reconnectPause(refused, wasLive, engineOn, failures)) { wake.receive() }
            }
        }
    }

    @SuppressLint("MissingPermission") // blocker() checks it; a later withdrawal surfaces as SecurityException
    private suspend fun session(pairing: Pairing, onLive: () -> Unit) {
        val connected = CompletableDeferred<Unit>()
        val discovered = CompletableDeferred<Boolean>()
        val subscribed = CompletableDeferred<Boolean>()
        val mtu = CompletableDeferred<Int>()
        val lost = CompletableDeferred<Int>()
        val written = Channel<Boolean>(Channel.UNLIMITED)
        val incoming = Channel<ByteArray>(Channel.UNLIMITED)

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) connected.complete(Unit)
                else if (state == BluetoothProfile.STATE_DISCONNECTED) lost.complete(status)
            }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { discovered.complete(status == BluetoothGatt.GATT_SUCCESS) }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { subscribed.complete(status == BluetoothGatt.GATT_SUCCESS) }
            override fun onMtuChanged(g: BluetoothGatt, size: Int, status: Int) { mtu.complete(if (status == BluetoothGatt.GATT_SUCCESS) size else 23) }
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { written.trySend(status == BluetoothGatt.GATT_SUCCESS) }
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) { incoming.trySend(value) }
        }

        Bike.link.value = LinkState.WAITING
        // autoConnect: Android waits for the bike at low power, for as long as it takes.
        val gatt = adapter!!.getRemoteDevice(pairing.mac).connectGatt(this, true, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("connectGatt refused")
        val wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cockpit:link")
        val locations = getSystemService(LocationManager::class.java)
        val onLocation = LocationListener { Recorder.onLocation(it) }
        try {
            coroutineScope {
                launch { throw IOException("disconnected, status ${lost.await()}") }
                connected.await()
                wakeLock.acquire() // from here on: a sleeping phone must not stall the steps below
                Bike.link.value = LinkState.CONNECTING
                bond(gatt.device)
                delay(500) // stock pauses here too: services are not always ready at once
                if (!gatt.discoverServices() || !withTimeout(10_000) { discovered.await() }) throw IOException("service discovery failed")
                val service = gatt.getService(SERVICE) ?: throw IOException("bike service missing")
                val toBike = service.getCharacteristic(TO_BIKE) ?: throw IOException("write channel missing")
                val fromBike = service.getCharacteristic(FROM_BIKE) ?: throw IOException("notify channel missing")
                val cccd = fromBike.getDescriptor(CCCD) ?: throw IOException("notify descriptor missing")
                gatt.setCharacteristicNotification(fromBike, true)
                if (gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) != BluetoothStatusCodes.SUCCESS ||
                    !withTimeout(5_000) { subscribed.await() }
                ) throw IOException("could not subscribe")
                gatt.requestMtu(512)
                val size = withTimeoutOrNull(4_000) { mtu.await() } ?: 23 // stock carries on without it as well
                Bike.stats.value = LinkStats(mtu = size, capturing = Prefs.capture)

                val writeType = if (toBike.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE

                suspend fun write(start: Int, locals: List<Pair<Int, ByteArray>>) {
                    val counter = counters[start]++ and 0xFF
                    if (Prefs.capture) capture.frame(System.currentTimeMillis(), "tx", Frame(start, locals.toMap(), counter))
                    for (chunk in Frame.build(start, locals, counter).asList().chunked(size - 3)) {
                        if (gatt.writeCharacteristic(toBike, chunk.toByteArray(), writeType) != BluetoothStatusCodes.SUCCESS ||
                            !withTimeout(5_000) { written.receive() }
                        ) throw IOException("write failed")
                    }
                }

                val authReply = Channel<Boolean>(Channel.CONFLATED)
                merger.reset()
                buttons.reset()
                launch { receive(incoming, authReply) }

                Bike.link.value = LinkState.AUTHENTICATING
                suspend fun authenticate(full: Boolean): Boolean? {
                    write(AUTH, listOf(0x7F00 to authPayload(full, pairing.ccuId, pairing.passkey, pairing.phoneUuid)))
                    return withTimeoutOrNull(6_000) { authReply.receive() }
                }
                // Stock sends the short form, then the full one with the passkey. Once this bike has accepted the short form
                // the passkey is not sent again, so a device posing as the bike cannot collect it.
                var accepted = authenticate(full = false)
                if (accepted == true && !Prefs.shortKeyWorks) Prefs.set { putBoolean("shortOk", true) }
                ignored = if (accepted == null && Prefs.shortKeyWorks) ignored + 1 else 0
                if (accepted != true && (!Prefs.shortKeyWorks || Prefs.mayPairAgain)) {
                    Prefs.pairAgainUsed()
                    accepted = authenticate(full = true)
                    if (accepted == true) ignored = 0
                }
                if (accepted != true) {
                    Bike.link.value = if (accepted == false) LinkState.REFUSED else LinkState.WAITING
                    throw IOException(if (accepted == false) "refused" else "no answer to the key")
                }

                onLive()
                val outbox = Channel<Pair<Int, List<Pair<Int, ByteArray>>>>(7) // stock's buffer size
                Bike.send = { start, locals -> start in SENDABLE && outbox.trySend(start to locals).isSuccess }
                Bike.link.value = LinkState.LIVE
                if (granted(ACCESS_FINE_LOCATION)) {
                    val provider = if (LocationManager.FUSED_PROVIDER in locations.allProviders) LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER
                    locations.requestLocationUpdates(provider, LocationRequest.Builder(1000).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY).build(), one.asExecutor(), onLocation)
                }
                for ((start, locals) in outbox) write(start, locals)
            }
        } finally {
            Bike.send = { _, _ -> false }
            locations.removeUpdates(onLocation)
            if (wakeLock.isHeld) wakeLock.release()
            Bike.telemetry.value = null
            if (Bike.link.value != LinkState.REFUSED) Bike.link.value = LinkState.WAITING
            capture.close()
            runCatching { gatt.disconnect(); gatt.close() }
        }
    }

    /** Ends the session when the bike goes quiet. Stock allows 4 s once streaming; authentication has its own time limit. */
    private suspend fun receive(incoming: Channel<ByteArray>, authReply: Channel<Boolean>) {
        val frames = Reassembler { if (Prefs.capture) capture.dropped(System.currentTimeMillis(), it) }
        while (true) {
            val live = Bike.link.value == LinkState.LIVE
            val bytes = withTimeoutOrNull(4_000) { incoming.receive() }
            if (bytes == null) { if (live) throw IOException("no data for 4 s") else continue }
            val now = System.currentTimeMillis()
            val ready = frames.append(bytes)
            for (f in ready) {
                if (Prefs.capture) capture.frame(now, "rx", f)
                when (f.start) {
                    AUTH_REPLY -> f.locals[0x7F01]?.firstOrNull()?.let { authReply.trySend(it.toInt() == 1) }
                    0x59, 0x6A -> {
                        if (f.start == 0x6A) { Bike.info.value = decodeInfo(f, Bike.info.value); Bike.info.value.model?.let(Prefs::saveModel) }
                        val life = decodeLifetime(f, Bike.lifetime.value)
                        if (life != Bike.lifetime.value) { Bike.lifetime.value = life; Prefs.saveLifetime(life) }
                        Recorder.onRecords(now, decodeTrip(f), records(f))
                    }
                    0x6B, 0x6C -> {
                        authReply.trySend(true) // it only streams to a phone it has accepted
                        val t = merger.merge(decode(f), now)
                        t[Metric.RPM]?.let { engineOn = it > 0 }
                        Bike.publish(t)
                        Recorder.onTelemetry(t)
                        buttons.read(f).forEach { Bike.buttons.tryEmit(it) }
                    }
                }
            }
            val s = Bike.stats.value
            Bike.stats.value = s.copy(good = s.good + ready.size, bad = frames.bad, lastFrameMs = if (ready.isEmpty()) s.lastFrameMs else now, capturing = Prefs.capture)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun bond(device: BluetoothDevice) {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return
        if (device.bondState == BluetoothDevice.BOND_NONE && !device.createBond()) throw IOException("could not start pairing")
        withTimeout(40_000) { // the owner may have to confirm a system dialog
            while (device.bondState != BluetoothDevice.BOND_BONDED) delay(300)
        }
    }

    companion object {
        @Volatile var alive = false; private set
        /** Safe to call at any time and more than once. Call it again after permissions or link settings change. */
        fun start(c: Context) {
            if (!Prefs.linkEnabled && !Prefs.demo) { Bike.link.value = LinkState.OFF; return }
            if (c.checkSelfPermission(BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                if (!Prefs.demo) Bike.link.value = LinkState.NEEDS_PERMISSION
                return
            }
            runCatching { c.startForegroundService(Intent(c, BikeService::class.java)) }.onFailure { Log.w(TAG, "start", it) }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { if (i.action == Intent.ACTION_BOOT_COMPLETED || i.action == Intent.ACTION_MY_PACKAGE_REPLACED) BikeService.start(c) }
}
