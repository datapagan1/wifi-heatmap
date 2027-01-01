# Recorded depth to reviewable plan package

This is a local CPU **reference** integration of existing tools, not an
Android engine or an accepted floor plan. It connects calibrated capture
replay, projective TSDF, supported wall-face proposals and the
[versioned result envelope](reconstruction-artifacts.md).

Run it on an inactive immutable recording in a private local environment.
Select **one** observed anchor segment and **one** depth source. Supply
the intended metric bounds (xmin ymin zmin xmax ymax zmax) and floor height
in that segment's anchor coordinates. For example, on the bundled fixture:

```sh
python3 -m tools.reconstruction.recording tools/fixtures/capture-v1 ./candidate \
  --segment 0 --kind RAW --bounds -1 -1 -2 1 1 0 --floor-y -1 \
  --voxel 0.1 --truncation 0.25 --min-weight 0.5
python3 -m tools.reconstruction.artifact verify tools/fixtures/capture-v1 ./candidate
```

This tool and [the learned one](reconstruction-learned-depth.md) **refuse recordings made by the
app if the phone was tilted by more than 1° when the recording began**, as it usually is: the axes
of the recording have the same tilt, so a floor height means nothing in them. Only the app's own
reader levels them ([#410](https://github.com/datapagan1/wifi-heatmap/issues/410)).

The example is intentionally tiny and yields a partial surface with no
supported wall faces. A new private result directory holds only
`surface.ply`, `plan.json` and `reconstruction.json`. The PLY contains
metric observed-anchor XYZ surface candidates; the plan lists estimated
wall-face segments and explicit empty doors (not a closed floor plan).
No inference of door locations, room closure, plan alignment, pose
correction or Wi-Fi relocation is performed. No automatic sharing, source
changes, or modifications to a saved survey occur.

Only independently fresh, calibrated depth from the selected segment
is integrated. Raw confidence is used as recorded; smoothed depth stays
separate. Out-of-bounds or unsupported space remains unknown. The
manifest includes the frame-selection counts, first/last ID, SHA-256 of
the ordered selected IDs encoded as unsigned little-endian 64-bit values,
grid settings, observed voxel count and resulting candidate counts.
Selection is **not** per-frame evidence coverage: an accepted raster may
contain no supported points in the chosen bounds. The source fingerprint
before reconstruction must agree with the final package verification;
changed input causes the newly created package to be discarded.

Route veto uses only edges between consecutive recorded tracking poses
with the selected anchor. Missing anchor, paused state, another segment,
non-increasing timestamps, frame/elapsed gaps over 250 ms or a 3D step
over 0.5 m break the route chain. These are conservative recorded-route
limits, not proof the physical path or pose is accurate. They avoid
connecting disconnected route fragments across unknown space.

A result is partial for a recovered/non-normal recording, reported relevant
global source drops, unregistered selected-source depth, no usable route
edges, unsupported surface, or no wall candidates. Global drops are conservative, not
segment-specific. `complete` means the requested candidate operation ran
with these checks, **not** that all walls or the room were reconstructed.
Every result remains candidate-only. A missing eligible source/segment
fails rather than substituting another source, while valid depth with no
supported geometry may produce an explicit empty partial package.
The dense TSDF grid is CPU/memory intensive as resolution or bounds grow;
this deliberately explicit host reference does not cap or truncate the
underlying recording.

Synthetic regression tests exercise a metric vertical face through the
actual capture reader and envelope, check immutable source and tamper
rejection, partial and missing-source behavior, and disconnected route
veto. Physical measurements and the eventual reviewed app import remain
separate gates.
