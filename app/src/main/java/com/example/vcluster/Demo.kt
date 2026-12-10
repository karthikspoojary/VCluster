package com.example.vcluster

import android.os.Handler
import android.os.Looper

/**
 * Pretends a cluster is connected, so every screen can be tested without hardware.
 * Fuel and battery slowly drop, then reset, so the low-fuel and low-battery warnings show up.
 * Nothing is sent over Bluetooth in demo mode.
 */
object Demo {
    var running = false
        private set

    private val main = Handler(Looper.getMainLooper())
    private var ticks = 0

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            ticks++
            val cycle = ticks % 240
            BleManager.fuelPercent = (80 - cycle / 3).coerceIn(0, 100)
            BleManager.batteryMv = 12_800 - cycle * 8
            main.postDelayed(this, 500)
        }
    }

    fun start() {
        if (running) return
        running = true
        ticks = 0
        BleManager.state = ConnState.CONNECTED
        BleManager.statusText = "Demo mode"
        main.post(tick)
    }

    fun stop() {
        running = false
        main.removeCallbacks(tick)
        BleManager.fuelPercent = null
        BleManager.batteryMv = null
        BleManager.state = ConnState.IDLE
        BleManager.statusText = "Tap scan to find the cluster"
    }
}