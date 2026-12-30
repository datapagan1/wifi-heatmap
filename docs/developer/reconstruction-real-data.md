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
