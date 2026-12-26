package dev.fz.cockpit.core

import android.net.Uri
import kotlinx.coroutines.flow.StateFlow

enum class RideKind { RIDE, WARMUP }

data class Ride(
    val id: Long, val startMs: Long, val endMs: Long, val kind: RideKind,
    val distanceKm: Double, val movingMs: Long, val idleMs: Long,
    val avgSpeed: Double, val maxSpeed: Double, val maxRpm: Double,
    /** Estimated from the bike's injection counter, already corrected by [RideStore.fuelFactor]. */
    val fuelL: Double?,
    val maxTemp: Double?, val restingVolts: Double?, val minVolts: Double?,
    val hardBrakes: Int, val best0to60Ms: Long?, val startOdo: Double?, val endOdo: Double?,
    val hasRoute: Boolean, val note: String,
) {
    val kmPerL: Double? get() = fuelL?.takeIf { it > 0.02 && distanceKm > 0.5 }?.let { distanceKm / it }
    val durationMs get() = endMs - startMs
}

data class Sample(val tMs: Long, val values: Map<Metric, Double>, val lat: Double?, val lon: Double?)

/** The ride being recorded right now. */
data class LiveRide(val id: Long, val startMs: Long, val distanceKm: Double, val movingMs: Long, val maxSpeed: Double, val fuelL: Double?, val hasGps: Boolean)

data class ServiceItem(val id: Long, val name: String, val everyKm: Int?, val everyDays: Int?, val lastKm: Double?, val lastMs: Long?) {
    val isSet get() = (everyKm != null && lastKm != null) || (everyDays != null && lastMs != null)
    fun kmLeft(odo: Double?): Double? = if (everyKm != null && lastKm != null && odo != null) lastKm + everyKm - odo else null
    fun daysLeft(nowMs: Long): Double? = if (everyDays != null && lastMs != null) everyDays - (nowMs - lastMs) / 86_400_000.0 else null
    /** 0 = just serviced, 1 = due. Whichever of distance and time is closer. Null when it cannot be known. */
    fun used(odo: Double?, nowMs: Long): Double? = listOfNotNull(
        kmLeft(odo)?.let { 1 - it / everyKm!! }, daysLeft(nowMs)?.let { 1 - it / everyDays!! },
    ).maxOrNull()
}

data class ServiceRecord(val id: Long, val itemId: Long, val itemName: String, val ms: Long, val odo: Double?, val cost: Double?, val note: String)
data class Fill(val id: Long, val ms: Long, val odo: Double, val litres: Double, val cost: Double?, val full: Boolean)
data class Fault(val id: Long, val ms: Long, val code: Int, val odo: Double?, val snapshot: Map<Metric, Double>)
/** What the bike itself measured between one key-on and key-off. It reports it the next time it is switched on. */
data class BikeTrip(val reportedMs: Long, val fuelMl: Double, val km: Double) {
    val kmPerL: Double? get() = if (fuelMl > 20 && km > 0.5) km / (fuelMl / 1000) else null
}
/** One number in the bike's own records that moved between the last two times they were read. */
data class CounterChange(val record: Int, val position: Int, val before: Long, val after: Long)
data class Parked(val lat: Double, val lon: Double, val ms: Long, val accuracyM: Float)

enum class Level { OK, WATCH, ACT, LEARNING }
data class Insight(val title: String, val text: String, val level: Level)
data class Totals(val rides: Int, val km: Double, val movingMs: Long, val fuelL: Double?, val maxSpeed: Double)

interface RideStore {
    /** Bumped whenever stored data changes; re-query on change. */
    val version: StateFlow<Int>
    val live: StateFlow<LiveRide?>

    suspend fun rides(fromMs: Long = 0, toMs: Long = Long.MAX_VALUE, includeWarmups: Boolean = false): List<Ride>
    suspend fun ride(id: Long): Ride?
    /** Evenly thinned to at most [max] points. */
    suspend fun samples(rideId: Long, max: Int = 2000): List<Sample>
    suspend fun totals(fromMs: Long, toMs: Long): Totals
    suspend fun setNote(rideId: Long, note: String)
    suspend fun deleteRide(rideId: Long)

    suspend fun odometer(): Double?
    suspend fun parked(): Parked?
    suspend fun insights(): List<Insight>

    suspend fun serviceItems(): List<ServiceItem>
    suspend fun saveServiceItem(item: ServiceItem) // id 0 = new
    suspend fun deleteServiceItem(id: Long)
    suspend fun markServiced(itemId: Long, ms: Long, odo: Double?, cost: Double?, note: String)
    suspend fun serviceHistory(): List<ServiceRecord>

    suspend fun fills(): List<Fill>
    suspend fun addFill(ms: Long, odo: Double, litres: Double, cost: Double?, full: Boolean)
    suspend fun deleteFill(id: Long)
    /** Correction learned from full-to-full fills. Null until two full fills exist: label fuel "estimated". */
    suspend fun fuelFactor(): Double?

    suspend fun faults(): List<Fault>

    suspend fun bikeTrips(): List<BikeTrip>
    /** Total time the bike's computer has been powered. */
    suspend fun poweredSeconds(): Long?
    /** Counters nobody has explained yet that moved since the time before. */
    suspend fun unknownChanges(): List<CounterChange>

    /** Files ready to share through FileProvider. */
    suspend fun exportCsv(rideId: Long): Uri
    suspend fun exportGpx(rideId: Long): Uri
    suspend fun backup(): Uri
    /** Adds what is missing here and removes nothing. Throws [OtherBike] unless it is this bike's backup or [anyBike] is set. */
    suspend fun importBackup(from: Uri, anyBike: Boolean = false): Added
}

/** [unfinished] rides were still being recorded when the backup was made, and were left out. */
data class Added(val rides: Int, val other: Int, val unfinished: Int)
/** Not [certain]: the backup or this phone does not say which bike it belongs to. */
class OtherBike(val certain: Boolean) : Exception()

object Store { lateinit var rides: RideStore }
