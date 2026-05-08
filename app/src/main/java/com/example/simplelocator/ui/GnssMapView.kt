package com.example.simplelocator.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import com.example.simplelocator.data.PositionFix
import com.example.simplelocator.map.MapProjection
import com.example.simplelocator.map.WorldMapParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val OceanColor  = Color(0xFF1565C0)
private val LandColor   = Color(0xFF388E3C)
private val BorderColor = Color(0xFF1B5E20)
private val DotColor    = Color(0xFFFF5252)
private val RingColor   = Color(0x44FF5252)

@Composable
fun GnssMapView(fix: PositionFix, modifier: Modifier = Modifier) {
    val context = LocalContext.current

    var polygons by remember { mutableStateOf<List<FloatArray>>(emptyList()) }
    LaunchedEffect(Unit) {
        polygons = withContext(Dispatchers.IO) { WorldMapParser.parse(context) }
    }

    var scale          by remember { mutableStateOf(1f) }
    var panX           by remember { mutableStateOf(0f) }
    var panY           by remember { mutableStateOf(0f) }
    var canvasWidthPx  by remember { mutableStateOf(0f) }
    var canvasHeightPx by remember { mutableStateOf(0f) }
    var hasAutoCentered by remember { mutableStateOf(false) }

    // Auto-center at continental zoom on first fix
    LaunchedEffect(fix.hasFix, canvasWidthPx) {
        if (fix.hasFix && !hasAutoCentered && canvasWidthPx > 0f) {
            val (nx, ny) = MapProjection.lonLatToNormalized(fix.longitude, fix.latitude)
            scale = 3f
            panX = -(nx - 0.5f) * scale * canvasWidthPx
            panY = -(ny - 0.5f) * scale * canvasWidthPx
            hasAutoCentered = true
        }
    }

    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .background(OceanColor)
                .onSizeChanged { size ->
                    canvasWidthPx  = size.width.toFloat()
                    canvasHeightPx = size.height.toFloat()
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(0.5f, 50f)
                        panX += pan.x
                        panY += pan.y
                    }
                }
        ) {
            val mapSize = size.width
            val cx = size.width  / 2f
            val cy = size.height / 2f

            for (ring in polygons) {
                val path = Path()
                var first = true
                var i = 0
                while (i + 1 < ring.size) {
                    val px = (ring[i]   - 0.5f) * scale * mapSize + cx + panX
                    val py = (ring[i+1] - 0.5f) * scale * mapSize + cy + panY
                    if (first) { path.moveTo(px, py); first = false } else path.lineTo(px, py)
                    i += 2
                }
                path.close()
                drawPath(path, color = LandColor)
                drawPath(path, color = BorderColor, style = Stroke(width = 1.5f))
            }

            if (fix.hasFix) {
                val (nx, ny) = MapProjection.lonLatToNormalized(fix.longitude, fix.latitude)
                val px = (nx - 0.5f) * scale * mapSize + cx + panX
                val py = (ny - 0.5f) * scale * mapSize + cy + panY
                val pos = Offset(px, py)

                val metersPerPixel = 40_075_016.7f / (mapSize * scale)
                val accuracyPx = fix.accuracyMeters / metersPerPixel
                if (accuracyPx in 1f..size.width) {
                    drawCircle(RingColor, radius = accuracyPx, center = pos)
                }
                drawCircle(DotColor,       radius = 10f, center = pos)
                drawCircle(Color.White,    radius =  4f, center = pos)
            }
        }

        if (polygons.isEmpty()) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = Color.White
            )
        }
    }
}
