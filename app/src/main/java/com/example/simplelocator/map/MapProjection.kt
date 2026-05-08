package com.example.simplelocator.map

import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.tan

object MapProjection {
    private const val DEG_TO_RAD = PI / 180.0

    /** Web Mercator: returns (x, y) each in [0, 1]. */
    fun lonLatToNormalized(lon: Double, lat: Double): Pair<Float, Float> {
        val x = ((lon + 180.0) / 360.0).toFloat()
        val clampedLat = lat.coerceIn(-85.0, 85.0)
        val latRad = clampedLat * DEG_TO_RAD
        val y = ((1.0 - ln(tan(PI / 4.0 + latRad / 2.0)) / PI) / 2.0).toFloat()
        return x to y
    }
}
