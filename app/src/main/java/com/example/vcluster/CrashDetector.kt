package com.example.vcluster

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.sqrt

/** Prototype crash alert. During a real GPS trip, a jolt of 4 g or more shortly after driving at
 *  15 km/h or faster starts a 10 s countdown with beeps. If the user does not answer, the app
 *  offers to open the phone dialler with 112. It never calls or messages anyone by itself. */
object CrashDetector : SensorEventListener {
    var alertActive by mutableStateOf(false)
        private set
    var secondsLeft by mutableStateOf(10)
        private set
    var escalated by mutableStateOf(false)
        private set
    var isTest by mutableStateOf(false)
        private set

    private const val COUNTDOWN_S = 10
    private const val THRESHOLD_G = 4.0f

    private val main = Handler(Looper.getMainLooper())
    private var manager: SensorManager? = null
    private var armed = false
    private var armedAt = 0L
    private var tone: ToneGenerator? = null

    fun init(context: Context) {
        if (manager == null) manager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }

    fun arm() {
        val m = manager ?: return
        if (armed) return
        val s = m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        m.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        armed = true
        armedAt = SystemClock.elapsedRealtime()
    }

    fun disarm() {
        manager?.unregisterListener(this)
        armed = false
        dismiss()
    }

    fun trigger(test: Boolean = false) {
        main.post {
            if (alertActive) return@post
            isTest = test
            secondsLeft = COUNTDOWN_S
            escalated = false
            tone = try { ToneGenerator(AudioManager.STREAM_ALARM, 80) } catch (_: Exception) { null }
            alertActive = true
            main.postDelayed(tick, 1000)
        }
    }

    fun dismiss() {
        main.removeCallbacks(tick)
        tone?.release()
        tone = null
        alertActive = false
        escalated = false
    }

    private fun beep() {
        try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 200) } catch (_: Exception) { }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!alertActive) return
            beep()
            if (!escalated) {
                secondsLeft--
                if (secondsLeft <= 0) escalated = true
            }
            main.postDelayed(this, if (escalated) 1500 else 1000)
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (alertActive) return
        if (SystemClock.elapsedRealtime() - armedAt < 3000) return
        if (!SpeedSource.drivingRecently()) return
        val g = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]) /
                SensorManager.GRAVITY_EARTH
        if (g >= THRESHOLD_G) trigger(false)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
