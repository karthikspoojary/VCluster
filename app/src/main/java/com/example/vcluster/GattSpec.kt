package com.example.vcluster

import java.util.UUID
import kotlin.math.roundToInt

/**
 * Matches the cluster firmware ("Smart_Cluster"). The protocol is plain ASCII text:
 *  - Navigation write: "CLEAR", or "<STRAIGHT|LEFT|RIGHT|UTURN>,<metres>"
 *  - Speed write: km/h as digits, 0 to 300
 *  - Fuel notify: percent as digits, e.g. "65"
 *  - Battery notify: volts with decimals, e.g. "12.40"
 * Do not change values without updating the firmware.
 */
object GattSpec {
    const val DEVICE_NAME = "Smart_Cluster"

    val SERVICE: UUID = UUID.fromString("12345678-1234-1234-1234-123456789abc")
    val BATTERY: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab1")
    val FUEL: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab2")
    val NAV: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab3")
    val SPEED: UUID = UUID.fromString("12345678-1234-1234-1234-123456789ab4")

    /** Standard Client Characteristic Configuration Descriptor, needed to enable notifications. */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** The app keeps all of these for its own screens; the cluster only understands four. */
    enum class Maneuver(val code: Int) {
        CLEAR(0),
        STRAIGHT(1),
        LEFT(2),
        RIGHT(3),
        SLIGHT_LEFT(4),
        SLIGHT_RIGHT(5),
        U_TURN(6),
        ROUNDABOUT(7),
        ARRIVED(8)
    }

    /** Navigation text, for example "RIGHT,250". The street name is not sent. */
    fun encodeNav(maneuver: Maneuver, distanceMetres: Int, street: String): ByteArray {
        val text = when (maneuver) {
            Maneuver.CLEAR, Maneuver.ARRIVED -> "CLEAR"
            else -> {
                val word = when (maneuver) {
                    Maneuver.LEFT, Maneuver.SLIGHT_LEFT -> "LEFT"
                    Maneuver.RIGHT, Maneuver.SLIGHT_RIGHT -> "RIGHT"
                    Maneuver.U_TURN -> "UTURN"
                    else -> "STRAIGHT" // straight and roundabout
                }
                "$word,${distanceMetres.coerceIn(0, 999_999)}"
            }
        }
        return text.toByteArray(Charsets.US_ASCII)
    }

    /** Speed text, for example "45". */
    fun encodeSpeed(kmh: Int): ByteArray =
        kmh.coerceIn(0, 300).toString().toByteArray(Charsets.US_ASCII)

    /** Fuel text such as "65" gives 65. Anything else gives null. */
    fun decodeFuel(data: ByteArray): Int? =
        String(data, Charsets.US_ASCII).trim { it <= ' ' }
            .toIntOrNull()
            ?.takeIf { it in 0..100 }

    /** Battery text such as "12.40" gives 12400 (millivolts). Anything else gives null. */
    fun decodeBatteryMv(data: ByteArray): Int? =
        String(data, Charsets.US_ASCII).trim { it <= ' ' }
            .toFloatOrNull()
            ?.let { (it * 1000f).roundToInt() }
            ?.takeIf { it in 0..30_000 }
}