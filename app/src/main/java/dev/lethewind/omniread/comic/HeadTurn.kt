package dev.lethewind.omniread.comic

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2

/** A lean must be sustained, then released to neutral before another turn is possible. */
internal class TiltGate {
    private var center: Float? = null
    private var previousTime = -1L
    private var candidate = 0
    private var since = 0L
    var armed = true
        private set
    /** Signed fraction of the turning threshold, for feedback only. */
    var lean = 0f
        private set
    private var neutralSince: Long? = null
    private var readyAt = 0L

    fun reset() {
        center = null
        previousTime = -1L
        candidate = 0
        armed = true
        lean = 0f
        neutralSince = null
        readyAt = 0L
    }

    fun sample(angle: Float, nowMs: Long, threshold: Int): Int {
        if (threshold <= 0 || !angle.isFinite()) {
            reset()
            return 0
        }
        if (center == null || nowMs < previousTime || nowMs - previousTime > 500) {
            reset()
            center = angle
        }
        previousTime = nowMs
        val delta = (angle - checkNotNull(center) + 540f) % 360f - 180f
        lean = delta / threshold
        if (!armed) {
            if (abs(delta) > threshold * .45f) {
                neutralSince = null
            } else {
                val start = neutralSince ?: nowMs
                neutralSince = start
                if (nowMs - start >= 150) armed = true
            }
            return 0
        }
        val side = when {
            delta >= threshold -> 1
            delta <= -threshold -> -1
            else -> 0
        }
        if (side == 0 || nowMs < readyAt) {
            candidate = 0
        } else if (candidate != side) {
            candidate = side
            since = nowMs
        } else if (nowMs - since >= 220) {
            candidate = 0
            armed = false
            neutralSince = null
            readyAt = nowMs + 900
            return side
        }
        return 0
    }
}

// Gravity alone has no useful screen projection when the reader lies face up.
// Extract twist about the viewing axis from the rotation relative to the initial pose.
internal class RelativeRoll {
    private var reference: FloatArray? = null

    fun reset() {
        reference = null
    }

    fun degrees(rotation: FloatArray): Float? {
        val origin = reference ?: rotation.copyOf().also { reference = it }
        fun dot(i: Int, j: Int) = origin[i] * rotation[j] +
            origin[i + 3] * rotation[j + 3] + origin[i + 6] * rotation[j + 6]
        if (dot(2, 2) < .5f) return null
        val angle = atan2(dot(0, 1) - dot(1, 0), dot(0, 0) + dot(1, 1))
        return Math.toDegrees(angle.toDouble()).toFloat()
    }
}

// Devices without a fused rotation vector can still measure roll while facing the ceiling.
internal class GyroRoll {
    private var previous = 0L
    private var angle = 0f

    fun reset() {
        previous = 0L
        angle = 0f
    }

    fun degrees(zRadiansPerSecond: Float, timestampNs: Long): Float {
        val interval = timestampNs - previous
        if (previous == 0L || interval !in 1..250_000_000L) {
            angle = 0f
        } else if (abs(zRadiansPerSecond) > .03f) {
            val radians = zRadiansPerSecond * interval / 1_000_000_000.0
            angle -= Math.toDegrees(radians).toFloat()
        }
        previous = timestampNs
        return angle
    }
}

internal class HeadTurn(
    context: Context,
    private val lean: (Float, Boolean) -> Unit = { _, _ -> },
    private val turn: (Int) -> Unit,
) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val gate = TiltGate()
    private val rotation = FloatArray(9)
    private val relative = RelativeRoll()
    private val gyro = GyroRoll()
    private var sensor: Sensor? = null
    private var threshold = 0

    fun listen(degrees: Int): Boolean {
        if (degrees == threshold && sensor != null) return true
        stop()
        if (degrees == 0) return true
        val sensors = manager ?: return false
        val types = intArrayOf(
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER,
        )
        for (type in types) {
            val available = sensors.getDefaultSensor(type) ?: continue
            if (sensors.registerListener(this, available, SensorManager.SENSOR_DELAY_GAME)) {
                sensor = available
                threshold = degrees
                return true
            }
        }
        return false
    }

    fun stop() {
        if (sensor != null) manager?.unregisterListener(this)
        sensor = null
        threshold = 0
        gate.reset()
        relative.reset()
        gyro.reset()
        lean(0f, true)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor != sensor || threshold == 0) return
        val roll = when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotation, event.values)
                relative.degrees(rotation) ?: return
            }
            Sensor.TYPE_GYROSCOPE -> gyro.degrees(event.values[2], event.timestamp)
            else -> {
                val x = event.values[0] / SensorManager.GRAVITY_EARTH
                val y = event.values[1] / SensorManager.GRAVITY_EARTH
                if (x * x + y * y < .09f) return
                Math.toDegrees(atan2(-x, y).toDouble()).toFloat()
            }
        }
        val side = gate.sample(roll, event.timestamp / 1_000_000, threshold)
        lean(gate.lean, gate.armed)
        if (side != 0) turn(side)
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
}
