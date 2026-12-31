# Public real-photo reconstruction evaluation

The synthetic fixtures deliberately isolate geometry and sampling, not
photorealistic learned-depth generalization. For a complementary real-photo
research evaluation, use an explicitly licensed public dataset; no owner home
recording is needed.

## ETH3D original-image and laser-depth adapter

[ETH3D](https://www.eth3d.net/) provides data under CC BY-NC-SA 4.0. Use only
for compatible noncommercial research/evaluation, cite Schöps et al., CVPR
2017, and retain source attribution. Do not commit the source images, depth
maps, or derived dataset to this app repository. Training-set overlap of
pretrained models is unknown and must be checked before interpreting results
as independently held out.

Download the original distorted JPG archive and corresponding rendered-depth
archive from the high-res multiview training section, for example
[ETH3D dataset page](https://www.eth3d.net/datasets) scene **pipes**, 14 indoor
views. Read the [official format documentation](https://www.eth3d.net/documentation).
The original depth archive matches the original distorted JPGs, not the
pre-undistorted images: files have a JPG extension but are raw float32 binary
pixel depths, with infinity for invalid values. The reference renderer
[stores camera-local z](https://github.com/ETH3D/dataset-pipeline/blob/master/src/exe/ground_truth_creator.cc),
so depth is optical-axis metres, not Euclidean ray distance.

Keep the two extracted directory trees separate. In a separate local environment:

```sh
python3 -m venv ./eth3d-env
./eth3d-env/bin/pip install pycolmap==4.2.1 numpy==2.6.0 pillow==13.0.0
./eth3d-env/bin/python -m tools.evaluation.eth3d_replay \
  ./jpg/pipes ./depth/pipes/ground_truth_depth ./pipes-remap --width 448
```

The adapter requires the original THIN_PRISM_FISHEYE camera text model.
It pairs each registered original JPEG and float-depth file by exact name,
checks original dimensions, and projects target pinhole rays into the
original distorted image through PyCOLMAP's actual camera model. Output
RGB uses bilinear image sampling and depth uses nearest original pixel at
the same ray; a missing/invalid original depth stays zero with a separate
validity mask. No depth interpolation or hole filling. The target camera
retains scaled focal lengths and explicitly converts ETH3D corner-origin
principal points to integer-centered target pixels. Default preserves aspect
ratio (448 × 299 for pipes), or use an explicit `--height` with corresponding
intrinsics. `--image-id` optionally selects calibrated view IDs without
invented timestamps. Poses are validated rigid world-to-camera and inverse
transforms in ETH3D's arbitrary metric global frame, **not** an ARCore
gravity-aligned anchor frame. No COLMAP feature tracks are treated as truth.

The new private output directory contains RGB PPM, float32 little-endian
axial-depth metres (zero invalid), one-byte validity masks, and
`images.jsonl` metadata including original IDs, camera calibration, source
file hashes, valid counts and both transforms. Output stays outside inputs;
no source changes or automatic sharing. Include dataset citation and license
with research work, and separately record exact model/settings. A known-ray
nearest depth sample is a small quantization approximation, not an exact
re-rendering from laser points. A larger area downsample that uses
valid depth from neighboring rays would be a different evaluation protocol.

Actual local QA: official pipes distorted JPG archive SHA-256
`e2f81386e24dbefcd7090b02431e510b288f61df69591c04fb483056ad0f6ab6`;
depth archive
`12300888d47911d453727c439072ea1da309f307ed443a5c43abb53bdee6c628`.
All 14 view pairs converted at 448 × 299 via PyCOLMAP 4.2.1 / NumPy 2.6.0 /
Pillow 13.0.0, with 215,633 valid nearest depth samples out of 1,875,328
target pixels. Synthetic unit tests check camera parsing, true known central
ray and untouched invalid depth, duplicate/path and dimension errors.
Optional remapping requires these host packages, not an app dependency.

Use this for depth-model evaluation and calibrated multiview experiments.
It is not a phone-depth distribution, does not have the app's surveyed Wi-Fi,
and lacks the synthetic truth wall/door/path labels; do not score it using
the synthetic plan scorer or call it real-device validation.

## CID-SIMS independent real-home laser reference

[CID-SIMS](https://cid-sims.github.io/overview/index.html) provides synchronized
D455 RGB-D and IMU recordings in real apartments, with a separate GeoSLAM ZEB
Horizon laser point cloud and metric camera trajectories. See the [calibration
description](https://cid-sims.github.io/calibration/index.html),
[ground truth description](https://cid-sims.github.io/groundtruth/index.html)
and [dataset DOI](https://doi.org/10.57760/sciencedb.ai.00003). This is a
low-height robot dataset, not handheld phone validation or a static FARO scan.
The publisher metadata identifies CC BY-NC-ND 4.0: use only for compatible private
noncommercial evaluation, cite the source, and do not bundle or redistribute
source images, point clouds, derived geometry or model-training data.

The locked first sequence is publisher V6 `apartment1_2.zip` (smallest
published apartment archive by byte length, before inspecting any scores).
The independent reference is apartment1 `pointcloud.las`: 1,002,733,361 bytes,
27,853,686 LAS 1.2 point-format-0 records and publisher MD5
`831ee4c4c5fc06a2e38ca030a3c5198e`. Obtain the files yourself from the
official dataset; no download or derived data are included in the repository.

For the previously declared reference-only nearest-distance protocol, prepare a
local NumPy `.npy` real Nx3 XYZ array in the *publisher metric world frame*
using known calibration and poses. Do not fit, align, scale, crop or trim it with
the laser reference. Evaluate multiple fixed cases together:

```sh
python3 -m tools.evaluation.cid_sims_laser /private/pointcloud.las /private/scores.json \
  --candidate raw /private/raw.npy \
  --candidate tsdf /private/tsdf.npy
```

The scorer verifies the complete byte count and publisher MD5 before decoding
signed integer LAS XYZ using the header scale and offset; exact SHA-256 and
source fingerprints go in the result. It builds a nearest-neighbor tree of all
reference points for the forward candidate-to-reference distances and measures
the reverse direction on every 32nd reference record in original file order.
Both report median, 90th and 95th percentiles and fractions within 5, 10 and
20 cm. An empty candidate has no defined forward/nearest-distance statistics
and zero reverse threshold coverage. Duplicate reference points and uneven
sampling are not removed: reverse counts are sampled-point coverage, not
surface area, wall recall or room completeness. No score-driven selection or
adjustment is appropriate. Keep the candidate arrays and the reference local;
only aggregate findings should be reported.

Optional host dependencies are NumPy and SciPy (synthetic tests run with
NumPy 2.3.5 / SciPy 1.17.0). The synthetic LAS regression checks signed XYZ
decoding, file format/length/publisher digest mismatch and fixed-direction
nearest-distance scoring. A full reference score is still pending; this tool
does not establish real-home or phone accuracy by itself.
