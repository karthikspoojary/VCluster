package com.example.vcluster

import java.util.UUID

/** Mirrors "Cluster BLE GATT Specification v1.0". Do not change values without updating the spec. */
object GattSpec {
    const val DEVICE_NAME = "VCluster"

    val SERVICE: UUID = UUID.fromString("7a1c0000-5b3e-4f8a-9c2d-e1f4a6b8c0d1")
    val NAV: UUID = UUID.fromString("7a1c0001-5b3e-4f8a-9c2d-e1f4a6b8c0d1")
    val SPEED: UUID = UUID.fromString("7a1c0002-5b3e-4f8a-9c2d-e1f4a6b8c0d1")
    val FUEL: UUID = UUID.fromString("7a1c0003-5b3e-4f8a-9c2d-e1f4a6b8c0d1")
    val BATTERY: UUID = UUID.fromString("7a1c0004-5b3e-4f8a-9c2d-e1f4a6b8c0d1")

    /** Standard Client Characteristic Configuration Descriptor, needed to enable notifications. */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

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

    /** Navigation packet: [maneuver u8][distance u16 LE][street ASCII, max 16 chars]. */
    fun encodeNav(maneuver: Maneuver, distanceMetres: Int, street: String): ByteArray {
        val distance = distanceMetres.coerceIn(0, 65535)
        val name = street
            .filter { it.code in 32..126 }
            .take(16)
            .toByteArray(Charsets.US_ASCII)
        val out = ByteArray(3 + name.size)
        out[0] = maneuver.code.toByte()
        out[1] = (distance and 0xFF).toByte()
        out[2] = ((distance shr 8) and 0xFF).toByte()
        name.copyInto(out, 3)
        return out
    }

    /** Speed packet: [km/h u16 LE]. */
    fun encodeSpeed(kmh: Int): ByteArray {
        val s = kmh.coerceIn(0, 65535)
        return byteArrayOf((s and 0xFF).toByte(), ((s shr 8) and 0xFF).toByte())
    }

    /** Fuel packet: [percent u8, 0..100]. */
    fun decodeFuel(data: ByteArray): Int? {
        if (data.isEmpty()) return null
        val v = data[0].toInt() and 0xFF
        return if (v > 100) null else v          // 255 = sensor invalid
    }

    fun decodeBatteryMv(data: ByteArray): Int? {
        if (data.size < 2) return null
        val v = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        return if (v == 65535) null else v       // 65535 = sensor invalid
    }
}