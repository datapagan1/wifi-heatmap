# Calibrated RGB plane-sweep baseline

This optional CPU research diagnostic estimates optical-axis depth from posed
pinhole RGB images, independently of reference depth. It consumes the
integer-centered OpenCV calibration produced by
[the ETH3D replay adapter](reconstruction-real-data.md). It is not a phone
feature, a production reconstruction engine, or a substitute for testing
physical indoor floor plans.

Use NumPy, SciPy and Pillow in an isolated host environment. Generate a
calibrated replay as described in the linked guide, then run:

```sh
OPENBLAS_NUM_THREADS=1 python -m tools.reconstruction.plane_sweep predict \
  /path/to/eth3d-replay /path/to/new-prediction
python -m tools.reconstruction.plane_sweep score \
  /path/to/eth3d-replay /path/to/new-prediction
```

Prediction reads RGB and camera poses/intrinsics only: no reference depth or
depth-validity mask. Its separate output contains float32 axial depths in
metres (zero means unknown), input index and RGB SHA-256 identities, settings,
and contributing view IDs. Scoring checks those identities and compares
against the laser reference only on the intersection of valid pixels; it
also reports reference coverage and counts undefined errors. No alignment
or learned prior is applied.

The frozen diagnostic searches 64 inverse-depth planes from 0.4 to 8 m,
chooses up to four nearby views with baseline 0.08–3 m and forward-axis
dot product >0.45, warps grayscale RGB, and uses masked 5×5 zero-mean
normalized cross-correlation with at least 80% support and texture variance
>0.0004. It averages the best two view costs, accepting cost <0.35 and a
margin >0.05 over the best alternative outside ±2 plane bins. It returns
unknown when evidence is insufficient.

## Initial public-data smoke test

14 ETH3D `pipes` views, rectified to 448×299, without tuning on laser
depth. Source data is subject to the upstream terms documented in the adapter
guide; neither source images nor depth outputs are distributed here.
Reproduced after a fresh download with the documented archive hashes,
PyCOLMAP 4.2.1 / NumPy 2.3.5 / Pillow 13.0.0 / SciPy 1.17.0.

| Metric | Median per image | Worst defined |
| --- | ---: | ---: |
| Coverage of laser-valid pixels | 7.04% | 0% |
| Median absolute depth error | 0.111 m | 0.593 m |
| 90th-percentile absolute error | 1.211 m | 2.957 m |
| RMSE | 0.868 m | 1.726 m |
| Fraction of compared pixels within 10 cm | 47.6% | 20.5% |

One view had no prediction/reference intersection and undefined errors;
the other 13 contributed to error aggregates. There were 163,820 predicted
pixels across 1,875,328 image pixels, not all overlapping valid laser depth.
This is a low-coverage, high-tail-error baseline on one challenging real
scene, not evidence that multiview reconstruction generally fails. Sparse
texture, occlusions, camera baselines, resolution and search discretization
all warrant separate controlled evaluation. Do not rank methods or claim
phone accuracy from conditional errors alone: report coverage, gaps, and
downstream geometric/floor-plan metrics too.

Synthetic regression tests recover a textured two-metre plane from
translated RGB cameras without any reference files at inference time;
they also reject flat ambiguous texture, inconsistent masks, and changed
source RGB at scoring time.
