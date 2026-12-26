package dev.fz.cockpit.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

enum class LinkState(val text: String) {
    OFF("Off"),
    NEEDS_SETUP("Not paired yet"),
    NEEDS_PERMISSION("Needs permission"),
    BLUETOOTH_OFF("Bluetooth is off"),
    WAITING("Waiting for the bike"),
    CONNECTING("Connecting"),
    AUTHENTICATING("Checking the key"),
    LIVE("Connected"),
    REFUSED("Refused by the bike"),
    OTHER_PHONE("Bike not answering"),
}

data class LinkStats(val good: Long = 0, val bad: Long = 0, val mtu: Int = 23, val lastFrameMs: Long = 0, val capturing: Boolean = false)

/** Static records from 0x6A. */
data class BikeInfo(val vin: String? = null, val model: String? = null, val software: String? = null)

/** Counters the bike keeps for its whole life. They arrive on every connection, so nobody has to type them. */
data class Lifetime(val starts: Int? = null, val engineSecondsA: Long? = null, val engineSecondsB: Long? = null, val keyOns: Int? = null) {
    /** Summed running-region counters. Seconds is inferred: it gives a sane average speed and stays below the powered-on time. */
    val engineHours: Double? get() = if (engineSecondsA != null && engineSecondsB != null) (engineSecondsA + engineSecondsB) / 3600.0 else null
}

enum class Button { NEXT, PREVIOUS, PLAY_PAUSE, VOLUME_UP, VOLUME_DOWN, CALL_ANSWER, CALL_END }

/** Process-wide live state. link/ writes it, everyone else only reads. */
object Bike {
    val link = MutableStateFlow(LinkState.OFF)
    val stats = MutableStateFlow(LinkStats())
    val info = MutableStateFlow(BikeInfo())
    val lifetime = MutableStateFlow(Lifetime())
    val telemetry = MutableStateFlow<Telemetry?>(null)
    /** Metrics that have ever arrived in this process. */
    val seen = MutableStateFlow<Set<Metric>>(emptySet())
    val buttons = MutableSharedFlow<Button>(extraBufferCapacity = 16)

    /** Set by link/ while LIVE. meter/ calls it with (start byte, locals); returns false when not connected. */
    @Volatile var send: (Int, List<Pair<Int, ByteArray>>) -> Boolean = { _, _ -> false }

    fun publish(t: Telemetry) {
        telemetry.value = t
        if (!seen.value.containsAll(t.values.keys)) seen.value += t.values.keys
    }
}
