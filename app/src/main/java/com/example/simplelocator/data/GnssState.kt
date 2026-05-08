package com.example.simplelocator.data

enum class FixMethod {
    GNSS_FULL,      // ≥8 satellites used in the fix
    GNSS_SPARSE,    // 3–7 satellites — WLS solver active
    DEAD_RECKONING  // <3 satellites — IMU integration only
}

data class SatelliteInfo(
    val svid: Int,
    val constellation: String,
    val cn0DbHz: Float,
    val elevationDeg: Float,
    val azimuthDeg: Float,
    val usedInFix: Boolean
)

data class PositionFix(
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val altitudeMeters: Double = 0.0,
    val accuracyMeters: Float = 0f,
    val fixMethod: FixMethod = FixMethod.DEAD_RECKONING,
    val visibleCount: Int = 0,
    val usedCount: Int = 0,
    val satellites: List<SatelliteInfo> = emptyList(),
    val hasFix: Boolean = false,
    val wlsResidualRms: Double = 0.0,
    val statusMessage: String = "Waiting for satellites…",
    val inAirplaneMode: Boolean = false
)