package com.example.simplelocator.gnss

import android.hardware.SensorManager
import kotlin.math.*

/**
 * Estimates position by integrating inertial sensor data (dead reckoning).
 *
 * ─── Algorithm ─────────────────────────────────────────────────────────────
 * 1. Attitude: TYPE_ROTATION_VECTOR provides a quaternion that is converted to
 *    a 3×3 rotation matrix R mapping device frame → world ENU frame.
 *
 * 2. Gravity removal: The accelerometer measures specific force (acceleration
 *    including gravity). In world (ENU) frame:
 *
 *       a_linear = R · f_device − g_world
 *
 *    where g_world = [0, 0, −9.81] m/s² (gravity points downward, i.e. −Z_up).
 *    After rotation: a_linear_U = (R·f)_U + (−(−9.81)) = (R·f)_U − 9.81
 *    The East/North components have no gravity component.
 *
 * 3. Integration: velocity += a_linear × dt, displacement += velocity × dt.
 *
 * 4. Drift suppression: exponential velocity decay with τ ≈ 5 s simulates the
 *    tendency to slow down and prevents unbounded drift from sensor bias.
 *
 * ─── Limitations ────────────────────────────────────────────────────────────
 * Accelerometer bias and noise accumulate as double integrals. Accuracy
 * degrades rapidly (within seconds without GPS correction). This is intended
 * only as a short-term bridge when satellite coverage is lost.
 * ─────────────────────────────────────────────────────────────────────────────
 */
class DeadReckoningTracker {

    private val EARTH_RADIUS = 6_371_000.0   // metres, WGS-84 mean radius

    // GPS reference point — updated on every good GNSS fix
    private var refLat = 0.0
    private var refLon = 0.0
    private var refAlt = 0.0

    // Accumulated horizontal ENU displacement from the reference point, metres
    private var dispEast  = 0.0
    private var dispNorth = 0.0

    // ENU velocity estimate, m/s
    private var velE = 0.0
    private var velN = 0.0
    private var velU = 0.0

    // 3×3 rotation matrix (device frame → world ENU frame), row-major
    private val rotMatrix = FloatArray(9)
    private var hasRotation = false

    private var lastTimestampNs = -1L

    /** Update the GPS reference; also resets accumulated IMU displacement. */
    fun setReference(lat: Double, lon: Double, alt: Double) {
        refLat = lat; refLon = lon; refAlt = alt
        resetDisplacement()
    }

    fun resetDisplacement() {
        dispEast = 0.0; dispNorth = 0.0
        velE = 0.0; velN = 0.0; velU = 0.0
        lastTimestampNs = -1L
    }

    /** Must be called with TYPE_ROTATION_VECTOR sensor event values. */
    fun onRotationVector(values: FloatArray) {
        // Fills rotMatrix with the 3×3 rotation: device → world (ENU)
        SensorManager.getRotationMatrixFromVector(rotMatrix, values)
        hasRotation = true
    }

    /**
     * Must be called with TYPE_ACCELEROMETER sensor event values and its timestamp
     * (nanoseconds from the SensorEvent).
     */
    fun onAccelerometer(values: FloatArray, eventTimestampNs: Long) {
        if (!hasRotation) return   // can't remove gravity without attitude

        if (lastTimestampNs < 0) {
            lastTimestampNs = eventTimestampNs
            return
        }

        val dt = (eventTimestampNs - lastTimestampNs) * 1e-9   // seconds
        lastTimestampNs = eventTimestampNs

        if (dt <= 0.0 || dt > 0.5) return   // stale or malformed timestamp

        // Step 1 — rotate accelerometer reading to world (ENU) frame.
        // Android docs: R satisfies  world_vec = R × device_vec.
        // R is stored row-major: row i = R[3i], R[3i+1], R[3i+2].
        val fE = (rotMatrix[0]*values[0] + rotMatrix[1]*values[1] + rotMatrix[2]*values[2]).toDouble()
        val fN = (rotMatrix[3]*values[0] + rotMatrix[4]*values[1] + rotMatrix[5]*values[2]).toDouble()
        val fU = (rotMatrix[6]*values[0] + rotMatrix[7]*values[1] + rotMatrix[8]*values[2]).toDouble()

        // Step 2 — remove gravity.
        // Accelerometer reads specific force:  f = a_true − g_gravity.
        // Gravity in ENU world frame = [0, 0, −9.81] m/s² (downward = −U).
        // Therefore:  a_true = f_world − g_world = f_world − [0, 0, −9.81]
        //   → a_E = fE,  a_N = fN,  a_U = fU − (−9.81) = fU + 9.81?
        //
        // Correction: g_gravity_world = [0, 0, −9.81].
        //   a_true = f_world + [0, 0, 9.81]  → a_U = fU + 9.81?
        //
        // Let's verify: device flat face-up, at rest.
        //   f_device ≈ [0, 0, 9.81].  R = identity.  f_world = [0, 0, 9.81].
        //   a_true_U = 9.81 − 9.81 = 0 ✓  → formula: a_U = fU − 9.81.
        //
        // Correct derivation:
        //   f = a_true − g,  g = [0,0,−9.81] in ENU.
        //   a_true = f + g = f_world + [0,0,−9.81]  → a_U = fU − 9.81.
        val linE = fE
        val linN = fN
        val linU = fU - 9.81   // subtract gravitational component in Up direction

        // Step 3 — integrate: velocity += a × dt
        velE += linE * dt
        velN += linN * dt
        velU += linU * dt

        // Step 4 — exponential velocity decay to suppress bias accumulation.
        // τ = 5 s → decay = e^(−dt/τ) per step.
        val decay = exp(-dt / 5.0)
        velE *= decay; velN *= decay; velU *= decay

        // Step 5 — integrate velocity → displacement (horizontal only)
        dispEast  += velE * dt
        dispNorth += velN * dt
    }

    /** Returns the current dead-reckoned (lat, lon, alt). */
    fun getPosition(): Triple<Double, Double, Double> {
        val lat = refLat + Math.toDegrees(dispNorth / EARTH_RADIUS)
        val lon = refLon + Math.toDegrees(
            dispEast / (EARTH_RADIUS * cos(Math.toRadians(refLat)))
        )
        return Triple(lat, lon, refAlt)
    }

    /**
     * Rough horizontal accuracy estimate in metres.
     * The base error (15 m) grows with distance travelled to model growing uncertainty.
     */
    fun getAccuracyEstimate(): Float {
        val dist = sqrt(dispEast * dispEast + dispNorth * dispNorth).toFloat()
        return (15f + dist * 0.3f).coerceAtMost(500f)
    }
}
