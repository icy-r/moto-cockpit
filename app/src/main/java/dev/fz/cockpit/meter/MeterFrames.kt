package dev.fz.cockpit.meter

import java.time.LocalDateTime

typealias Locals = List<Pair<Int, ByteArray>>

/** Tenths of [unit], as the meter expects. Units are the stock codes. */
data class Distance(val tenths: Int, val unit: Int) {
    val metres get() = tenths / 10.0 * when (unit) { KM -> 1000.0; FT -> 0.3048; MI -> 1609.344; else -> 1.0 }
    companion object { const val M = 0; const val KM = 1; const val FT = 2; const val MI = 3 }
}

data class Nav(
    val instruction: String,
    val icon: Int = MeterFrames.NO_ICON,
    val next: Distance? = null,
    val minutesLeft: Int = 0,
    val left: Distance? = null,
    val rerouting: Boolean = false,
    /** Roundabout exit number, 0 when none. */
    val exit: Int = 0,
)

data class Music(val title: String = "", val artist: String = "", val album: String = "", val playing: Boolean = false)

data class Tel(val number: String = "", val caller: String = "", val title: String = "", val text: String = "", val sender: String = "", val sequence: Int = 0)

/**
 * Phone-to-meter payloads. Each starts from the stock app's idle pattern and only known fields are changed,
 * so weather, language, QR and above all the trip-reset bits (0x059D byte 2, top two bits) stay as stock sends them.
 */
object MeterFrames {
    const val NAVI = 0x60
    const val TEL = 0x61
    const val MEDIA = 0x62
    const val NO_ICON = 0xFF

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    fun navi(nav: Nav?, musicPlaying: Boolean, weather: Weather? = null): Locals {
        val turn = bytes(0, NO_ICON, 0, 0, NO_ICON, 0, 0, 0)
        val trip = ByteArray(8)
        if (nav != null) {
            turn[0] = (((if (nav.rerouting) 3 else 1) shl 4) or (nav.exit and 15)).toByte()
            turn[1] = nav.icon.toByte()
            nav.next?.let { turn.putShort(2, it.tenths); turn[7] = (it.unit shl 6).toByte() }
            val min = nav.minutesLeft.coerceIn(0, 4094)
            trip[0] = (min shr 4).toByte()
            trip[1] = (((min and 15) shl 4) or ((nav.left?.unit ?: 0) shl 2)).toByte()
            nav.left?.let { trip.putShort(2, it.tenths) }
        }
        return listOf(
            0x0592 to turn,
            0x0593 to trip,
            0x0594 to bytes(
                ((weather?.icon ?: 63) shl 2) or (if (musicPlaying) 1 else 0),
                ((weather?.rainPercent?.let { (it / 10).coerceIn(0, 10) } ?: 15) shl 4) or (weather?.windMs?.coerceIn(0, 14) ?: 15),
                0, ((weather?.tempC?.coerceIn(-63, 63) ?: 64) + 63) shl 1, 0x55, 0x55, 0x55, 0x55),
            0x0595 to byteArrayOf(0) + text(nav?.instruction.orEmpty(), 30),
            0x0598 to ByteArray(8) { 0x55 },
        )
    }

    fun tel(t: Tel): Locals {
        val seq = byteArrayOf(t.sequence.toByte())
        return listOf(
            0x058C to text(t.number, 15),
            0x058D to text(t.caller, 15),
            0x058E to seq + text(t.title, 15),
            0x058F to seq + text(t.text, 15),
            0x0591 to seq + text(t.sender, 15),
        )
    }

    /** [flags]: the eight 2-bit notification slots, 1-based slot n at index n-1. */
    fun media(now: LocalDateTime, battery: Int, signal: Int, headset: Boolean, flags: IntArray, music: Music): Locals {
        val clock = bytes(0, 0, now.monthValue, now.dayOfMonth, now.hour, now.minute, now.second, battery.coerceIn(0, 100) shl 1)
        clock.putShort(0, now.year)
        fun pack(i: Int) = (0..3).fold(0) { acc, k -> (acc shl 2) or (flags[i + k] and 3) }
        return listOf(
            0x058A to clock,
            0x058B to bytes(pack(0), pack(4), if (headset) 0x80 else 0, 0x55, 0x55, 0x55, 0x55, signal.coerceIn(0, 4) shl 4),
            0x059A to text(music.artist, 15),
            0x059B to text(music.album, 15),
            0x059C to text(music.title, 15),
            0x059D to bytes(0, 0xF8, 0x30, 0x55, 0xFF, 0xFF, 0xFF, 0xFF),
            0x059E to ByteArray(8) { -1 },
        )
    }

    /** UTF-16BE, zero padded. Like stock, text over the limit is cut to one character less than it. */
    fun text(s: String, max: Int): ByteArray {
        var cut = if (s.length > max) s.substring(0, max - 1) else s
        if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut = cut.dropLast(1) // never send half an emoji
        return cut.toByteArray(Charsets.UTF_16BE).copyOf(max * 2)
    }

    private fun ByteArray.putShort(at: Int, v: Int) {
        val c = v.coerceIn(0, 0xFFFF)
        this[at] = (c shr 8).toByte(); this[at + 1] = c.toByte()
    }
}
