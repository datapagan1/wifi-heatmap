# Spatial observation coverage (host reference)

A missing wall is not necessarily a doorway. This experimental report works
directly from native RAW depth and the tracked camera pose, independently of
any reconstructed walls. It does not import, alter, or accept a floor plan.

## Run locally

Choose one anchor segment and an explicit ROI. The example uses a 5 × 5 m
horizontal region and six 0.5 m height bands, at 0.25 m horizontal resolution.
The origin is in that segment's recorded anchor coordinates, not latitude or
longitude, and Y is up. Adjust the origin and shape to the survey.

```sh
python3 -m tools.reconstruction.coverage /path/to/recording /path/to/coverage.json \
  --segment 0 --origin -2.5 0 -2.5 --shape 20 6 20 \
  --cell-m 0.25 --band-m 0.5
```

The report must be a new local file outside the recording. It is a standalone
research output, **not** an artifact in the Android reconstruction result
envelope yet. No copying, network transfer, or modification of the original
capture. The selected recording is fingerprinted before and after replay;
the source identity includes the selected anchor segment, declared sources,
and recovered/complete status. Fresh calibrated RAW frames only, no automatic
fallback to smoothed or predicted depth. The replay summary separately counts
excluded unlinked, missing-anchor and repeated/reprojected frames.

## What the cells mean

For each confidence-qualified nonzero depth pixel (default raw confidence
≥128), transform its native pinhole camera ray and endpoint into the chosen
anchor's metric frame. A surface observation marks the endpoint cell, if
inside the ROI. Free-space evidence is from positive-length intersections of
the measured ray with cells before the endpoint's 0.15 m axial safety margin
(configurable); the endpoint cell itself is excluded for that ray. Rays
crossing the ROI from outside are clipped. Neither the camera frustum nor
unobserved space behind a depth return is evidence.

Counts are deduplicated separately per cell per picture. Counts of each kind
are retained even when both occur in the same picture. A cell can be:

| State | Interpretation |
| --- | --- |
| Surface | One or more qualified depth endpoints, no free traversal |
| Free | One or more qualified ray traversals, no endpoint |
| Conflicting | Both kinds of observation, not a resolved occupancy state |
| Unknown | Neither kind; may be unvisited, occluded or missing valid depth |

These are **observations in cells**, not proof that the entire cell is
empty/solid, a confidence probability, doorway classification, or proof of
accurate registration. Coarse cells, pose/depth errors, moving objects and
correlated rays can cause conflict. Do not combine separate anchor segments
without independent registration; missing frames do not establish free space.
A recovered recording is explicitly incomplete/unverified.

## Report format v1

The JSON contains origin, shape and spacing in X/Y/Z order; the grid covers
half-open intervals `[origin, origin + shape × spacing)`. The sparse sorted
`observed_cells` rows have fields
`[x, y, z, surface_pictures, free_pictures]`. Omitted in-ROI cells are
unknown, outside-ROI cells are not represented. Each Y band's exact cell and
horizontal area totals partition the selected ROI into four states. This
area is not a floor area estimate. Picture and native pixel counts include
valid samples outside the ROI. Raw confidence threshold, safety margin,
recording fingerprint, selected frame-ID digest and replay exclusions are
included for reproducibility.

The CPU reference traces every valid pixel of every selected picture, without
a recording-duration cap. Choose a sufficiently coarse ROI; the reference
limits the grid to two million cells to bound working memory, not source data
size. Actual runtime, minimum useful resolution and phone performance have
not yet been validated. Future package support, Android preview and live
guidance must keep this distinction between observations and accepted plan
geometry.

## Tests

`python3 -m unittest tools.reconstruction.test_coverage` includes corner
ties, parallel/boundary clipping, 500 seeded ray comparisons against an
independent per-cell slab intersection calculation, invalid confidence,
per-picture deduplication, conflict and occluded cells, a furnished
development home with limited viewing directions, and actual synthetic
capture replay immutability, segment restrictions and recovered status.
The furnished occlusion test deliberately uses one oracle depth ray;
it is an algorithmic test, not a measured phone accuracy result.

Two fixed opposing views (0° and 180°, 33 × 25 native synthetic pixels,
development seed 11000, first route station, textured/furnished, distributed
sparse input; ROI `(-8,0,-8)`, shape `(64,6,64)`, spacing 0.25/0.5/0.25 m)
give this diagnostic, summed across bands:

| Pictures | Valid pixels | Surface only | Free only | Conflict | Unknown |
| --- | ---: | ---: | ---: | ---: | ---: |
| 1 | 172 | 94 | 752 | 21 | 23,709 |
| 2 | 352 | 179 | 1,448 | 65 | 22,884 |

No model was tuned. The ROI includes areas outside the home; these raw counts
are not room completeness, wall recall, or phone accuracy.

## Streaming local package (optional)

For large grids or many height bands, retain the same measured RAW evidence without
building the standalone JSON's cell and band arrays:

```bash
python -m tools.reconstruction.coverage_stream /path/to/recording /path/to/new-package \
  --segment 0 --origin -2 -2 -4 --shape 16 8 16 --cell-m .25 --band-m .5
```

This is a distinct local observation transport (format `raw_coverage_rows`,
schema 2), not a new reconstruction-envelope version. The original JSON
command and values are unchanged. The new directory has exactly two regular
files: `coverage.json` (small metadata, recording fingerprints, RAW replay
selection, counts, row length and SHA-256) and `cells.csv` (no header). Each
canonical ASCII row is `linear_index,surface_pictures,free_pictures\n`.
Index = `(x * ny + y) * nz + z`, strictly increasing, zero-based; only cells
with at least one observation appear. Both counts are nonnegative and at most
the selected picture count. Missing cells are unknown, not free. The header
is written last and neither source nor an existing output is overwritten.

To verify a stream and summarize the entire grid plus one zero-based height
band without materializing its rows:

```python
from tools.reconstruction.coverage_stream import read_package
print(read_package("/path/to/recording", "/path/to/new-package", band=4))
```

This verifies exact recording fingerprints and nested JSON value types, independently reproduces the fresh
RAW frame-selection hash/counts, checks the exact row bytes and digest while
parsing, and computes four disjoint cell counts. It does not independently
replay every ray, measure registration accuracy, establish a room outline, or
assert that an entire cell is observed. Grid origin, spacing, shape, confidence
threshold and endpoint margin remain producer-reported parameters. The row digest
checks the cell-index/count bytes, not whether those parameters accurately describe
the observations or were changed after generation. A future outer reconstruction
envelope must fingerprint both the header and the row payload; that is integrity,
not authentication or independent geometry validation. Recovered recordings remain identified.
Coordinates are the recorded anchor's metric frame, not a refined pose solution.
The existing working-grid bound applies; no new recording-size cap. The
metadata-only limit is 1 MiB. The stream is a standalone observation package; do not treat it
as an Android candidate plan or automatically import it.

### Android standalone reader and debug preview

The Android capture package has a strict read-only reader for the same two-file
stream. It opens only opaque document IDs enumerated from the chosen tree,
rejects unexpected, duplicate and aliased documents, checks bounded header
syntax (including duplicate object keys) and known RAW-only settings, matches
source hashes and expected segment, verifies the complete native index counts,
streams the exact row bytes and computes global/selected-band counts. The
source hashes, selected tree entries and header hash are checked again after
reading. Cancellation checkpoints do not impose a recording size cap.

The Android reader does **not** yet independently rederive the fresh RAW frame
selection hash or replay depth rays; selected picture and pixel counts, selection
hash and metric grid parameters remain producer-reported. Complete-source index
agreement is separate from recovered-source verification (which remains
unverified). The provider snapshot is not atomic or authenticated, and the
reader creates no floor or editable geometry. A later reconstruction envelope
must bind both header and row digests.

In a **debug** build, the Recordings screen offers **Preview RAW coverage**
for a saved, available recording. Choose the folder containing exactly
`coverage.json` and `cells.csv`. The app checks the package's declared segment
against the selected recording and shows the four whole-grid cell counts and
the first zero-based height band. Enter another valid band and select
**Verify selected band** to reread the same source and package; editing the
number alone does not start I/O. Source fingerprints are streamed again, so
large local recordings can take time. Cancel or go back to leave without
changes. A provider failure or invalid package produces an unavailable
preview, not partially trusted counts. This action is absent in release
builds; it never creates, edits, registers or accepts a floor.

The small cross-language golden in `app/src/test/resources/coverage-v2` is
generated from the existing synthetic `reconstruction-candidate-v1.zip` capture
by the host command with origin (-2,-2,-4), shape (16,8,16), 0.25 m cells and
0.5 m bands. Host tests reproduce both files byte-for-byte; Android tests use the
same capture and report, with no private recordings.
