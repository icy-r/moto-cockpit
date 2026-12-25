package dev.fz.cockpit.core

/** Every value the bike may send. A metric missing from [Telemetry.values] was not sent: never show it as 0. */
enum class Metric(val label: String, val unit: String, val decimals: Int = 0) {
    SPEED("Speed", "km/h"),
    RPM("Engine speed", "rpm"),
    THROTTLE("Throttle", "%"),
    GRIP("Throttle grip", "%"),
    GEAR("Gear, estimated", ""),
    ENGINE_TEMP("Engine temp", "°C"),
    AIR_TEMP("Intake air", "°C"),
    BATTERY("Battery", "V", 1),
    ODO("Odometer", "km", 1),
    LOAD("Engine load", "%"),
    INJECTED("Fuel injected", "ml", 2),
    INJECTION_TIME("Injection time", "ms", 1),
    IGNITION("Ignition timing", "°"),
    INTAKE_PRESSURE("Intake pressure", "kPa"),
    ATMOSPHERE("Air pressure", "kPa"),
    O2("O2 sensor", "V", 2),
    FUEL_TRIM_SHORT("Fuel trim, short", "%", 1),
    FUEL_TRIM_LONG("Fuel trim, long", "%", 1),
    ISC("Idle valve", "%", 1),
    BRAKE("Brake", ""),
    BRAKE_FRONT("Front brake pressure", "bar", 1),
    BRAKE_REAR("Rear brake pressure", "bar", 1),
    ABS_FRONT("ABS front active", ""),
    ABS_REAR("ABS rear active", ""),
    TC_ACTIVE("Traction control active", ""),
    TC_MODE("Traction control mode", ""),
    RIDE_MODE("Engine mode", ""),
    FI_LAMP("Engine warning lamp", ""),
    FAULTS("Active faults", ""),
    FAULT_CODE("Fault code", ""),
}

data class Telemetry(val timeMs: Long, val values: Map<Metric, Double>) {
    operator fun get(m: Metric): Double? = values[m]
}
