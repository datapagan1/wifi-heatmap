# Synthetic heatmap validation

This is a deterministic implementation regression fixture, not a radio propagation simulation or a physical-device accuracy claim. It checks all five metrics against known, held-out values and keeps unsupported areas distinct from weak measurements.

## Run

```sh
./gradlew testDebugUnitTest --tests '*HeatmapValidationTest' --tests '*HeatmapPresentationTest'
```

The JVM test prints mean absolute error (MAE), root mean squared error (RMSE), and coverage for each layer. The presentation test runs with Robolectric and native graphics.

## Fixture and result

A 10 × 6 metre space has a solid wall at x = 5 m. The reference functions have linear x/y gradients and metric-specific offsets on the east side; the precise functions live in `HeatmapValidationTest.reference`. The estimator sees only the 12 training points (x = 1, 3, 7, 9; y = 1, 3, 5). It predicts at eight different held-out locations (x = 2, 4, 6, 8; y = 2, 4) using a three-metre radius. Neither the reference function nor the held-out values are fitted to the estimator.

Results from the current inverse-distance implementation (Kotlin 2.5.0, local JVM):

| Layer | MAE | RMSE | Coverage | Synthetic MAE ceiling |
| --- | ---: | ---: | ---: | ---: |
| Signal (dBm error) | 1.50 | 2.12 | 8/8 | 3.00 |
| Ping (ms) | 1.00 | 1.41 | 8/8 | 2.00 |
| Packet loss (percentage points) | 0.125 | 0.177 | 8/8 | 0.50 |
| Download (Mbps) | 3.50 | 4.95 | 8/8 | 7.00 |
| Upload (Mbps) | 1.50 | 2.12 | 8/8 | 3.00 |

The ceilings are deliberately loose deterministic regression limits relative to the fixture gradients, not acceptance thresholds for real wireless measurements. None of the held-out points are training points. Coverage counts predictions rather than treating missing predictions as zero-valued measurements.

The remaining JVM checks cover through-door vs. blocked-wall interpolation, exact radius boundaries (including negative coordinates), coincident readings, scale invariance when the radius is scaled along with coordinates, and missing metrics. In particular, lack of measured ping or speed is not an estimate of zero. The presentation checks assert that the on-screen legend uses the documented units/ranges, that markers disappear on layers without a measurement, and that raster/PNG colors and unsupported areas agree.

For physical validation, collect separate readings at held-out locations on one measured floor, retain the measurement layer and band, and report both error and coverage using the same definitions. Repeat after changing the AP placement and compare with a controlled throughput/latency endpoint (#26). Do not use the synthetic numbers above as device accuracy claims.
