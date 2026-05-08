# CLAUDE.md — SimpleLocator

## Project summary

Kotlin + Jetpack Compose Android app demonstrating GPS positioning with limited satellite coverage. Uses raw GNSS measurements (`GnssMeasurementsEvent`) to run a manual Weighted Least Squares (WLS) position solver, with IMU dead reckoning as a fallback. No external positioning libraries.

## Build setup

- **Build system**: Gradle 9.0.0 with AGP 9.0.0-alpha06
- **Kotlin**: 2.0.21 (via `org.jetbrains.kotlin.plugin.compose` plugin — AGP 9.x includes Kotlin compilation directly, no separate `kotlin.android` plugin needed)
- **minSdk**: 31 (raised from template's 36 to allow `android.location.LocationRequest.Builder` at its lowest supported API; GNSS raw measurement APIs need API 24+)
- **compileSdk / targetSdk**: 36
- **Compose BOM**: 2024.09.00 (Material3 1.3.x)

## Package layout

```
com.example.simplelocator
├── data/GnssState.kt              — FixMethod, SatelliteInfo, PositionFix
├── gnss/WlsSolver.kt              — WLS algorithm (object, no dependencies)
├── gnss/DeadReckoningTracker.kt   — IMU integration (class, holds state)
├── gnss/GnssRepository.kt        — Registers all callbacks; calls solver; emits StateFlow
├── map/MapProjection.kt           — Web Mercator lon/lat → normalised [0,1] coords
├── map/WorldMapParser.kt          — GeoJSON parser; caches polygon ring list
├── ui/LocationViewModel.kt        — AndroidViewModel; owns GnssRepository
├── ui/GnssScreen.kt              — Compose UI (LazyColumn with map at top)
├── ui/GnssMapView.kt             — Canvas-based offline map composable
└── MainActivity.kt                — Permission + ViewModel wiring
```

Assets:
```
app/src/main/assets/
└── ne_110m_countries.geojson      — Natural Earth 1:110m country polygons (~839 KB, public domain)
```

## Key design decisions

### Threading
Everything runs on the **main thread**. `GnssRepository` passes `ContextCompat.getMainExecutor(context)` to `registerGnssStatusCallback`, `registerGnssMeasurementsCallback`, and `requestLocationUpdates`. Sensor listeners use `Handler(Looper.getMainLooper())`. This means all mutable state (`satellites`, `rawMeasurements`) needs no locks.

### StateFlow
`GnssRepository._state: MutableStateFlow<PositionFix>` is the single source of truth. `LocationViewModel` exposes it read-only. `GnssScreen` collects it with `collectAsState()`.

### Fix method determination
Based on `GnssStatus.usedInFix(i)` count per satellite:
- `GNSS_FULL` → usedCount ≥ 8
- `GNSS_SPARSE` → usedCount ≥ 3
- `DEAD_RECKONING` → usedCount < 3

### WLS input: satellite positions
The app does **not** decode navigation messages. Satellite ECEF positions are approximated as `ref_ecef + pseudorange × û(az, el)`. This makes the solver confirm/refine the seed fix rather than compute an independent position. In comments throughout `WlsSolver.kt`, the production alternative (ephemeris) is noted.

### Pseudorange key
Satellites are matched between `GnssStatus` and `GnssMeasurementsEvent` by `"${constellationType}_${svid}"` string keys. This avoids SVID collisions between constellations.

### WLS solver variants
- `WlsSolver.solve()` — 4+ sats, 4×4 normal equations (X, Y, Z, cδt)
- `WlsSolver.solve3sat()` — exactly 3 sats, 3×3 normal equations (X, Y, cδt), Z fixed to seed altitude

Both solve via `gaussElim()` (Gaussian elimination with partial pivoting), returning `null` if the matrix is singular.

### Dead reckoning gravity formula
```
a_linear = R · f_device + g_world
g_world  = [0, 0, −9.81]   (ENU convention: Up is +Z)
→ a_U = (R · f)_U − 9.81
```
Verified: device flat face-up at rest → f_device ≈ [0,0,9.81] → a_linear_U = 9.81 − 9.81 = 0.

## Important file notes

### GnssRepository.kt
- `start()` is annotated `@SuppressLint("MissingPermission")` — permission is checked in `MainActivity` before calling it.
- `start()` is idempotent (guarded by `isRunning`).
- `stop()` unregisters all callbacks and sensor listeners.
- `buildWlsMeasurements()` filters out satellites with C/N0 < 15 dB-Hz or elevation < 5°.

### WlsSolver.kt
- Pure `object` with no Android dependencies — easy to unit test.
- `latLonAltToEcef` and `ecefToLatLonAlt` use WGS-84 (a = 6 378 137 m, e² = 0.006 694 379 990 14).
- `ecefToLatLonAlt` uses Bowring's 10-iteration method; handles near-polar cases with a conditional for altitude.
- `azElToEcefDirection` returns a unit vector: ENU → ECEF via standard geodetic rotation matrix.

### GnssScreen.kt
- `SignalBars` composable: 5 bars of increasing height (5dp, 10dp, 15dp, 20dp, 25dp), coloured green/orange/red by C/N0 thresholds.
- Satellite list sorted by C/N0 descending (strongest first).
- `FixMethodBadge` uses filled background + border with the fix-method colour.
- Uses `collectAsState()` (not `collectAsStateWithLifecycle`) to avoid an extra dependency.
- `GnssMapView` is the first `item` in the `LazyColumn` (300dp, rounded corners).

### MapProjection.kt
- `lonLatToNormalized(lon, lat)` → `Pair<Float, Float>` in [0,1]×[0,1] Web Mercator space.
- Clamps latitude to ±85° before computing `ln(tan(π/4 + latRad/2))` to avoid overflow at poles.

### WorldMapParser.kt
- Parses `ne_110m_countries.geojson` from `assets/` via `org.json.JSONObject` (no extra dependency — built into Android).
- Handles both `"Polygon"` and `"MultiPolygon"` geometry types; takes only the exterior ring (index 0) of each polygon.
- Converts lon/lat to normalised Web Mercator on the IO thread; stores as flat `FloatArray` `[x0,y0,x1,y1,…]`.
- Result is cached in a `@Volatile` companion field so the asset is only read once per process.

### GnssMapView.kt
- `LaunchedEffect(Unit)` parses polygons on `Dispatchers.IO`; spinner shown until ready.
- Viewport state: `scale` (0.5–50, default 1.0 = world fits canvas width), `panX`/`panY` pixel offsets.
- `LaunchedEffect(fix.hasFix, canvasWidthPx)` auto-centers at scale=3 the first time a fix arrives.
- Pixel ← normalised: `px = (nx − 0.5) × scale × mapSize + cx + panX` (same formula for y).
- Accuracy ring radius in pixels: `accuracyMeters / (40_075_016.7 / (mapSize × scale))`.
- Gestures via `detectTransformGestures` (pinch-zoom + pan); `onSizeChanged` captures canvas size for auto-center.

## Permissions

Declared in manifest:
- `android.permission.ACCESS_FINE_LOCATION`
- `android.permission.ACCESS_COARSE_LOCATION`
- `<uses-feature android:name="android.hardware.location.gps" android:required="true"/>`

Requested at runtime via `rememberLauncherForActivityResult(RequestPermission())` in `MainActivity`. If denied, a `PermissionDeniedScreen` composable is shown with a retry button.

## Dependencies (additions over template)

```kotlin
implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.1")
implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.6.1")
```

`lifecycle-viewmodel-compose` provides the `viewModel()` composable factory used in `MainActivity`.

## Airplane mode behaviour

Detected via `Settings.Global.AIRPLANE_MODE_ON` (initial read) + `BroadcastReceiver(ACTION_AIRPLANE_MODE_CHANGED)` for changes.

- `isAirplaneMode: Boolean` lives in `GnssRepository` (main thread, no lock needed).
- `airplaneModeReceiver` is registered in `start()` via `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)` and unregistered in `stop()`. Both are guarded by `isRunning`, so no double-unregister risk.
- In `updateState()`: if `fixMethod == DEAD_RECKONING && isAirplaneMode`, emit a `PositionFix` with `hasFix = false` and skip the `DeadReckoningTracker` entirely.
- GNSS branches stay live — GPS is receive-only and may still work.
- `isAirplaneMode` is stamped onto every final `PositionFix` via `.copy(inAirplaneMode = true)` so the UI banner is always consistent.
- `PositionFix.inAirplaneMode: Boolean = false` — added to `data/GnssState.kt`.
- `AirplaneModeBanner()` composable in `GnssScreen.kt` appears as the first `item` in the `LazyColumn` when `fix.inAirplaneMode` is true.

## Known limitations / future work

- **Satellite positions**: replacing the az/el approximation with full ephemeris decoding (parsing `GnssNavigationMessage` subframes) would make WLS independent of the seed and accurate to metre-level.
- **GLONASS timing**: GLONASS uses its own epoch; the current modulo-day approach absorbs the GLONASS–GPS time offset into the clock bias term, which is acceptable for demonstration but not production-grade.
- **Dead reckoning**: accelerometer bias accumulates as a double integral — accuracy degrades within ~10 seconds. Adding a zero-velocity detector (ZUPT) or barometer would help.
- **UI**: no sky plot (azimuth/elevation polar diagram); satellite rows are not animated.
- **Map polygon detail**: Natural Earth 1:110m is continent-level resolution (~10 km); coastlines look coarse when zoomed past ~5×. Replacing with 1:10m data (~3 MB) would improve sharpness at country scale.
- **Map anti-meridian**: polygons crossing 180° longitude (Russia, Fiji, Alaska) may draw a stray line across the map; Natural Earth 110m already splits most of these, but edge cases exist.
- **Map tile caching**: the current renderer re-draws all polygons every frame. For a production map, a tile-based approach with pre-rasterised bitmaps would be far more efficient at high zoom.
