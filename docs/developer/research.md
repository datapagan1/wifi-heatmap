# Capture and reconstruction research

These are local experimental references and repeatable benchmarks, not finished
Android features. They use synthetic or explicitly provided public datasets,
never automatically upload recordings, and keep source capture separate from
derived results. Start with the [repository layout](repository-layout.md)
for implementation locations.

## What we know so far

The goal is a floor plan that is correct without redrawing it. **No method here
is good enough yet to draw final walls automatically.** Surveying, drawing and
importing plans do not depend on this.

"Found" is how much of the true wall length has a drawn wall within 15 cm and
15°, "correct" is how much of the drawn length has a true wall that close. They
say nothing about doors or a complete plan. The homes are simulated, and rows
with different homes are not a controlled comparison.

| Question | Answer so far | Evidence |
| --- | --- | --- |
| Is sparse measured depth enough? | No. Exact camera path: median found 33%, median correct 100%; worst values 24% found, 91% correct | [Six unseen homes](reconstruction-benchmark.md) |
| Does a learned depth network help? | It looks promising. Exact camera path: mean found 62%, mean correct 77% | [Six other unseen homes](reconstruction-learned-depth.md) |
| What if the path drifts? | Much worse. Drift to 0.5 m and 6°: mean found 30%, mean correct 36% | [The same six homes](reconstruction-learned-depth.md) |
| Can the path be corrected afterwards? | Sometimes. It failed its locked test, so it is not accepted | [Revisits](reconstruction-revisits.md#held-out-test-v3-failed) |
| Can a phone run the network? | Yes, on one Galaxy S24+ (block128 network, processor only, 4 threads, simulated pictures): 16 in 19 to 25 s, highest process RSS 2.3 GB; 25 in 57 s, 3.2 GB | [Trial app](https://github.com/datapagan1/wifi-heatmap/blob/main/trial/README.md) |
| Can a phone train a Gaussian splat? | Yes, on the same phone with simulated pictures. The score shown on the phone is unreliable and the geometry is not checked ([#213](https://github.com/datapagan1/wifi-heatmap/issues/213)) | [Trial app](https://github.com/datapagan1/wifi-heatmap/blob/main/trial/README.md) |

**Not known yet:** how far a real phone drifts in a home
([#23](https://github.com/datapagan1/wifi-heatmap/issues/23)), and how exact its
measured depth is ([#239](https://github.com/datapagan1/wifi-heatmap/issues/239)).
Evidence from a real phone comes next. It does not accept a method by itself:
geometry, doors and homes never used before still have to be tested.

## Capture and replay

| Guide | Purpose |
| --- | --- |
| [Multimodal capture format](capture-format.md) | Recording streams, timestamps, calibration and source availability |
| [Depth cloud export](capture-cloud.md) | Anchor-relative measured geometry |
| [Camera clip extraction](capture-video.md) | Recorded frames and calibrated camera associations |
| [Immutable IMU replay](capture-imu-replay.md) | Native motion timestamps and continuity |

## Reconstruct and assess geometry

| Guide | Purpose |
| --- | --- |
| [Synthetic reconstruction benchmark](reconstruction-benchmark.md) | Fixed development/held-out fixtures, geometry and plan scoring |
| [Public real-photo evaluation](reconstruction-real-data.md) | Calibrated posed imagery and reference depth |
| [CID-SIMS native depth baseline](reconstruction-cid-sims-native.md) | Public real-home recorded-depth geometry in the publisher world frame |
| [RGB plane-sweep baseline](reconstruction-plane-sweep.md) | Conservative multi-view depth without reference input |
| [Learned depth for phones](reconstruction-learned-depth.md) | Exporting the network that the depth trial app measures |
| [Covariance-aware surfels](reconstruction-surfel-filter.md) | Point fusion uncertainty and shared pose error |
| [Wall-face proposals](reconstruction-wall-proposals.md) | Estimated metric walls with opening/route constraints |
| [Which way to walk](reconstruction-routes.md) | Simulated routes and viewing directions with the app's wall finder |
| [Walls from observed height](reconstruction-observed-walls.md) | Wall candidates for furnished rooms, using rays that see past them |
| [Independent spatial observation coverage](reconstruction-coverage.md) | Raw ray/endpoint support and unknown area within an explicit ROI |
| [Recorded depth to plan package](reconstruct-recording.md) | End-to-end measured-depth candidate generation |
| [Result envelope](reconstruction-artifacts.md) | Source fingerprints, provenance, derived artifacts and candidate status |

## Trajectory and localization

| Guide | Purpose |
| --- | --- |
| [Rigid alignment diagnostic](reconstruction-alignment.md) | Distinguish frame alignment from genuine drift correction |
| [Error-state Kalman reference](reconstruction-eskf.md) | Controlled IMU and independent pose observation experiment |
| [TUM-VI real IMU replay](reconstruction-tumvi-proxy.md) | Real calibrated motion with explicitly simulated pose proxies |
| [Independent camera pose constraints](reconstruction-stereo-vo.md) | Calibrated stereo metric and monocular direction measurements |
| [Relative camera and inertial pose filter](reconstruction-relative-eskf.md) | Stochastic pose clone and actual calibrated camera/IMU replay |
| [RGB-D revisits and trajectory correction](reconstruction-revisits.md) | Locked development graph and independent local harm score |

See the [physical walk protocol](../walk-validation.md) and
[beta readiness](beta-readiness.md) for what still needs actual device evidence.
A synthetic or public-dataset score cannot by itself establish accuracy on an
Android phone or justify overwriting a manually corrected plan.
