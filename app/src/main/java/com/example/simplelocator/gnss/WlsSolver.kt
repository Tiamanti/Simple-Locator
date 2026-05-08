package com.example.simplelocator.gnss

import kotlin.math.*

/**
 * Weighted Least Squares (WLS) GNSS positioning solver.
 *
 * ─── Theory ────────────────────────────────────────────────────────────────
 * A GNSS receiver observes pseudoranges ρ_i to N satellites. The pseudorange
 * equals the true geometric range r_i plus a receiver clock error term cδt:
 *
 *   ρ_i = r_i + cδt + ε_i,   r_i = ‖s_i − p‖
 *
 * where p = (X, Y, Z)ᵀ is the receiver ECEF position (metres) and s_i is the
 * i-th satellite ECEF position, also in metres.
 *
 * Linearising around the current estimate p̂ gives the observation equation:
 *
 *   δρ_i ≈ H_i · δx,   H_i = [−l_ix, −l_iy, −l_iz, 1]
 *
 * where l_i = (s_i − p̂) / r_i is the unit line-of-sight vector from receiver
 * to satellite i, and the last column accounts for the clock offset.
 *
 * Stacking N rows gives the linear system  H δx = δρ  (N equations, 4 unknowns).
 *
 * The WLS solution minimises the weighted squared residuals:
 *
 *   δx = (HᵀWH)⁻¹ HᵀW δρ
 *
 * Weight matrix W = diag(w_i),  w_i = 10^(C/N0_i / 10)  (linear power ratio).
 *
 * ─── Satellite positions ───────────────────────────────────────────────────
 * Production solvers compute satellite ECEF positions from broadcast ephemeris
 * (navigation messages). This demo approximates each satellite position as:
 *
 *   s_i ≈ ref_ecef + ρ_i · û(az_i, el_i)
 *
 * where û is the unit vector in the direction (azimuth, elevation) and ref_ecef
 * is a nearby known position (the last system-GPS fix). This approximation is
 * valid when the reference is close to the true receiver position.
 * ───────────────────────────────────────────────────────────────────────────
 */
object WlsSolver {

    /** Speed of light in m/s. */
    const val C_LIGHT = 299_792_458.0

    /** GPS/Galileo/QZSS week length in nanoseconds. */
    const val GPS_WEEK_NANOS = 604_800_000_000_000L

    // WGS-84 ellipsoid constants
    private const val A  = 6_378_137.0          // semi-major axis, m
    private const val E2 = 0.00669437999014      // first eccentricity squared

    // ──────────────────────────────────────────────────────────────────────

    /**
     * One satellite measurement bundling everything the solver needs.
     *
     * @param satEcef      Satellite ECEF position in metres.
     * @param pseudorange  Measured pseudorange in metres (corrected for receiver clock bias).
     * @param cn0          Signal strength in dB-Hz; determines the WLS weight.
     */
    data class SatMeasurement(
        val satEcef: DoubleArray,
        val pseudorange: Double,
        val cn0: Float
    ) {
        override fun equals(other: Any?) = other is SatMeasurement &&
            satEcef.contentEquals(other.satEcef) &&
            pseudorange == other.pseudorange && cn0 == other.cn0
        override fun hashCode() = 31 * satEcef.contentHashCode() + pseudorange.hashCode()
    }

    data class WlsResult(
        val latitude: Double,
        val longitude: Double,
        val altitudeMeters: Double,
        val clockBiasMeters: Double,
        val converged: Boolean,
        val residualRms: Double       // root-mean-square pseudorange residual, metres
    )

    // ──────────────────────────────────────────────────────────────────────
    // Public entry points
    // ──────────────────────────────────────────────────────────────────────

    /**
     * Solve for receiver position with 4 or more satellites (full 3-D WLS).
     *
     * @param seedLat/seedLon/seedAlt  Initial estimate in degrees/metres.
     * @param measurements             At least 4 satellite measurements.
     */
    fun solve(
        seedLat: Double, seedLon: Double, seedAlt: Double,
        measurements: List<SatMeasurement>,
        maxIter: Int = 10,
        threshold: Double = 0.01       // convergence: ‖δpos‖ < this, metres
    ): WlsResult? {
        if (measurements.size < 4) return null

        // Initialise state vector [X, Y, Z, cδt] in ECEF metres.
        val e = latLonAltToEcef(seedLat, seedLon, seedAlt)
        var X = e[0]; var Y = e[1]; var Z = e[2]; var cdt = 0.0

        var converged = false

        repeat(maxIter) {
            val n = measurements.size
            val H    = Array(n) { DoubleArray(4) }
            val dRho = DoubleArray(n)
            val w    = DoubleArray(n)

            for (i in measurements.indices) {
                val m = measurements[i]
                // Direction from receiver estimate to satellite
                val dx = m.satEcef[0] - X
                val dy = m.satEcef[1] - Y
                val dz = m.satEcef[2] - Z
                val r  = sqrt(dx*dx + dy*dy + dz*dz)

                // Computed pseudorange = geometric range + clock offset
                val rhoC = r + cdt

                // Observation residual: measured − computed
                dRho[i] = m.pseudorange - rhoC

                // Partial derivatives of ρ w.r.t. state:
                //   ∂ρ/∂X = (X − Xs)/r = −(Xs − X)/r
                H[i][0] = -dx / r   // ∂ρ/∂X
                H[i][1] = -dy / r   // ∂ρ/∂Y
                H[i][2] = -dz / r   // ∂ρ/∂Z
                H[i][3] =  1.0      // ∂ρ/∂(cδt)

                // Weight: convert C/N0 from dB-Hz to linear power ratio
                w[i] = 10.0.pow(m.cn0.toDouble() / 10.0)
            }

            // Form and solve the 4×4 normal equations (HᵀWH)δx = HᵀWδρ
            val delta = solveNormal(H, w, dRho, 4) ?: return null

            // Apply position and clock correction
            X += delta[0]; Y += delta[1]; Z += delta[2]; cdt += delta[3]

            val posNorm = sqrt(delta[0].pow(2) + delta[1].pow(2) + delta[2].pow(2))
            if (posNorm < threshold) { converged = true; return@repeat }
        }

        val (lat, lon, alt) = ecefToLatLonAlt(X, Y, Z)
        return WlsResult(lat, lon, alt, cdt, converged, residualRms(measurements, X, Y, Z, cdt))
    }

    /**
     * 2-D fix for exactly 3 satellites: altitude is fixed to [seedAlt] and only
     * East/North position and clock offset are solved (3 unknowns, 3 equations).
     *
     * Fixing altitude is a standard GNSS technique when vertical geometry is poor.
     * ECEF Z is held constant at the seed value, while X and Y are corrected.
     */
    fun solve3sat(
        seedLat: Double, seedLon: Double, seedAlt: Double,
        measurements: List<SatMeasurement>,
        maxIter: Int = 10,
        threshold: Double = 0.01
    ): WlsResult? {
        if (measurements.size != 3) return null

        val e = latLonAltToEcef(seedLat, seedLon, seedAlt)
        var X = e[0]; var Y = e[1]
        val Z = e[2]       // FIXED — altitude constraint
        var cdt = 0.0

        var converged = false

        repeat(maxIter) {
            val n = measurements.size
            // 3-column design matrix: columns for X, Y, clock (Z omitted)
            val H    = Array(n) { DoubleArray(3) }
            val dRho = DoubleArray(n)
            val w    = DoubleArray(n)

            for (i in measurements.indices) {
                val m  = measurements[i]
                val dx = m.satEcef[0] - X
                val dy = m.satEcef[1] - Y
                val dz = m.satEcef[2] - Z
                val r  = sqrt(dx*dx + dy*dy + dz*dz)

                dRho[i]  = m.pseudorange - (r + cdt)
                H[i][0]  = -dx / r     // ∂ρ/∂X
                H[i][1]  = -dy / r     // ∂ρ/∂Y
                H[i][2]  =  1.0        // ∂ρ/∂(cδt)
                w[i]     = 10.0.pow(m.cn0.toDouble() / 10.0)
            }

            val delta = solveNormal(H, w, dRho, 3) ?: return null

            X += delta[0]; Y += delta[1]; cdt += delta[2]

            val posNorm = sqrt(delta[0].pow(2) + delta[1].pow(2))
            if (posNorm < threshold) { converged = true; return@repeat }
        }

        val (lat, lon, _) = ecefToLatLonAlt(X, Y, Z)
        return WlsResult(lat, lon, seedAlt, cdt, converged, residualRms(measurements, X, Y, Z, cdt))
    }

    // ──────────────────────────────────────────────────────────────────────
    // Linear algebra
    // ──────────────────────────────────────────────────────────────────────

    /**
     * Build the n×n normal equations A = HᵀWH and b = HᵀWδρ then solve via
     * Gaussian elimination with partial pivoting.
     *
     * [n] is the number of columns in H (= state vector size: 4 for 3-D, 3 for 2-D).
     */
    private fun solveNormal(
        H: Array<DoubleArray>, w: DoubleArray, dRho: DoubleArray, n: Int
    ): DoubleArray? {
        val A = Array(n) { DoubleArray(n) }
        val b = DoubleArray(n)

        // Accumulate HᵀWH and HᵀWδρ
        for (i in H.indices) {
            val wi = w[i]
            for (j in 0 until n) {
                b[j] += wi * H[i][j] * dRho[i]
                for (k in 0 until n) A[j][k] += wi * H[i][j] * H[i][k]
            }
        }
        return gaussElim(A, b, n)
    }

    /**
     * Gaussian elimination with partial pivoting to solve the n×n system Ax = b.
     * Returns null if the matrix is (nearly) singular.
     */
    private fun gaussElim(A: Array<DoubleArray>, b: DoubleArray, n: Int): DoubleArray? {
        // Build augmented matrix [A | b]
        val aug = Array(n) { i -> DoubleArray(n + 1) { j -> if (j < n) A[i][j] else b[i] } }

        for (col in 0 until n) {
            // Partial pivot: find the row with the largest absolute value in this column
            var maxRow = col
            for (row in col + 1 until n) {
                if (abs(aug[row][col]) > abs(aug[maxRow][col])) maxRow = row
            }
            val tmp = aug[col]; aug[col] = aug[maxRow]; aug[maxRow] = tmp

            if (abs(aug[col][col]) < 1e-12) return null   // matrix is singular

            // Eliminate entries below the pivot
            for (row in col + 1 until n) {
                val factor = aug[row][col] / aug[col][col]
                for (k in col..n) aug[row][k] -= factor * aug[col][k]
            }
        }

        // Back-substitution
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            x[i] = aug[i][n]
            for (j in i + 1 until n) x[i] -= aug[i][j] * x[j]
            x[i] /= aug[i][i]
        }
        return x
    }

    // ──────────────────────────────────────────────────────────────────────
    // Coordinate conversions
    // ──────────────────────────────────────────────────────────────────────

    /** Geographic (degrees, degrees, metres) → ECEF (metres). */
    fun latLonAltToEcef(lat: Double, lon: Double, alt: Double): DoubleArray {
        val φ = Math.toRadians(lat)
        val λ = Math.toRadians(lon)
        // Prime vertical radius of curvature
        val N = A / sqrt(1.0 - E2 * sin(φ).pow(2))
        return doubleArrayOf(
            (N + alt) * cos(φ) * cos(λ),
            (N + alt) * cos(φ) * sin(λ),
            (N * (1.0 - E2) + alt) * sin(φ)
        )
    }

    /** ECEF (metres) → geographic (degrees, degrees, metres) via Bowring's iterative method. */
    fun ecefToLatLonAlt(x: Double, y: Double, z: Double): Triple<Double, Double, Double> {
        val λ = atan2(y, x)
        val p = sqrt(x * x + y * y)

        // Iterative solution for geodetic latitude
        var φ = atan2(z, p * (1.0 - E2))
        repeat(10) {
            val N = A / sqrt(1.0 - E2 * sin(φ).pow(2))
            φ = atan2(z + E2 * N * sin(φ), p)
        }

        val N   = A / sqrt(1.0 - E2 * sin(φ).pow(2))
        val alt = if (abs(cos(φ)) > 1e-10) p / cos(φ) - N
                  else                     abs(z) / sin(φ) - N * (1.0 - E2)

        return Triple(Math.toDegrees(φ), Math.toDegrees(λ), alt)
    }

    /**
     * Convert azimuth + elevation angles (degrees) to a unit ECEF direction vector.
     *
     * Used to approximate satellite ECEF position when broadcast ephemeris is
     * unavailable. The ENU direction is first computed:
     *   e = cos(el)·sin(az),  n = cos(el)·cos(az),  u = sin(el)
     * then rotated to ECEF using the standard ENU-to-ECEF matrix for the
     * reference geodetic position.
     */
    fun azElToEcefDirection(
        azimuthDeg: Double, elevationDeg: Double,
        refLat: Double, refLon: Double
    ): DoubleArray {
        val az = Math.toRadians(azimuthDeg)
        val el = Math.toRadians(elevationDeg)

        // ENU components of the unit vector
        val east  = cos(el) * sin(az)
        val north = cos(el) * cos(az)
        val up    = sin(el)

        val φ = Math.toRadians(refLat)
        val λ = Math.toRadians(refLon)

        // ENU → ECEF rotation (standard derivation from geodesy):
        //   X_ecef = −sin(λ)·E − sin(φ)cos(λ)·N + cos(φ)cos(λ)·U
        //   Y_ecef =  cos(λ)·E − sin(φ)sin(λ)·N + cos(φ)sin(λ)·U
        //   Z_ecef =                    cos(φ)·N +       sin(φ)·U
        return doubleArrayOf(
            -sin(λ)       * east - sin(φ) * cos(λ) * north + cos(φ) * cos(λ) * up,
             cos(λ)       * east - sin(φ) * sin(λ) * north + cos(φ) * sin(λ) * up,
                                             cos(φ) * north +          sin(φ) * up
        )
    }

    // ──────────────────────────────────────────────────────────────────────
    // Helpers
    // ──────────────────────────────────────────────────────────────────────

    /** Compute the RMS of the post-fit pseudorange residuals. */
    private fun residualRms(
        measurements: List<SatMeasurement>,
        X: Double, Y: Double, Z: Double, cdt: Double
    ): Double {
        var sum = 0.0
        for (m in measurements) {
            val dx = m.satEcef[0] - X
            val dy = m.satEcef[1] - Y
            val dz = m.satEcef[2] - Z
            val r  = sqrt(dx*dx + dy*dy + dz*dz)
            sum += (m.pseudorange - r - cdt).pow(2)
        }
        return sqrt(sum / measurements.size)
    }
}
