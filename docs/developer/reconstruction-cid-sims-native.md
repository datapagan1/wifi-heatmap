# CID-SIMS native measured-depth baseline

A separate local adapter recreates the previously locked first 44 pictures
from the actual V6 association and camera-to-world pose tables. The adapter
checks SHA-256 of those two metadata files and the publisher calibration
against the predeclared source hashes, before opening any depth images. It
requires exact RGB/depth timestamp pairs, selects nearest actual pictures to 44
evenly spaced real-time targets excluding one second at each end (earlier
timestamp on ties), and checks the known first/last timestamps. It verifies
that pose interpolation is bracketed and continuous, and uses the known
publisher metric camera-to-world translation and quaternion orientation, not
estimated alignment to the laser.

Create a private source directory with the original association and
ground-truth files, original `calibration.yaml`, and the selected native
`depth/<timestamp>.png` files. The selection-only mode requires no images:

```sh
python3 -m tools.evaluation.cid_sims_depth /private/apartment1_2 /private/selected.json --selection-only
python3 -m tools.evaluation.cid_sims_depth /private/apartment1_2 /private/native-output
```

Actual aligned 640×480 uint16 D455 depth is converted from millimetres. The
four-coefficient radial-tangential distortion is inverted on integer-centred
native image coordinates, and forward reprojection residual is checked. No
invented ARCore confidence, smoothing or hole filling. Keep only the
publisher's ideal 0.6–6 m axial range; back-project each retained sample into
the publisher metric world frame and aggregate all points into 5 cm voxel
centroids (sorted integer voxel keys). No crop, outlier trim, scale, truth fit
or post-score adjustment. The output holds private `native.npy` and
`report.json`, with exact source/image hashes, selection, raw/centroid counts,
bounds and reprojection error. This is native depth geometry with observed
publisher poses, not a reconstruction from an Android phone's tracking.

Optional dependencies: NumPy, SciPy, Pillow and PyYAML. Synthetic tests cover
timestamp ties, camera-to-world pose interpolation, distortion inversion,
uint16 depth decoding, depth range and negative-voxel coordinates. The
recovered source calibration/association/pose hashes and first/last selection
were checked, but the original reference score still awaits the fully
publisher-verified laser file. Data and derived arrays are not redistributed.
