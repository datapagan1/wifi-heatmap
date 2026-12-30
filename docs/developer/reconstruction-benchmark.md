# Reconstruction benchmark

The synthetic fixture in #216 is a transparent, deterministic ray-cast test of a
two-room metric apartment, with a true 1 m doorway, lintel, blank or checker-textured
walls, floor and ceiling, optional cabinet occlusion, and a camera path through
the doorway. It is not photorealistic and does not model ARCore uncertainty.

```sh
python3 tools/reconstruction_fixture.py /tmp/room-blank
python3 tools/reconstruction_fixture.py /tmp/room-textured --textured
python3 tools/reconstruction_fixture.py /tmp/room-empty --empty
```

Each command creates a new directory (never overwrites). Use `--width` and
`--height` for larger learned-model inputs. The 24 views have matching
intrinsics, metric camera-to-anchor and inverse matrices, IDs and known poses.
World X/Z is horizontal, Y up; camera coordinates follow OpenCV. Integer pixel
centers and optical-axis depth are calibrated to the same grid.

For each frame the manifest names the PPM RGB image, ground-truth uint16
little-endian axial depth in mm, camera-space float32 little-endian XYZ normals
toward the camera, semantic surface IDs (one byte per pixel), and separately
generated sparse noisy depth and confidence. Missing samples are zero.
The controlled random dropout depends on blank/textured walls and is not
claimed to be a realistic phone sensor. The geometry is identical across blank
and textured variants. Use only the sparse input for reconstruction and reserve
dense depth, normals, wall/door labels and poses for evaluation.
The exported anchor-relative geometry and trajectory are synthetic, not a
capture file; don't report this as physical-device validation.

Next: shared surface/wall/door/path scoring, drift/noise variants, CPU TSDF and
real public RGB-D evaluation. Do not select or exclude algorithms on this fixture
alone. No private home data or large external datasets belong in the repository.
