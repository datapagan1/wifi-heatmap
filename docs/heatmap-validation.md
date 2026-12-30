# Synthetic heatmap validation

This is a deterministic implementation regression fixture, not a radio propagation simulation or a physical-device accuracy claim. It checks all five metrics against known, held-out values and keeps unsupported areas distinct from weak measurements.

## Run

```sh
./gradlew testDebugUnitTest --tests '*HeatmapValidationTest' --tests '*HeatmapPresentationTest'
```

The JVM test prints mean absolute error (MAE), root mean squared error (RMSE), and coverage for each layer. The presentation test runs with Robolectric and native graphics.

## Fixture and result

A 10 × 6 metre space has a solid wall at x = 5 m. The reference functions have linear x/y gradients and metric-specific offsets on the east side; the precise functions live in `HeatmapValidationTest.reference`. The estimator sees only the 12 training points (x = 1, 3, 7, 9; y = 1, 3, 5). It predicts at eight different held-out locations (x = 1.5, 4.5, 5.5, 8.5; y = 1.5, 3.5) using a three-metre radius. These locations have unequal distances to the neighboring samples; the wall also excludes otherwise-near samples. Neither the reference function nor the held-out values are fitted to the estimator.

Results from the inverse-distance implementation (Kotlin JVM). The smooth 15% shoulder leaves these held-out baseline errors unchanged:

| Layer | MAE | RMSE | Coverage | MAE with equal weights | MAE with walls ignored |
| --- | ---: | ---: | ---: | ---: | ---: |
| Signal (dBm error) | 2.369 | 3.224 | 8/8 | 3.000 | 0.730 |
| Ping (ms) | 1.616 | 2.135 | 8/8 | 2.000 | 0.905 |
| Packet loss (percentage points) | 0.234 | 0.286 | 8/8 | 0.313 | 0.432 |
| Download (Mbps) | 5.691 | 7.482 | 8/8 | 7.000 | 1.200 |
| Upload (Mbps) | 2.460 | 3.214 | 8/8 | 3.000 | 0.821 |

The test asserts the independently calculated baseline MAE for each layer within 0.01 in that layer's units, rather than a loose upper bound. These are deterministic regression values, not acceptance thresholds for real wireless measurements. The two alternate MAE columns come from an independent numerical cross-check. The held-out test itself was also run against temporary Kotlin variants with equal weights and with wall blocking removed: both failed on signal MAE (3.000 and 0.730 versus 2.369). Lower error in a deliberately invalid variant does not make interpolation through an opaque wall acceptable. Coverage counts predictions rather than treating missing predictions as zero-valued measurements.

The remaining JVM checks cover through-door vs. blocked-wall interpolation, the nominal radius, fading outer boundary (including negative coordinates), continuity between readings, and confirmed versus estimated wall behavior, coincident readings, scale invariance when the radius is scaled along with coordinates, and missing metrics. In particular, lack of measured ping or speed is not an estimate of zero. The presentation checks assert that the on-screen legend uses the documented units/ranges, that markers disappear on layers without a measurement, and that raster/PNG colors and unsupported areas agree. PNG legend colors and the rendered endpoint values, units and descriptive labels are checked for all five layers by comparing text regions against independently specified expected strings. Physical readability remains a device validation task.

## Fade width trade-off

The default 15% shoulder preserves all five held-out errors above. A wider 30% or 50% shoulder reduces sharp changes between groups of readings, but increases the influence of distant readings. On this same fixture:

| Fade ends at | Signal MAE / RMSE (dB) | Ping MAE (ms) | Loss MAE (points) | Download MAE (Mbps) | Upload MAE (Mbps) |
| --- | ---: | ---: | ---: | ---: | ---: |
| 1.15 × radius | 2.369 / 3.224 | 1.616 | 0.234 | 5.691 | 2.460 |
| 1.30 × radius | 2.536 / 3.429 | 1.715 | 0.242 | 6.040 | 2.609 |
| 1.50 × radius | 2.798 / 3.775 | 1.859 | 0.259 | 6.544 | 2.825 |

All widths gave 8/8 predictions per layer. In a separate synthetic walk experiment ([#210 review](https://github.com/datapagan1/wifi-heatmap/pull/210)), wider blending reduced jumps between adjacent estimates: the 99.5th percentile fell from 1.64 dB at 1.15 to 1.27 at 1.30 and 0.86 at 1.50. That experiment used noisy signal samples along twelve walk paths and is not equivalent to the five-layer held-out fixture.

A local JVM timing sweep used 1,200 seeded readings and 43,200 pixels (240 × 180, 20 × 15 m, radius 3 m). Median warm render-loop times in milliseconds, eight passes per variant:

| Fade ends at | No walls | 60 solid walls |
| --- | ---: | ---: |
| Hard edge (previous implementation) | 45 | 362 |
| 1.15 × radius | 60 | 353 |
| 1.30 × radius | 87 | 437 |
| 1.50 × radius | 96 | 520 |

The default is a compromise, not a statistically calibrated RF model or a guarantee of performance on a phone. Keep the existing held-out assertions, and revisit stronger smoothing if physical use shows residual seams. Measure responsiveness on actual devices.

For physical validation, collect separate readings at held-out locations on one measured floor, retain the measurement layer and band, and report both error and coverage using the same definitions. Repeat after changing the AP placement and compare with a controlled throughput/latency endpoint (#26). Do not use the synthetic numbers above as device accuracy claims.
