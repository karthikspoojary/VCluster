package com.example.vcluster

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

data class TripRecord(val time: Long, val distanceM: Int, val seconds: Int, val avgKmh: Int, val maxKmh: Int, val eco: Int)

/** Trip numbers from valid live GPS speed only. Simulated speed is never counted.
 *  Eco score starts at 100 and loses points for harsh acceleration (over 2 m/s2),
 *  harsh braking (under -2.5 m/s2) and driving over 80 km/h. */
object TripStats {
    var history by mutableStateOf<List<TripRecord>>(emptyList())
        private set
    var distanceM by mutableStateOf(0)
        private set
    var seconds by mutableStateOf(0)
        private set
    var avgKmh by mutableStateOf(0)
        private set
    var maxKmh by mutableStateOf(0)
        private set
    var eco by mutableStateOf(100)
        private set

    private const val PREFS = "vcluster"
    private const val KEY = "trip_history"
    private var dist = 0.0
    private var moving = 0
    private var speedSum = 0.0
    private var penalty = 0.0
    private var prev = -1.0

    fun reset() {
        dist = 0.0; moving = 0; speedSum = 0.0; penalty = 0.0; prev = -1.0
        distanceM = 0; seconds = 0; avgKmh = 0; maxKmh = 0; eco = 100
    }

    /** Called once per second with a valid GPS speed. */
    fun tick(kmh: Double) {
        seconds++
        if (prev < 0) prev = kmh
        val accel = (kmh - prev) / 3.6
        prev = kmh
        dist += kmh / 3.6
        distanceM = dist.toInt()
        if (kmh > 0.5) { moving++; speedSum += kmh }
        avgKmh = if (moving > 0) (speedSum / moving).roundToInt() else 0
        if (kmh > maxKmh) maxKmh = kmh.roundToInt()
        if (accel > 2.0 || accel < -2.5) penalty += 2.0
        if (kmh > 80.0) penalty += 0.2
        eco = (100.0 - penalty).coerceIn(0.0, 100.0).roundToInt()
    }

    fun saveAndReset(context: Context) {
        if (seconds >= 10 && distanceM >= 50) {
            val rec = TripRecord(System.currentTimeMillis(), distanceM, seconds, avgKmh, maxKmh, eco)
            history = (listOf(rec) + history).take(10)
            val arr = JSONArray()
            history.forEach {
                arr.put(JSONObject().put("t", it.time).put("d", it.distanceM).put("s", it.seconds)
                    .put("a", it.avgKmh).put("m", it.maxKmh).put("e", it.eco))
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
        }
        reset()
    }

    fun load(context: Context) {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return
        try {
            val arr = JSONArray(raw)
            history = (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                TripRecord(o.getLong("t"), o.getInt("d"), o.getInt("s"), o.getInt("a"), o.getInt("m"), o.getInt("e"))
            }
        } catch (_: Exception) { }
    }
}
