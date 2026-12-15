package com.example.vcluster

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt

/** Indoor demo. Everything here is simulated and sent as real BLE commands. While it is on, GPS
 *  speed is not sent and real navigation cannot start. */
object DemoMode {
    var active by mutableStateOf(false)
        private set
    var maneuver by mutableStateOf(GattSpec.Maneuver.CLEAR)
        private set
    var distance by mutableStateOf(200)
    var journeyRunning by mutableStateOf(false)
        private set
    var journeyText by mutableStateOf("")
        private set

    private class Step(val m: GattSpec.Maneuver, val metres: Int, val label: String)

    private val route = listOf(
        Step(GattSpec.Maneuver.STRAIGHT, 400, "Straight"),
        Step(GattSpec.Maneuver.RIGHT, 300, "Right"),
        Step(GattSpec.Maneuver.LEFT, 250, "Left"),
        Step(GattSpec.Maneuver.STRAIGHT, 300, "Straight"),
        Step(GattSpec.Maneuver.U_TURN, 150, "U-turn")
    )
    private val main = Handler(Looper.getMainLooper())
    private var index = 0
    private var left = 0.0
    private var lastManeuver: GattSpec.Maneuver? = null
    private var lastDistance = -1

    fun start() {
        if (Navigator.active) return
        active = true
        SpeedSource.useSimulated(0)
    }

    fun stop() {
        stopJourney()
        maneuver = GattSpec.Maneuver.CLEAR
        BleManager.sendNav(GattSpec.Maneuver.CLEAR, 0, "")
        MapStreamer.stop()
        SpeedSource.useLive()
        active = false
    }

    fun setSpeed(kmh: Int) { SpeedSource.simulatedKmh = kmh.coerceIn(0, 160) }

    fun sendTurn(m: GattSpec.Maneuver) {
        if (!active || journeyRunning) return
        maneuver = m
        BleManager.sendNav(m, distance, "")
        MapStreamer.sendDemo(m)
    }

    /** Called when the distance slider is released. */
    fun pushDistance() {
        if (active && !journeyRunning && maneuver != GattSpec.Maneuver.CLEAR) {
            BleManager.sendNav(maneuver, distance, "")
        }
    }

    fun clearNav() {
        stopJourney()
        maneuver = GattSpec.Maneuver.CLEAR
        BleManager.sendNav(GattSpec.Maneuver.CLEAR, 0, "")
        MapStreamer.stop()
    }

    fun startJourney() {
        if (!active || journeyRunning) return
        index = 0
        left = route[0].metres.toDouble()
        lastManeuver = null
        lastDistance = -1
        journeyRunning = true
        main.post(journeyTick)
    }

    fun stopJourney() {
        main.removeCallbacks(journeyTick)
        journeyRunning = false
        journeyText = ""
    }

    private val journeyTick = object : Runnable {
        override fun run() {
            if (!active || !journeyRunning) return
            val step = route[index]
            val d = (left / 10).roundToInt() * 10
            maneuver = step.m
            distance = d
            journeyText = "${step.label} in $d m"
            if (step.m != lastManeuver || d != lastDistance) {
                if (step.m != lastManeuver) MapStreamer.sendDemo(step.m)
                BleManager.sendNav(step.m, d, "")
                lastManeuver = step.m
                lastDistance = d
            }
            left -= SpeedSource.simulatedKmh / 3.6     // distance counts down at the simulated speed
            if (left <= 0) {
                index++
                if (index >= route.size) {
                    maneuver = GattSpec.Maneuver.CLEAR
                    BleManager.sendNav(GattSpec.Maneuver.CLEAR, 0, "")
                    BleManager.sendMapClear()
                    journeyRunning = false
                    journeyText = "Journey complete"
                    return
                }
                left = route[index].metres.toDouble()
            }
            main.postDelayed(this, 1000)
        }
    }
}
