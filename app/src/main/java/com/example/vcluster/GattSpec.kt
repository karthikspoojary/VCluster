package com.example.vcluster

import java.util.UUID
import kotlin.math.roundToInt

/** Matches the Vcluster firmware. All payloads are plain text. Do not change without the firmware. */
object GattSpec {
    const val DEVICE_NAME = "Vcluster"

    val SERVICE: UUID = UUID.fromString("12345678-1234-1234-1234-123456789abc")
    val BATTERY: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab1")
    val FUEL: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab2")
    val NAV: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab3")
    val SPEED: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab4")
    val ROADS: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab5")
    val ROUTE: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab6")
    val POSITION: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab7")
    val CONTROL: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab8")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // Same thresholds and assumptions as the firmware
    const val LOW_BATTERY_MV = 11_000   // low when below
    const val LOW_FUEL_PERCENT = 15     // low when at or below
    const val TANK_LITRES = 40
    const val KM_PER_LITRE = 15

    fun isLowBattery(mv: Int?) = mv != null && mv < LOW_BATTERY_MV
    fun isLowFuel(percent: Int?) = percent != null && percent <= LOW_FUEL_PERCENT
    fun rangeKm(fuelPercent: Int): Int =
        (fuelPercent / 100f * TANK_LITRES * KM_PER_LITRE).roundToInt()

    /** The app keeps all of these for its own screens; the cluster understands four. */
    enum class Maneuver(val code: Int) {
        CLEAR(0), STRAIGHT(1), LEFT(2), RIGHT(3), SLIGHT_LEFT(4),
        SLIGHT_RIGHT(5), U_TURN(6), ROUNDABOUT(7), ARRIVED(8)
    }

    /** "LEFT,200", "RIGHT,500", "STRAIGHT,1000", "UTURN,50" or "CLEAR". The street is not sent. */
    fun encodeNav(maneuver: Maneuver, distanceMetres: Int, street: String): ByteArray {
        val text = when (maneuver) {
            Maneuver.CLEAR, Maneuver.ARRIVED -> "CLEAR"
            else -> {
                val word = when (maneuver) {
                    Maneuver.LEFT, Maneuver.SLIGHT_LEFT -> "LEFT"
                    Maneuver.RIGHT, Maneuver.SLIGHT_RIGHT -> "RIGHT"
                    Maneuver.U_TURN -> "UTURN"
                    else -> "STRAIGHT"   // straight and roundabout
                }
                "$word,${distanceMetres.coerceIn(0, 999_999)}"
            }
        }
        return text.toByteArray(Charsets.UTF_8)
    }

    /** Speed as text, 0 to 300. */
    fun encodeSpeed(kmh: Int): ByteArray =
        kmh.coerceIn(0, 300).toString().toByteArray(Charsets.UTF_8)

    fun decodeFuel(data: ByteArray): Int? =
        String(data, Charsets.UTF_8).trim { it <= ' ' }.toIntOrNull()?.takeIf { it in 0..100 }

    /** "12.40" gives 12400 millivolts. */
    fun decodeBatteryMv(data: ByteArray): Int? =
        String(data, Charsets.UTF_8).trim { it <= ' ' }.toFloatOrNull()
            ?.let { (it * 1000f).roundToInt() }?.takeIf { it in 0..30_000 }
}
