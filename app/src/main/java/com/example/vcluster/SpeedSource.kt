package com.example.vcluster

import android.annotation.SuppressLint
import android.content.Context
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt

enum class GpsStatus { UNAVAILABLE, STATIONARY, MOVING, SIMULATED }

/** Sends speed to the cluster once per second. Live GPS speed is sent only when the last fix is
 *  fresh; stale or missing GPS sends nothing, and the cluster resets itself after 5 s.
 *  In demo or simulated drives the simulated speed is sent and GPS is ignored. */
@SuppressLint("MissingPermission")
object SpeedSource {
    var simulated by mutableStateOf(false)
        private set
    var simulatedKmh by mutableStateOf(0)
    var liveKmh by mutableStateOf(0)
        private set
    var gpsStatus by mutableStateOf(GpsStatus.UNAVAILABLE)
        private set

    /** What the app shows as the current speed. */
    val currentKmh: Int
        get() = when {
            simulated -> simulatedKmh
            gpsStatus == GpsStatus.MOVING || gpsStatus == GpsStatus.STATIONARY -> liveKmh
            else -> 0
        }

    private const val FRESH_MS = 3_000L
    private const val MAX_ACCURACY_M = 50f
    private const val STATIONARY_BELOW_KMH = 2.0

    private val main = Handler(Looper.getMainLooper())
    private var manager: LocationManager? = null
    private var started = false
    private var lastFixAt = 0L
    private var lastFastAt = 0L

    fun init(context: Context) {
        if (manager == null) {
            manager = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        }
    }

    /** Safe to call many times. Does nothing until location permission is granted. */
    fun start() {
        if (started) return
        val m = manager ?: return
        try {
            m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener)
        } catch (_: Exception) {
            return   // permission missing or no GPS
        }
        started = true
        main.postDelayed(tick, 1000)
    }

    fun useSimulated(initialKmh: Int) {
        simulatedKmh = initialKmh
        simulated = true
        gpsStatus = GpsStatus.SIMULATED
    }

    fun useLive() {
        simulated = false
        simulatedKmh = 0
        gpsStatus = GpsStatus.UNAVAILABLE
        BleManager.sendSpeed(0)
    }

    /** True if a real GPS speed of 15 km/h or more was seen in the last 10 seconds. */
    fun drivingRecently(): Boolean =
        lastFastAt != 0L && SystemClock.elapsedRealtime() - lastFastAt <= 10_000L

    private val listener = LocationListener { loc ->
        if (!loc.hasSpeed()) return@LocationListener
        if (loc.hasAccuracy() && loc.accuracy > MAX_ACCURACY_M) return@LocationListener
        var kmh = loc.speed * 3.6               // metres per second to km/h
        if (kmh < STATIONARY_BELOW_KMH) kmh = 0.0
        liveKmh = kmh.roundToInt()
        lastFixAt = SystemClock.elapsedRealtime()
        if (liveKmh >= 15) lastFastAt = lastFixAt
        if (!simulated) gpsStatus = if (liveKmh > 0) GpsStatus.MOVING else GpsStatus.STATIONARY
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (simulated) {
                gpsStatus = GpsStatus.SIMULATED
                BleManager.sendSpeed(simulatedKmh)
            } else {
                val fresh = lastFixAt != 0L && now - lastFixAt <= FRESH_MS
                if (fresh) {
                    gpsStatus = if (liveKmh > 0) GpsStatus.MOVING else GpsStatus.STATIONARY
                    BleManager.sendSpeed(liveKmh)
                    TripStats.tick(liveKmh.toDouble())   // trip stats use valid GPS only
                } else {
                    gpsStatus = GpsStatus.UNAVAILABLE
                }
            }
            main.postDelayed(this, 1000)
        }
    }
}
