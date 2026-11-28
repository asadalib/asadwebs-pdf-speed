package com.asadwebs.pdfspeed.scan

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.sqrt

/** IMU stillness gate for the scanner, modelled on the architecture every
 *  mature scanner uses (studied 2026-11-27): while the phone is moving,
 *  border detection is pointless — the quad dances and auto-capture would
 *  fire on blur — so the analyzer idles and the UI asks for a steady hand.
 *
 *  Two signals, either one marks the device as moving:
 *   - accelerometer: per-event change in the acceleration vector with
 *     magnitude > 0.6 m/s^2 (a jolt / hand shake)
 *   - linear acceleration: magnitude averaged over a 6-sample ring
 *     > 0.25 m/s^2 (sustained motion)
 *  The device counts as stable again only after 5 consecutive stable
 *  sensor events, so a single quiet instant inside a movement does not
 *  re-arm detection. Starts stable, matching a phone already resting on
 *  a desk when the scanner opens.
 *
 *  [stable] is Compose state: sensor callbacks are delivered on the main
 *  looper (registered with a main-thread Handler), so reads in the UI and
 *  in the camera analyzer always see the current value. */
class DeviceStability(context: Context) : SensorEventListener {

    var stable by mutableStateOf(true)
        private set

    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val accel = manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val linear = manager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)

    private var running = false
    private var seeded = false
    private var px = 0f; private var py = 0f; private var pz = 0f
    private val ring = FloatArray(6)
    private var ringPos = 0
    private var ringFull = false
    private var stableEvents = 0

    fun start() {
        if (running || manager == null) return
        val handler = Handler(Looper.getMainLooper())
        accel?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, handler) }
        linear?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, handler) }
        running = true
    }

    fun stop() {
        if (!running) return
        try { manager?.unregisterListener(this) } catch (t: Throwable) { }
        running = false
        seeded = false
        ringPos = 0
        ringFull = false
        stableEvents = 0
        stable = true
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) { }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
                if (!seeded) { px = x; py = y; pz = z; seeded = true; return }
                val dx = x - px; val dy = y - py; val dz = z - pz
                px = x; py = y; pz = z
                onSignal(sqrt(dx * dx + dy * dy + dz * dz) > 0.6f)
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
                val mag = sqrt(x * x + y * y + z * z)
                ring[ringPos] = mag
                ringPos = (ringPos + 1) % ring.size
                if (ringPos == 0) ringFull = true
                if (ringFull) {
                    var sum = 0f
                    for (v in ring) sum += v
                    onSignal(sum / ring.size > 0.25f)
                }
            }
        }
    }

    private fun onSignal(moving: Boolean) {
        if (moving) {
            stableEvents = 0
            if (stable) stable = false
        } else {
            stableEvents++
            if (stableEvents >= 5 && !stable) stable = true
        }
    }
}
