package com.example.simplelocator.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.simplelocator.data.FixMethod
import com.example.simplelocator.data.PositionFix
import com.example.simplelocator.data.SatelliteInfo
import kotlin.math.abs

// ─── Colour palette ────────────────────────────────────────────────────────

private val ColorGnssFull     = Color(0xFF4CAF50)   // green
private val ColorGnssSparse   = Color(0xFFFF9800)   // orange
private val ColorDeadReckoning = Color(0xFFF44336)  // red
private val ColorSignalGood   = Color(0xFF4CAF50)
private val ColorSignalFair   = Color(0xFFFF9800)
private val ColorSignalPoor   = Color(0xFFF44336)

// ─── Root screen ─────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GnssScreen(viewModel: LocationViewModel, modifier: Modifier = Modifier) {
    val fix by viewModel.positionFix.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("GNSS Monitor", fontWeight = FontWeight.SemiBold) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        },
        modifier = modifier
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 12.dp,
                bottom = 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                GnssMapView(
                    fix = fix,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
            }
            if (fix.inAirplaneMode) {
                item { AirplaneModeBanner() }
            }
            item { FixSummaryCard(fix) }
            item { PositionCard(fix) }
            item { SatelliteListHeader(fix.satellites.size) }
            items(fix.satellites.sortedByDescending { it.cn0DbHz }) { sat ->
                SatelliteRow(sat)
                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

// ─── Airplane mode banner ─────────────────────────────────────────────────────

@Composable
private fun AirplaneModeBanner() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer
        )
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(
                text = "Airplane Mode Active",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
            Text(
                text = "Dead reckoning is disabled — IMU integration is " +
                    "unreliable at aircraft speeds. GPS (receive-only) may still acquire a fix.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer
            )
        }
    }
}

// ─── Fix summary card ─────────────────────────────────────────────────────────

@Composable
private fun FixSummaryCard(fix: PositionFix) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                FixMethodBadge(fix.fixMethod)
                if (fix.hasFix) {
                    Text(
                        text = "±${fix.accuracyMeters.toInt()} m",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                SatCounter(label = "Visible", count = fix.visibleCount)
                SatCounter(label = "Used",    count = fix.usedCount)
                if (fix.wlsResidualRms > 0) {
                    SatCounter(label = "RMS res.", count = fix.wlsResidualRms.toInt(), unit = "m")
                }
            }

            Text(
                text = fix.statusMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun FixMethodBadge(method: FixMethod) {
    val (label, color) = when (method) {
        FixMethod.GNSS_FULL      -> "GNSS Full"      to ColorGnssFull
        FixMethod.GNSS_SPARSE    -> "GNSS Sparse"    to ColorGnssSparse
        FixMethod.DEAD_RECKONING -> "Dead Reckoning" to ColorDeadReckoning
    }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = color.copy(alpha = 0.15f),
        modifier = Modifier.border(width = 1.dp, color = color, shape = RoundedCornerShape(20.dp))
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium,
            color = color,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun SatCounter(label: String, count: Int, unit: String = "") {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = if (unit.isEmpty()) "$count" else "$count $unit",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Text(text = label, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ─── Position card ────────────────────────────────────────────────────────────

@Composable
private fun PositionCard(fix: PositionFix) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Position", style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary)

            if (fix.hasFix) {
                CoordRow("Latitude",  formatCoord(fix.latitude,  'N', 'S'))
                CoordRow("Longitude", formatCoord(fix.longitude, 'E', 'W'))
                CoordRow("Altitude",  "${fix.altitudeMeters.toInt()} m")
            } else {
                Text(
                    text = "No fix yet",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun CoordRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
    }
}

private fun formatCoord(value: Double, pos: Char, neg: Char): String {
    val dir = if (value >= 0) pos else neg
    val abs = abs(value)
    val deg = abs.toInt()
    val min = (abs - deg) * 60
    return "%d°%06.3f′%c".format(deg, min, dir)
}

// ─── Satellite list ───────────────────────────────────────────────────────────

@Composable
private fun SatelliteListHeader(count: Int) {
    Text(
        text = "Satellites ($count)",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
    )
}

@Composable
fun SatelliteRow(sat: SatelliteInfo) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Constellation prefix + SVID  e.g. "G12", "E05", "R08"
        val prefix = when (sat.constellation) {
            "GPS"     -> "G"; "GLONASS" -> "R"; "Galileo" -> "E"
            "Beidou"  -> "C"; "QZSS"    -> "J"; "SBAS"    -> "S"
            "IRNSS"   -> "I"; else      -> "?"
        }
        Text(
            text = "$prefix${sat.svid.toString().padStart(2, '0')}",
            style = MaterialTheme.typography.labelLarge,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(36.dp)
        )

        // Animated signal-strength bars
        SignalBars(cn0 = sat.cn0DbHz, usedInFix = sat.usedInFix)

        // C/N0 value
        Text(
            text = "${sat.cn0DbHz.toInt()} dB",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(46.dp)
        )

        // Elevation and azimuth
        Text(
            text = "El %2d° Az %3d°".format(sat.elevationDeg.toInt(), sat.azimuthDeg.toInt()),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )

        // "Used in fix" dot indicator
        val dotColor = if (sat.usedInFix) ColorGnssFull else Color.Transparent
        val dotBorderColor = if (sat.usedInFix) ColorGnssFull
                             else MaterialTheme.colorScheme.outlineVariant
        Box(
            modifier = Modifier
                .size(10.dp)
                .background(dotColor, CircleShape)
                .border(1.dp, dotBorderColor, CircleShape)
        )
    }
}

// ─── Signal bars ─────────────────────────────────────────────────────────────

/**
 * Five bars of increasing height, coloured by signal quality.
 * Thresholds (dB-Hz): < 15 → 0 bars, < 22 → 1, < 30 → 2, < 37 → 3, < 43 → 4, ≥ 43 → 5.
 */
@Composable
fun SignalBars(cn0: Float, usedInFix: Boolean, modifier: Modifier = Modifier) {
    val filled = when {
        cn0 < 15f -> 0
        cn0 < 22f -> 1
        cn0 < 30f -> 2
        cn0 < 37f -> 3
        cn0 < 43f -> 4
        else      -> 5
    }
    val activeColor = when {
        !usedInFix  -> MaterialTheme.colorScheme.outline
        cn0 < 22f   -> ColorSignalPoor
        cn0 < 32f   -> ColorSignalFair
        else        -> ColorSignalGood
    }
    val emptyColor = MaterialTheme.colorScheme.outlineVariant

    Row(
        modifier = modifier.width(34.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        for (bar in 1..5) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height((bar * 5).dp)
                    .background(
                        color = if (bar <= filled) activeColor else emptyColor,
                        shape = RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp)
                    )
            )
        }
    }
}
