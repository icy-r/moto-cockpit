package dev.fz.cockpit.link

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageManager
import android.util.Log
import dev.fz.cockpit.core.LinkState
import dev.fz.cockpit.core.Prefs

/**
 * While the bike is away the app may stop altogether: Android keeps a low-power scan running for it and starts it when the bike is seen.
 * The companion approval is what lets the app start its service from the background. Android's own presence watching is not used:
 * on Android 16 it stopped scanning for good once the bike had been connected (seen on the Pixel, 2026-12-26).
 */
object Wake {
    /** Long enough for the bike's radio to go quiet after key-off, so that it does not wake the app straight away. */
    const val STOP_AFTER_MS = 120_000L

    fun supported(c: Context) = c.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)
    private fun manager(c: Context) = c.getSystemService(CompanionDeviceManager::class.java)
    private fun scanner(c: Context): BluetoothLeScanner? = c.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner // null while Bluetooth is off

    /** Only for the bike that is paired now: approval given for an earlier one does not count. */
    fun on(c: Context) = Prefs.wake && supported(c) && Prefs.pairing()?.mac.let { mac -> mac != null && manager(c).myAssociations.any { it.isFor(mac) } }
    private fun AssociationInfo.isFor(mac: String) = deviceMacAddress?.toString().equals(mac, ignoreCase = true)

    /** Android asks the owner once. [ask] shows that question, [done] gets null or what went wrong. */
    fun turnOn(c: Context, ask: (IntentSender) -> Unit, done: (String?) -> Unit) {
        val mac = Prefs.pairing()?.mac?.uppercase()?.takeIf(BluetoothAdapter::checkBluetoothAddress) ?: return done("Pair the bike first")
        val m = manager(c)
        fun approved() { Prefs.set { putBoolean("wake", true) }; done(null) }
        if (m.myAssociations.any { it.isFor(mac) }) return approved()
        val request = AssociationRequest.Builder().setSingleDevice(true).addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(mac).build()).build()
        try {
            m.associate(request, c.mainExecutor, object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(sender: IntentSender) = ask(sender)
                override fun onAssociationCreated(a: AssociationInfo) = approved()
                override fun onFailure(error: CharSequence?) = done("Not turned on. ${error ?: ""}".trim())
            })
        } catch (e: RuntimeException) { done("Not turned on. ${e.message.orEmpty()}") }
    }

    fun turnOff(c: Context) {
        Prefs.set { putBoolean("wake", false) }
        disarm(c)
        if (supported(c)) manager(c).let { m -> m.myAssociations.forEach { a -> runCatching { m.disassociate(a.id) }.onFailure { Log.w("Wake", "disassociate", it) } } }
    }

    /** Only while plainly waiting. With Bluetooth off there is no scan to leave behind, so the app stays. */
    fun maySleep(link: LinkState) = link == LinkState.WAITING

    // Mutable: Android puts the scan result into it. The intent names our own receiver, so nobody else can be reached with it.
    private fun intent(c: Context) = PendingIntent.getBroadcast(c, 0, Intent(c, WakeReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)

    /** True when Android has taken over the watching. By address and by name: an address filter takes the bike's for a public one, which it is not. */
    @SuppressLint("MissingPermission")
    fun arm(c: Context): Boolean = runCatching {
        val mac = Prefs.pairing()!!.mac.uppercase()
        val name = c.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(mac).name
        val filters = listOfNotNull(ScanFilter.Builder().setDeviceAddress(mac).build(), name?.let { ScanFilter.Builder().setDeviceName(it).build() })
        disarm(c)
        scanner(c)!!.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), intent(c)) == 0
    }.onFailure { Log.w("Wake", "arm", it) }.getOrDefault(false).also { Log.i("Wake", "watching: $it") }

    @SuppressLint("MissingPermission")
    fun disarm(c: Context) { runCatching { scanner(c)?.stopScan(intent(c)) } }

    /** Force-stopping the app or switching Bluetooth off ends the scan. This puts it back when Android restarts the process, or Bluetooth returns. */
    fun keepWatch(app: Context) {
        fun check() { if (!BikeService.alive && on(app)) arm(app) } // if the service is about to start, it ends the scan again
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) check() }
        }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        check()
    }
}

/** Android calls this when the bike is seen, whether or not the app is running. */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val seen = i.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java).orEmpty()
        if (BikeService.alive || !Wake.on(c) || seen.none { it.device.address.equals(Prefs.pairing()?.mac, ignoreCase = true) }) return
        Log.i("Wake", "the bike is here")
        Prefs.set { putLong("woken", System.currentTimeMillis()) }
        BikeService.start(c) // it ends the scan once it runs, so a failed start is tried again at the next sighting
    }
}
