package dev.fz.cockpit.meter

import android.Manifest.permission.ANSWER_PHONE_CALLS
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.location.LocationManager
import android.os.BatteryManager
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.KeyEvent
import dev.fz.cockpit.core.Bike
import dev.fz.cockpit.core.Button
import dev.fz.cockpit.core.LinkState
import dev.fz.cockpit.core.Metric
import dev.fz.cockpit.core.Store
import dev.fz.cockpit.core.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.LocalDateTime

/** Started and stopped by BikeService through its scope; sends to the bike only while LIVE and Prefs.meterEnabled. */
object Meter {
    val state = MeterState()
    @Volatile private var due: List<Pair<String, String>> = emptyList()
    private var dueShown = 0L
    @Volatile private var weather: Weather? = null
    val active get() = Bike.link.value == LinkState.LIVE && Prefs.meterEnabled

    fun start(c: Context, scope: CoroutineScope) {
        val app = c.applicationContext
        // Buttons work with the display feature off, but only from an authenticated bike.
        scope.launch { Bike.buttons.collect { if (Bike.link.value == LinkState.LIVE) runCatching { press(app, it) } } }
        // What is due is shown once per connection, when the ignition comes on, not while riding.
        scope.launch {
            Bike.link.collect { l ->
                if (l != LinkState.LIVE) return@collect
                due = runCatching { Cards.due(System.currentTimeMillis()) }.getOrDefault(emptyList())
                delay(5_000)
                val now = System.currentTimeMillis()
                if (active && now - dueShown > 30 * 60_000) due.firstOrNull()?.let {
                    dueShown = now
                    state.message(it.first, it.second, intArrayOf(3)) }
            }
        }
        scope.launch(Dispatchers.IO) {
            while (true) {
                if (!active || !Prefs.weather) { weather = null; until { active && Prefs.weather } }
                val here = runCatching { app.getSystemService(LocationManager::class.java).getLastKnownLocation(LocationManager.FUSED_PROVIDER) }.getOrNull() // null without permission
                weather = here?.let { runCatching { WeatherFeed.fetch(it.latitude, it.longitude) }.getOrNull() } // offline: dashes, not old weather
                delay(if (weather == null) 60_000 else 1_800_000)
            }
        }
        scope.launch {
            var tick = 0
            val steady = Steady()
            while (true) {
                if (!active) { until { active }; state.dropPending(); steady.reset(); tick = 0 } // what came in meanwhile is old news
                // Stock streams all three all the time (navigation and calls each second, media every other), spread out.
                val t = Bike.telemetry.value
                val playing = music(app)
                val music = if (playing.playing || !Prefs.rideInfo) playing.also { steady.reset() } else {
                    val ride = Store.rides.live.value; val temp = t?.get(Metric.ENGINE_TEMP)
                    steady.hold(Cards.rideInfo(ride, temp, due.firstOrNull()?.let { "${it.first} ${it.second}" }), (ride == null) to (temp == null), System.currentTimeMillis())
                }
                if (Cards.hot(t?.get(Metric.ENGINE_TEMP), Prefs.tempLimit)) state.message("Engine hot", "${t!![Metric.ENGINE_TEMP]!!.toInt()}°C, limit ${Prefs.tempLimit}", intArrayOf(3))
                Bike.send(MeterFrames.NAVI, MeterFrames.navi(state.nav.takeIf { Prefs.mirrorNavigation }, music.playing, weather.takeIf { Prefs.weather }))
                delay(330)
                Bike.send(MeterFrames.TEL, MeterFrames.tel(state.nextTel()))
                delay(330)
                if (tick++ % 2 == 0) Bike.send(MeterFrames.MEDIA, MeterFrames.media(LocalDateTime.now(), battery(app), signal(app), headset(app), state.takeFlags(), music))
                delay(340)
            }
        }
    }

    /** Waits without a timer: the bike is away most of the day. */
    private suspend fun until(ready: () -> Boolean) { combine(Bike.link, Prefs.version) { _, _ -> ready() }.first { it } }

    /** The stock "notification removed" signal, for every message slot. */
    fun clearMessages() = state.messageGone(intArrayOf(3, 4, 5))

    fun test() = state.message("Test message", "Oil change due in 160 km. Tyres and chain look fine.", intArrayOf(3))

    private fun music(c: Context): Music {
        val sessions = try {
            c.getSystemService(MediaSessionManager::class.java).getActiveSessions(NotificationRelay.component(c))
        } catch (_: SecurityException) { return Music() } // notification access not granted
        val s = sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: sessions.firstOrNull() ?: return Music()
        fun get(key: String) = s.metadata?.getString(key).orEmpty()
        return Music(MeterText.label(get(MediaMetadata.METADATA_KEY_TITLE)), MeterText.label(get(MediaMetadata.METADATA_KEY_ARTIST)), MeterText.label(get(MediaMetadata.METADATA_KEY_ALBUM)), s.playbackState?.state == PlaybackState.STATE_PLAYING)
    }

    private fun battery(c: Context) = c.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    private fun signal(c: Context) = runCatching { c.getSystemService(TelephonyManager::class.java).signalStrength?.level }.getOrNull() ?: 0

    private fun headset(c: Context) = c.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }

    @Suppress("DEPRECATION") // no replacement exists for an app that is not the dialer
    private fun press(c: Context, b: Button) {
        val audio = c.getSystemService(AudioManager::class.java)
        fun key(code: Int) { audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)); audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)) }
        val telecom = c.getSystemService(TelecomManager::class.java)
        val mayAnswer = c.checkSelfPermission(ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        when (b) {
            Button.NEXT -> key(KeyEvent.KEYCODE_MEDIA_NEXT)
            Button.PREVIOUS -> key(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            Button.PLAY_PAUSE -> key(if (audio.isMusicActive) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY)
            Button.VOLUME_UP -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            Button.VOLUME_DOWN -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            Button.CALL_ANSWER -> if (mayAnswer) telecom.acceptRingingCall()
            Button.CALL_END -> if (mayAnswer) telecom.endCall()
        }
    }
}
