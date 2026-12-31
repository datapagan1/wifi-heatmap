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

## Pose basis and projective TSDF comparison

The publisher [trajectory description](https://cid-sims.github.io/groundtruth/index.html)
defines the supplied pose as camera-to-world. Its
[ROS converter](https://cid-sims.github.io/download/data2bag.py) assigns the
trajectory directly to the reference frame, uses identity for its transform
to `left_cam`, and associates both color and aligned depth with that camera.
The [calibration](https://cid-sims.github.io/calibration/index.html) gives
identity depth-to-color extrinsics. The older converter reads `pose.txt`
rather than V6 `groundtruth.txt`; these sources support the optical color
camera interpretation, but do not independently eliminate a residual pose
or calibration offset.

```sh
python3 -m tools.evaluation.cid_sims_tsdf /private/apartment1_2 /private/tsdf-output
```

This reuses the same locked 44 native frames and camera poses. Fixed ROI
(minimum -4.6, -9.9, -4.1 m; maximum 14.8, 9.2, 2.9 m) was selected before
laser evaluation from the untrimmed native depth extent with a margin.
The 10 cm voxel, 25 cm truncation, equal observation weights, valid 0.6–6 m
range and minimum support 1 and 2 were predeclared in issue #216. Projection
uses the native distortion, nearest integer-centred pixel, and the same
positive-in-front TSDF convention as the scalar reference. Supported
zero crossings reuse the reference extractor, with unknown neighbours never
bridged. Outputs are separate private `tsdf-weight1.npy`, `tsdf-weight2.npy`
and a source/hash/count report. There is no reference fit or confidence image.
