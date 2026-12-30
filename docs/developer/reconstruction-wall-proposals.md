# Offline wall-face proposal reference

A first independent CPU experiment for turning fused XYZ surfaces (such as
the TSDF output) into editable 2D structural candidates. It is not a final
floor plan, a wall classifier, or an Android implementation.

The tool deduplicates horizontal cell × height-band measurements after an
explicit floor-relative height filter. A deterministic RANSAC line fit and
orthogonal least-squares refinement find arbitrary horizontal orientations.
Supported positions projected onto each line split at observed support gaps;
each retained fragment requires minimum length and evidence in multiple
vertical bands. An optional explicit **observed** walking route rejects any
fragment crossing it. It does not infer a wall across a gap, attach unmatched
corners, declare a door merely because measurements are absent, or close
rooms. Small internal support gaps up to the configured threshold are
interpolated within a proposal, not proof the wall is continuous.

```sh
python3 tools/reconstruction_wall_proposals.py /tmp/sparse.ply /tmp/plan-candidates.json \
  --floor-y 0 --route /tmp/room-small/fixture.json
python3 tools/reconstruction_plan_score.py /tmp/room-small /tmp/plan-candidates.json
```

All settings are explicit and included in the output: default 0.25–1.85 m
vertical interval relative to supplied floor, 8 cm horizontal cells, 25 cm
height bands, 9 cm line inlier tolerance, 50 cm minimum fragment, 25 cm maximum
support gap, three distinct vertical bands, 256 deterministic line trials.
The route input must correspond to the same anchor frame and segment as
the surface; for a drifted reconstruction use the actual estimated route,
not truth as an artificial safety advantage. No route means no route veto.
The output is a new JSON file with estimated wall faces, per-fragment support
and settings, and an empty declared door list. Existing plans are unchanged.

Faces are not merged blindly into centerlines; parallel opposite faces,
furniture and depth biases can still produce duplicate or false walls. The
metric plan scorer reports length ratio/precision/recall, opening obstruction,
path crossings and door precision/recall. This tool deliberately does not
claim a door even when it leaves a gap.

Initial fixed-setting held-out test (#223 layout, empty shaded 64 × 48 / 32
views, 15 cm voxel / 30 cm truncation, minimum weight .7, **known poses**,
wall tolerance 15 cm):

| Input to fused TSDF | Wall precision | Wall recall | Length ratio | Openings obstructed | Crossings | Declared doors |
|---|---:|---:|---:|---:|---:|---:|
| Measured sparse | 100% | 36.8% | 0.31 | 0/2 | 0 | 0/2 |
| Dense oracle | 94.9% | 93.6% | 0.99 | 0/2 | 0 | 0/2 |

The sparse proposal set is incomplete, not a usable full plan; more accurate
surface completion may help. The dense oracle is a diagnostic, not measured
input and not a candidate result. This illustrates coverage/precision and
topology trade-offs rather than choosing an engine. No physical device or
real home accuracy is claimed. Do not tune on the held-out result. Later
work: planar/normal evidence, robust centerline pairing with uncertainty,
known openings via free-space observations, nonorthogonal floor layouts,
different drift/noise/furnished conditions, and actual physical validation.
