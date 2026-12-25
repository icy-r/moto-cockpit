package dev.fz.cockpit.meter

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** [icon] is the meter's own code. The meter shows dashes for everything unless the icon is valid. */
data class Weather(val icon: Int, val tempC: Int, val windMs: Int, val rainPercent: Int?)

/** Open-Meteo: free, no account. It is told the position to about 1 km, never the exact spot. Off unless the owner turns it on. */
object WeatherFeed {
    fun url(lat: Double, lon: Double) = String.format(
        Locale.US, "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f&current=temperature_2m,weather_code,wind_speed_10m,is_day&hourly=precipitation_probability&forecast_hours=2&wind_speed_unit=ms", lat, lon,
    )

    fun fetch(lat: Double, lon: Double): Weather? {
        val c = URL(url(lat, lon)).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 10_000; c.readTimeout = 10_000
            c.setRequestProperty("User-Agent", "android-app")
            if (c.responseCode == 200) parse(c.inputStream.bufferedReader().readText()) else null
        } finally { c.disconnect() }
    }

    fun parse(json: String): Weather? {
        val j = JSONObject(json)
        val now = j.getJSONObject("current")
        val rain = j.optJSONObject("hourly")?.optJSONArray("precipitation_probability")
        return Weather(
            icon(now.getInt("weather_code"), now.getInt("is_day") == 1) ?: return null,
            Math.round(now.getDouble("temperature_2m")).toInt(), Math.round(now.getDouble("wind_speed_10m")).toInt(),
            rain?.let { r -> (0 until r.length()).filter { !r.isNull(it) }.maxOfOrNull { r.getInt(it) } },
        )
    }

    /** WMO weather code to the bike's own icon number. */
    fun icon(wmo: Int, day: Boolean): Int? = when (wmo) {
        0 -> if (day) 0 else 48
        1 -> if (day) 1 else 49
        2 -> if (day) 2 else 50
        3 -> 22
        45, 48 -> 11
        51, 53, 61 -> 16
        55, 63 -> 3
        65, 82 -> 17
        80, 81 -> 13
        56, 57, 66, 67, 85, 86 -> 7
        71, 77 -> 18
        73 -> 4
        75 -> 19
        95, 96, 99 -> 6
        else -> null
    }
}
