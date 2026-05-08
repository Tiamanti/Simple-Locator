# SimpleLocator

Android app (Kotlin + Jetpack Compose) that demonstrates GPS positioning with limited satellite coverage, using raw GNSS measurements and inertial sensor fusion.

## Features

- **Offline world map** — Canvas-rendered map from bundled Natural Earth 1:110m polygons; shows your position as a red dot with an accuracy ring; supports pinch-zoom (0.5×–50×) and pan; auto-centers at 3× zoom on first GPS fix; no network required
- **Real-time satellite monitor** — lists every visible satellite with SVID, constellation, C/N0 (signal strength bars), elevation, azimuth, and used-in-fix indicator via `GnssStatus.Callback`
- **Raw pseudorange collection** — `GnssMeasurementsEvent.Callback` captures signal travel time per satellite and computes pseudoranges (c × travel time)
- **Weighted Least Squares (WLS) solver** — custom positioning engine that weights each satellite by its linear C/N0 power ratio and iterates until convergence
- **2-D fix mode** — when exactly 3 satellites have usable pseudoranges, altitude is fixed to the seed value and only East/North/clock are solved (3 × 3 normal equations)
- **Dead reckoning fallback** — when fewer than 3 satellites are available, `SensorManager` (TYPE_ACCELEROMETER + TYPE_ROTATION_VECTOR) maintains an approximate position via IMU integration
- **Fix method label** — `GNSS Full` (≥8 sats), `GNSS Sparse` (3–7 sats), `Dead Reckoning` (<3 sats)

## Requirements

- Android device with a GNSS chip that exposes raw measurements (most modern devices do)
- `ACCESS_FINE_LOCATION` permission (requested at runtime on launch)
- minSdk 31 (uses `android.location.LocationRequest.Builder` and executor-based GNSS callback APIs)
- targetSdk / compileSdk 36

## Project structure

```
app/src/main/java/com/example/simplelocator/
├── data/
│   └── GnssState.kt              # FixMethod enum, SatelliteInfo, PositionFix
├── gnss/
│   ├── WlsSolver.kt              # WLS algorithm + ECEF ↔ geodetic conversion
│   ├── DeadReckoningTracker.kt   # IMU dead reckoning
│   └── GnssRepository.kt        # All callbacks + solver orchestration
├── map/
│   ├── MapProjection.kt          # Web Mercator lon/lat → normalised [0,1] coords
│   └── WorldMapParser.kt         # GeoJSON parser → cached polygon ring list
├── ui/
│   ├── LocationViewModel.kt      # AndroidViewModel wrapping GnssRepository
│   ├── GnssScreen.kt            # Compose UI (map + satellite list + position card)
│   └── GnssMapView.kt           # Canvas offline map composable
└── MainActivity.kt               # Permission request + ViewModel setup

app/src/main/assets/
└── ne_110m_countries.geojson     # Natural Earth 1:110m country polygons (public domain, ~839 KB)
```

## How the WLS solver works

### Background

A GNSS receiver observes pseudoranges ρᵢ to N satellites. The pseudorange equals the true geometric range rᵢ plus a receiver clock error term cδt:

```
ρᵢ = ‖sᵢ − p‖ + cδt + εᵢ
```

where **p** = (X, Y, Z) is the receiver ECEF position and **sᵢ** is the satellite ECEF position.

### Linearisation

Around the current estimate **p̂**, this becomes:

```
δρᵢ ≈ Hᵢ · δx,   Hᵢ = [−lᵢₓ, −lᵢᵧ, −lᵢᵤ, 1]
```

where **lᵢ** is the unit line-of-sight vector from receiver to satellite.

### WLS update

```
δx = (HᵀWH)⁻¹ HᵀWδρ
```

Weight matrix **W** = diag(wᵢ), wᵢ = 10^(C/N0ᵢ / 10) (linear power ratio). The 4×4 normal equations are solved by Gaussian elimination with partial pivoting.

### Satellite positions (approximation)

Production solvers compute satellite ECEF positions from broadcast ephemeris (navigation messages). Without ephemeris decoding, this app approximates:

```
sᵢ ≈ ref_ecef + ρᵢ × û(azᵢ, elᵢ)
```

where `û` is the unit vector for azimuth/elevation (from `GnssStatus`) rotated to ECEF. This is valid when the reference fix is close to the true position.

### 2-D fix (3 satellites)

ECEF Z is fixed to the seed altitude; only (X, Y, cδt) are corrected. This mirrors the standard GNSS 2-D fix technique when vertical satellite geometry is poor.

## How dead reckoning works

1. `TYPE_ROTATION_VECTOR` → rotation matrix R (device frame → world ENU frame)
2. `TYPE_ACCELEROMETER` → specific force f in device frame → `f_world = R · f_device`
3. Remove gravity: `a_linear = f_world − [0, 0, −9.81]` → `a_U = f_U − 9.81`
4. Integrate: velocity += a × dt; displacement += velocity × dt
5. Exponential velocity decay (τ = 5 s) suppresses bias accumulation
6. Accuracy estimate: 15 m base + 30 % of distance travelled

## Pseudorange computation

```
t_Rx = GnssClock.timeNanos − GnssClock.biasNanos
t_Tx = GnssMeasurement.receivedSvTimeNanos + timeOffsetNanos

travel_time = (t_Rx mod T) − t_Tx   [correct for wrap-around if negative]
pseudorange  = c × travel_time (m)
```

Epoch modulus T by constellation:
| Constellation | T |
|---|---|
| GPS, Galileo, QZSS, SBAS | 604 800 s (1 GPS week) |
| GLONASS | 86 400 s (1 day) |
| BeiDou | 100 s |

Sanity bounds: 50 ms – 150 ms travel time (≈ 15 000 – 45 000 km range).

## Offline map

The map is rendered entirely from a bundled GeoJSON asset using the Android Canvas API — no map SDK, no network requests.

**Projection**: Web Mercator (EPSG:3857).  
`x = (lon + 180) / 360`  
`y = (1 − ln(tan(π/4 + latRad/2)) / π) / 2`

**Geometry**: Natural Earth 1:110m country polygons (public domain, ~839 KB). Parsed once per process on the IO thread; converted to normalised [0,1] coordinates and cached.

**Rendering**: each polygon ring is drawn as a `Path` via `DrawScope.drawPath()`. Per-frame transform:  
`px = (normX − 0.5) × scale × canvasWidth + canvasCenter.x + panOffset.x`

**Resolution**: ~10 km at continent scale. Adequate to determine country/region; coastlines look coarse at zoom > 5×.

## Dependencies added

```kotlin
implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.1")
implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.6.1")
```

The offline map uses `org.json.JSONObject` (built into Android) and standard Compose Foundation APIs — no additional dependencies.

All other dependencies were already present in the template.

## Airplane mode detection

The app listens for `Intent.ACTION_AIRPLANE_MODE_CHANGED` via a `BroadcastReceiver` and reads the initial state from `Settings.Global.AIRPLANE_MODE_ON` on startup.

**Behaviour in airplane mode:**
- Dead reckoning is **disabled** — IMU integration is meaningless at aircraft speeds and would drift wildly.
- GNSS callbacks remain active — GPS is passive (receive-only) and can still acquire a fix without violating RF-silence rules on most aircraft. The GNSS full/sparse fix paths continue to run.
- A persistent banner is shown at the top of the screen whenever airplane mode is on.

The `PositionFix.inAirplaneMode` flag is stamped on every emitted state so the UI always reflects the current mode.

## Limitations

- WLS accuracy is bounded by the satellite position approximation (az/el instead of ephemeris). The solver confirms/refines the seed fix rather than computing an independent position.
- Dead reckoning drifts within seconds without GPS correction due to accelerometer bias integration.
- No RTK, SBAS corrections, or multipath mitigation.
- GLONASS pseudoranges use GPS-epoch receive time against GLONASS-epoch transmit time — this introduces a constant offset absorbed by the clock bias term and is acceptable for a demo.
- Map polygon detail is 1:110m (continent-level); coastlines look coarse when zoomed past ~5×.
- Polygons crossing the anti-meridian (180° longitude) may draw a stray line across the map in rare edge cases.
