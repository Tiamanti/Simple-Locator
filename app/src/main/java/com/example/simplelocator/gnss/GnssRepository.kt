package com.example.simplelocator.gnss

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.GnssMeasurement
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.simplelocator.data.FixMethod
import com.example.simplelocator.data.PositionFix
import com.example.simplelocator.data.SatelliteInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.sqrt

/**
 * Central coordinator: registers GNSS and sensor callbacks, runs the WLS solver,
 * falls back to dead reckoning, and emits a [StateFlow<PositionFix>] for the UI.
 *
 * All callbacks are dispatched to the main thread via [mainExecutor] so there are
 * no cross-thread data races.
 */
class GnssRepository(context: Context) {

    private val appContext     = context.applicationContext
    private val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val sensorManager   = appContext.getSystemService(Context.SENSOR_SERVICE)   as SensorManager
    private val mainExecutor    = ContextCompat.getMainExecutor(appContext)
    private val mainHandler     = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(PositionFix())
    val state: StateFlow<PositionFix> = _state.asStateFlow()

    // ── Mutable state (all accessed only on main thread) ──────────────────

    /** Current satellite list from the most recent GnssStatus callback. */
    private val satellites = mutableListOf<SatelliteInfo>()

    /** Raw pseudoranges keyed by "${constellationType}_${svid}". */
    private data class RawMeasurement(
        val pseudorangeM: Double,
        val pseudorangeRateMs: Double,
        val cn0: Float,
        val constellationType: Int
    )
    private val rawMeasurements = mutableMapOf<String, RawMeasurement>()

    /** Last fix from the system GPS — used as WLS seed and DR reference. */
    private var seedLocation: Location? = null

    private val deadReckoningTracker = DeadReckoningTracker()
    private var isRunning = false

    /** True when the system airplane mode toggle is on. */
    private var isAirplaneMode = false

    private val airplaneModeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            isAirplaneMode = intent.getBooleanExtra("state", false)
            updateState()
        }
    }

    // ── Timing constants ─────────────────────────────────────────────────

    /** GPS/Galileo/QZSS week modulus in nanoseconds (604 800 s × 10⁹ ns/s). */
    private val GPS_WEEK_NS = 604_800.0 * 1_000_000_000.0

    /** GLONASS modulus: 1 day in nanoseconds. */
    private val GLO_DAY_NS  =  86_400.0 * 1_000_000_000.0

    /** Beidou modulus: 100 seconds in nanoseconds. */
    private val BDS_100S_NS =    100.0  * 1_000_000_000.0

    // ── GNSS status callback ──────────────────────────────────────────────

    private val gnssStatusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val newList = mutableListOf<SatelliteInfo>()
            for (i in 0 until status.satelliteCount) {
                newList += SatelliteInfo(
                    svid          = status.getSvid(i),
                    constellation = constellationName(status.getConstellationType(i)),
                    cn0DbHz       = status.getCn0DbHz(i),
                    elevationDeg  = status.getElevationDegrees(i),
                    azimuthDeg    = status.getAzimuthDegrees(i),
                    usedInFix     = status.usedInFix(i)
                )
            }
            satellites.clear()
            satellites += newList
            updateState()
        }
    }

    // ── GNSS measurements callback ────────────────────────────────────────

    private val measurementsCallback = object : GnssMeasurementsEvent.Callback() {
        override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
            val clock = event.clock

            // Corrected receive time (continuous GPS epoch nanoseconds)
            val bias   = if (clock.hasBiasNanos()) clock.biasNanos else 0.0
            val tRxNs  = clock.timeNanos.toDouble() - bias

            for (m in event.measurements) {
                // Only process measurements that are at least code-locked.
                // STATE_TOW_DECODED (= 8) gives unambiguous pseudoranges; code-lock
                // (= 1) alone can have a millisecond ambiguity but is acceptable for
                // this demo when the seed position is approximately known.
                if (m.state and GnssMeasurement.STATE_CODE_LOCK == 0) continue

                // Satellite transmit time, modulo the constellation's epoch length
                val tTxNs = m.receivedSvTimeNanos.toDouble() + m.timeOffsetNanos

                // Modulus depends on constellation
                val modulus = when (m.constellationType) {
                    GnssStatus.CONSTELLATION_GLONASS -> GLO_DAY_NS
                    GnssStatus.CONSTELLATION_BEIDOU  -> BDS_100S_NS
                    else                             -> GPS_WEEK_NS
                }

                // Signal travel time — correct for epoch wrap-around
                var travelNs = (tRxNs % modulus) - tTxNs
                if (travelNs < 0) travelNs += modulus

                // Pseudorange = c × travel time
                val pseudorangeM = travelNs * 1e-9 * WlsSolver.C_LIGHT

                // Sanity check: GNSS orbital altitudes range from ~19 000 km (GLONASS)
                // to ~36 000 km (GEO). Accept 50 ms to 150 ms of travel time.
                val minRange = 0.050 * WlsSolver.C_LIGHT   // ≈ 15 000 km
                val maxRange = 0.150 * WlsSolver.C_LIGHT   // ≈ 45 000 km
                if (pseudorangeM !in minRange..maxRange) continue

                val key = "${m.constellationType}_${m.svid}"
                rawMeasurements[key] = RawMeasurement(
                    pseudorangeM    = pseudorangeM,
                    pseudorangeRateMs = m.pseudorangeRateMetersPerSecond,
                    cn0             = m.cn0DbHz.toFloat(),
                    constellationType = m.constellationType
                )
            }
            updateState()
        }
    }

    // ── System GPS location listener (provides the WLS seed) ──────────────

    private val locationListener = LocationListener { location ->
        seedLocation = location
        deadReckoningTracker.setReference(location.latitude, location.longitude, location.altitude)
    }

    // ── Sensor listener for dead reckoning ────────────────────────────────

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_ROTATION_VECTOR ->
                    deadReckoningTracker.onRotationVector(event.values)

                Sensor.TYPE_ACCELEROMETER -> {
                    deadReckoningTracker.onAccelerometer(event.values, event.timestamp)
                    // Re-emit state only in dead-reckoning mode to avoid flooding
                    if (_state.value.fixMethod == FixMethod.DEAD_RECKONING) {
                        updateState()
                    }
                }
            }
        }
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    fun start() {
        if (isRunning) return
        isRunning = true

        // Read the current airplane mode state synchronously before any callbacks fire
        isAirplaneMode = Settings.Global.getInt(
            appContext.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0
        ) == 1

        // Listen for future airplane mode changes; GPS and sensors stay registered
        // because GPS is passive (receive-only) and may still work in airplane mode
        ContextCompat.registerReceiver(
            appContext,
            airplaneModeReceiver,
            IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        _state.value = PositionFix(statusMessage = "Acquiring satellite lock…")

        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            _state.value = PositionFix(statusMessage = "GPS is disabled. Enable it in Settings.")
            return
        }

        // Request system GPS updates (used as WLS seed)
        val locRequest = LocationRequest.Builder(1_000L)
            .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            .build()
        locationManager.requestLocationUpdates(
            LocationManager.GPS_PROVIDER, locRequest, mainExecutor, locationListener
        )

        // Register GNSS satellite status callback
        locationManager.registerGnssStatusCallback(mainExecutor, gnssStatusCallback)

        // Register raw GNSS measurements callback
        locationManager.registerGnssMeasurementsCallback(mainExecutor, measurementsCallback)

        // Register inertial sensors for dead reckoning
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sensor ->
            sensorManager.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_GAME, mainHandler)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensor ->
            sensorManager.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_GAME, mainHandler)
        }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false

        appContext.unregisterReceiver(airplaneModeReceiver)
        locationManager.removeUpdates(locationListener)
        locationManager.unregisterGnssStatusCallback(gnssStatusCallback)
        locationManager.unregisterGnssMeasurementsCallback(measurementsCallback)
        sensorManager.unregisterListener(sensorListener)
    }

    // ── State computation ─────────────────────────────────────────────────

    private fun updateState() {
        val sats         = satellites.toList()
        val visibleCount = sats.size
        val usedCount    = sats.count { it.usedInFix }

        // Determine fix method by how many satellites were used in the last OS fix
        val fixMethod = when {
            usedCount >= 8 -> FixMethod.GNSS_FULL
            usedCount >= 3 -> FixMethod.GNSS_SPARSE
            else           -> FixMethod.DEAD_RECKONING
        }

        val base = when {
            // Airplane mode + no satellite fix → skip dead reckoning entirely.
            // GPS is passive (receive-only) and may still acquire a fix, so GNSS
            // branches are intentionally left running even in airplane mode.
            fixMethod == FixMethod.DEAD_RECKONING && isAirplaneMode ->
                PositionFix(
                    fixMethod    = FixMethod.DEAD_RECKONING,
                    visibleCount = visibleCount,
                    usedCount    = usedCount,
                    satellites   = sats,
                    hasFix       = false,
                    statusMessage = "Airplane mode — dead reckoning disabled"
                )

            fixMethod == FixMethod.DEAD_RECKONING ->
                computeDeadReckoningFix(sats, visibleCount, usedCount)

            else ->
                computeGnssFix(fixMethod, sats, visibleCount, usedCount)
        }

        // Stamp inAirplaneMode on every result so the UI can always show the banner
        _state.value = if (isAirplaneMode) base.copy(inAirplaneMode = true) else base
    }

    /**
     * Attempt a WLS position fix using raw pseudoranges.
     * Falls back to the system location if WLS cannot converge.
     */
    private fun computeGnssFix(
        method: FixMethod,
        sats: List<SatelliteInfo>,
        visibleCount: Int,
        usedCount: Int
    ): PositionFix {
        val seed = seedLocation
        val wlsMeasurements = if (seed != null) buildWlsMeasurements(seed, sats) else emptyList()

        val wlsResult = if (seed != null && wlsMeasurements.size >= 3) {
            when {
                wlsMeasurements.size >= 4 ->
                    WlsSolver.solve(seed.latitude, seed.longitude, seed.altitude, wlsMeasurements)
                else ->
                    WlsSolver.solve3sat(seed.latitude, seed.longitude, seed.altitude, wlsMeasurements)
            }
        } else null

        return if (wlsResult != null) {
            val satLabel = if (wlsMeasurements.size == 3) "2-D" else "3-D"
            PositionFix(
                latitude       = wlsResult.latitude,
                longitude      = wlsResult.longitude,
                altitudeMeters = wlsResult.altitudeMeters,
                accuracyMeters = estimateAccuracy(wlsMeasurements.size, wlsResult.residualRms),
                fixMethod      = method,
                visibleCount   = visibleCount,
                usedCount      = usedCount,
                satellites     = sats,
                hasFix         = true,
                wlsResidualRms = wlsResult.residualRms,
                statusMessage  = "WLS $satLabel fix · ${wlsMeasurements.size} pseudoranges" +
                    if (!wlsResult.converged) " (max-iter)" else ""
            )
        } else if (seed != null) {
            // WLS unavailable — show system GPS location
            PositionFix(
                latitude       = seed.latitude,
                longitude      = seed.longitude,
                altitudeMeters = seed.altitude,
                accuracyMeters = seed.accuracy,
                fixMethod      = method,
                visibleCount   = visibleCount,
                usedCount      = usedCount,
                satellites     = sats,
                hasFix         = true,
                statusMessage  = "System GPS (no raw pseudoranges yet)"
            )
        } else {
            PositionFix(
                fixMethod    = method,
                visibleCount = visibleCount,
                usedCount    = usedCount,
                satellites   = sats,
                statusMessage = "Waiting for initial fix…"
            )
        }
    }

    private fun computeDeadReckoningFix(
        sats: List<SatelliteInfo>,
        visibleCount: Int,
        usedCount: Int
    ): PositionFix {
        val (lat, lon, alt) = deadReckoningTracker.getPosition()
        val hasSeed = seedLocation != null
        return PositionFix(
            latitude       = lat,
            longitude      = lon,
            altitudeMeters = alt,
            accuracyMeters = deadReckoningTracker.getAccuracyEstimate(),
            fixMethod      = FixMethod.DEAD_RECKONING,
            visibleCount   = visibleCount,
            usedCount      = usedCount,
            satellites     = sats,
            hasFix         = hasSeed,
            statusMessage  = if (hasSeed) "Dead reckoning (IMU only)"
                             else         "Searching for satellites…"
        )
    }

    // ── WLS input assembly ────────────────────────────────────────────────

    /**
     * Match GnssStatus satellite records with raw pseudoranges by (constellation, SVID).
     * For each matched pair, compute an approximate satellite ECEF position by projecting
     * the pseudorange along the azimuth/elevation direction from the seed location.
     *
     * This approximation replaces the broadcast ephemeris that a production receiver
     * would use to compute exact satellite positions.
     */
    private fun buildWlsMeasurements(
        seed: Location,
        sats: List<SatelliteInfo>
    ): List<WlsSolver.SatMeasurement> {
        val refEcef = WlsSolver.latLonAltToEcef(seed.latitude, seed.longitude, seed.altitude)
        val result  = mutableListOf<WlsSolver.SatMeasurement>()

        for (sat in sats) {
            if (sat.cn0DbHz < 15f)         continue   // too weak to trust
            if (sat.elevationDeg < 5f)     continue   // near-horizon multipath risk
            val constType = constellationTypeInt(sat.constellation)
            val key       = "${constType}_${sat.svid}"
            val raw       = rawMeasurements[key]      ?: continue

            // Satellite direction in ECEF from the reference position
            val dir = WlsSolver.azElToEcefDirection(
                sat.azimuthDeg.toDouble(), sat.elevationDeg.toDouble(),
                seed.latitude, seed.longitude
            )

            // Approximate satellite ECEF = ref + pseudorange × unit-direction.
            // This is valid because orbital range (≈20 000 km) >> position error.
            val satEcef = doubleArrayOf(
                refEcef[0] + raw.pseudorangeM * dir[0],
                refEcef[1] + raw.pseudorangeM * dir[1],
                refEcef[2] + raw.pseudorangeM * dir[2]
            )

            result += WlsSolver.SatMeasurement(satEcef, raw.pseudorangeM, sat.cn0DbHz)
        }
        return result
    }

    // ── Accuracy estimation ───────────────────────────────────────────────

    /**
     * Rough horizontal accuracy from post-fit RMS residual.
     * Uses a simplified HDOP proxy (smaller with more satellites).
     */
    private fun estimateAccuracy(satCount: Int, residualRms: Double): Float {
        val hdop = when {
            satCount >= 8 -> 1.2
            satCount >= 6 -> 1.8
            satCount >= 4 -> 2.5
            else          -> 3.5
        }
        return (hdop * residualRms).coerceIn(1.0, 200.0).toFloat()
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun constellationName(type: Int): String = when (type) {
        GnssStatus.CONSTELLATION_GPS     -> "GPS"
        GnssStatus.CONSTELLATION_SBAS    -> "SBAS"
        GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
        GnssStatus.CONSTELLATION_QZSS    -> "QZSS"
        GnssStatus.CONSTELLATION_BEIDOU  -> "Beidou"
        GnssStatus.CONSTELLATION_GALILEO -> "Galileo"
        GnssStatus.CONSTELLATION_IRNSS   -> "IRNSS"
        else                             -> "Unknown"
    }

    private fun constellationTypeInt(name: String): Int = when (name) {
        "GPS"     -> GnssStatus.CONSTELLATION_GPS
        "GLONASS" -> GnssStatus.CONSTELLATION_GLONASS
        "Galileo" -> GnssStatus.CONSTELLATION_GALILEO
        "Beidou"  -> GnssStatus.CONSTELLATION_BEIDOU
        "QZSS"    -> GnssStatus.CONSTELLATION_QZSS
        "SBAS"    -> GnssStatus.CONSTELLATION_SBAS
        "IRNSS"   -> GnssStatus.CONSTELLATION_IRNSS
        else      -> GnssStatus.CONSTELLATION_UNKNOWN
    }
}
