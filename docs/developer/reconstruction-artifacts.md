# Local reconstruction result envelope (experimental)

The post-capture tools deliberately keep acquisition immutable. This small
versioned host manifest is a proposed shared envelope for independent
reconstruction methods, not an Android import format or a geometry acceptance
certificate. Every result stays a candidate until user review, regardless of
whether an engine calls the run complete. A visual Gaussian splat is explicitly
appearance-only; it cannot establish a metric floor plan.

Create a separate local result directory containing only the derived artifacts
you intend to retain. The host tool validates the capture with the existing
reader, requires tracked anchor observations and the declared depth/image/
geometry sources in the chosen segment, and hashes every recognized source file
including Wi-Fi/pose streams and recovered tails. It rejects unrecognized source
streams rather than claiming an incomplete fingerprint. It does not duplicate
raw payloads, change the capture, or share/export anything automatically.

```sh
mkdir ./result
# Run a reconstruction engine to produce result/surface.ply and result/plan.json.
# Write engine-settings.json separately, e.g. {"voxel_m": 0.1}.
python3 -m tools.reconstruction.artifact create ./recording ./result \
  --segment 0 --input raw_depth --engine projective-tsdf --version reference-1 \
  --settings ./engine-settings.json --status partial --pose-basis recorded \
  --artifact surface_points surface.ply measured --artifact wall_proposals plan.json
python3 -m tools.reconstruction.artifact verify ./recording ./result
```

The `reconstruction.json` envelope contains:

- Source schema, selected segment and observed-anchor metric coordinate frame;
  complete/recovered source status, counts of selected segment observations,
  declared input source names (poses implicit), per-file byte counts and
  SHA-256. Counts are available observations, **not** per-engine processed
  frames or proof all observations are calibrated.
- Declared engine, version, settings, complete/partial result and pose basis.
  These are caller assertions, not a proof of which algorithm produced bytes.
  Every manifest is candidate-only.
- Outer schema 2 adds an explicit result `coordinate_frame` for gravity-aligned
  geometry: name `gravity_aligned_anchor_relative_metres`, origin
  `observed_anchor_origin`, a row-major nine-number proper rotation
  `level_from_anchor`, and `max_up_deviation_deg`. Source identity remains
  schema 1 with observed-anchor coordinates. The frame uses one shortest
  rotation from mean tracked anchor gravity to +Y; maximum angular deviation
  must be at most 1° (provisional numerical/engineering gate, not measured
  floor accuracy). The Android verifier recomputes both from the fingerprinted
  pose index. All surface and wall/door coordinates in this result use the
  levelled frame. It preserves the origin and uses recorded poses, **not**
  trajectory correction. Schema 1 retains its old meaning.
- Artifact kind, role, relative file path, byte counts and SHA-256. A first
  narrow vocabulary: surface points/mesh as derived geometry candidates,
  wall proposals as derived plan candidates (explicit finite wall/door
  segment lists), optional pose solution as derived pose candidate, Gaussian
  splat as appearance-only. Refined pose basis requires a declared pose
  solution; its schema and source-link validation belong to the subsequent
  engine/pose integration, not this integrity envelope. Each artifact declares
  `measured` (derived from measured observations, not a confirmed surface) or
  `learned_assisted` with one or more named model-weight SHA-256 digests, supplied
  with `--model KIND NAME WEIGHTS_SHA256`. Missing or malformed learned model
  provenance is rejected. Scene-trained splat geometry from images remains an
  appearance-only artifact; use learned_assisted if pretrained learned evidence
  contributed, and retain engine settings for per-scene optimization. Each
  method/variant writes a separate package (one artifact per kind).

The package must be distinct from the recording, contain only declared files
(and the manifest), avoid symlinks, and use unique kinds and relative paths.
Relative path metadata is limited to 4,096 UTF-8 bytes and 64 components,
with no control characters. This protects provider traversal bookkeeping;
it does not limit artifact bytes, recording size or recording duration.
Verification recomputes source and artifact hashes, refuses missing, changed,
duplicate or unlisted artifacts, changed role/metadata and invalid plan segment
shape. Hashes are **not authentication** or proof of sensor correctness,
artifact metric alignment, execution provenance or a physically sound plan.
Use inactive immutable captures and derived directories. This format does not
yet validate arbitrary mesh/splat/pose-solution contents or prove a proposed
plan's topology. The app must not accept/replace a plan based on this envelope
alone. It should later verify source/segment/pose associations with actual
engine artifacts, preview estimated candidates and preserve original/manual
walls and measurements until explicit user acceptance.

No home data is needed for testing or exchange. Keep artifacts on the phone
or an explicitly user-controlled workstation; a saved derived result is not
an authorization to upload the underlying private recording.

## Android fingerprint boundary (#246)

The initial local Kotlin boundary, `readFingerprintCheckedCandidate`, parses
version 1 metadata and checks the exact declared source/derived file sets and
SHA-256 fingerprints against the **explicitly selected** segment. The manifest
is itself read from the package, checked again after hashing, and limited to
1 MiB of manifest metadata (not recording or geometry size). Hashing streams
in 64 KiB blocks and accepts a cancellable checkpoint. For this first boundary,
local directory and regular-file paths are supported; the separate document-tree
adapter below reads selected provider content directly. Unknown package
files/directories, symlinks, out-of-root paths, mixed roles, incomplete model
metadata and source mismatch fail. Fingerprints are identity, not signatures.

This is **not yet an Android reconstruction importer or plan validation**.
Actual capture stream/segment observation counts and the candidate plan contents
require separate validation for a bounded preview, as do transformations for refined
poses before any future acceptance. This fingerprint step alone does not accept,
mutate, upload or launch an engine. A partial candidate and appearance-only splat must
remain distinguishable from a metric plan. The checked result cannot certify
geometry quality or replace confirmed/manual walls.

The cross-language synthetic ZIP under app unit-test resources comes from the
existing `tools.reconstruction.test_recording.ReconstructRecordingTest.planar_capture`
fixture and the real host pipeline: 2 m surface, 400 derived vertices, one
estimated wall, one observed route edge. The Python test regenerates the source
and output, compares every payload byte (manifest semantic JSON equality because
unordered observation keys can differ), then Kotlin uses the independently
generated package to test fingerprints and failure paths. No home or other
personal data is included.

### Plan content and observation coverage (candidate-only)

After fingerprint verification, the Android plan reader parses the exact
fingerprinted wall-proposal JSON bytes. It rejects changed or unreadable files,
non-finite or quoted coordinates, degenerate segments (including endpoints that
collapse at display precision), duplicate/reversed segments, malformed geometry
and invalid coverage. Coordinates remain metres in the declared recording
anchor's X/Z frame, **not** editable plan coordinates. A surface or appearance
artifact alone cannot be opened as a metric plan. The read-only preview uses the
source index check below, displays recovered/partial source status, and does not
authorize acceptance or automatic writes.

The plan JSON has a separate metadata working bound (16 MiB) for parsing;
recordings and binary geometry continue to use streamed fingerprinting without
size quotas. A plan that cannot be read within the metadata bound is refused
explicitly, not truncated. The reader turns invalid data and local file errors
into one safe failure outcome, but propagates cancellation and interruption.

For a producer that has observed-surface or free-space evidence along a
**declared candidate wall**, add optional versioned coverage metadata to
`plan.json`. Omitting it means coverage is unknown; older packages remain
readable. For example (a surface evidence band, an unknown band and a
contradicted/free-space band):

```json
{
  "walls_xz_m": [[[0, 0], [2, 0]]],
  "doors_xz_m": [],
  "coverage": {
    "schema_version": 1,
    "floor_y_m": 0.0,
    "height_edges_m": [0.0, 0.5, 1.0, 1.5],
    "observation_basis": "recorded_depth",
    "count_basis": "cells",
    "wall_spans": [{
      "wall_index": 0,
      "start_fraction": 0.0,
      "end_fraction": 0.5,
      "bands": [
        {"surface_count": 4, "free_space_count": 0},
        {"surface_count": 0, "free_space_count": 0},
        {"surface_count": 0, "free_space_count": 3}
      ]
    }]
  }
}
```

- `wall_index` indexes the corresponding directed segment of
  `walls_xz_m`; fractions are in [0,1] and increase in that segment's
  direction. Subspans for one wall may touch but must not overlap. The
  coverage is not an extra wall, door or automatic completion of a gap.
- `floor_y_m` is in the manifest's anchor frame; strictly increasing
  nonnegative height edges are metres above that floor, one band per
  consecutive pair. Counts are nonnegative integers of the declared basis
  (`cells`, `rays` or `pictures`), not probabilities or independent measurements. Picture counts can avoid treating thousands of same-image rays as independent, but pictures can still share pose and scene errors.
  Counts from different engines/bases need not be comparable.
- Observation basis is `recorded_depth`, `geometry_candidate` or `mixed`.
  Direct or mixed recorded-depth evidence requires declared raw or smoothed
  depth input. Other reconstructed geometry inherits the envelope's measured
  vs learned-assisted provenance and model hashes; never call a camera
  frustum or learned prediction a directly recorded surface.
- Surface-only counts, free-space-only counts, conflicting nonzero counts and
  both zero are distinct. A majority of hits and a minority of noisy free-space
  observations can coexist; preview must retain and show counts or their ratio,
  not only the categorical state. Neither a positive count nor a geometric prediction
  confirms a wall. A missing band/span is unknown, not an opening. An unobserved
  region without a declared candidate wall needs separate spatial coverage
  guidance, not an invented wall coordinate.

The existing Python-generated synthetic plan is exercised by Android unit tests.
The coverage example is a structural fixture only, not a claim that the current
wall estimator has computed these counts. Claude's revised host wall extractor
may populate them once the final evidence representation is agreed.

### Selected source indices

The Android reader now distinguishes complete-source index agreement from
recovered/unverified source indices. For completed local captures it streams
the original poses.csv, depth.csv, video.csv, feature_points.csv and
planes.csv where declared, with the same header constants as the writer and
the host's 4 KiB per-row working bound. It checks ordered contiguous record IDs,
run times, enabled streams, tracked camera/anchor presence, actual selected
segment counts for poses, raw/smoothed depth, video and geometry, relevant
completion totals and exact index bytes/SHA-256. A forged declared count, source
segment, inactive input stream or malformed selected index is refused even when
the package contains matching file fingerprints.

This check is **not the full capture reader**: it does not decode depth/video
or geometry payloads, validate every auxiliary or RF row, resolve every pose
link, or prove registration or wall accuracy. A recovered source explicitly
reports RECOVERED_UNVERIFIED; it must not be presented as complete (a matching
valid-prefix recovery implementation remains work). The read-only preview flags
this status; recovered candidates cannot create a floor copy. Fingerprints alone still do not establish geometry accuracy or registration.

### User-selected directory boundary

The Android reader also supports a read-only document tree, chosen with the
Storage Access Framework directory picker. Document IDs
come from the selected provider's child listings, not from concatenated
filesystem or manifest paths. The verifier rejects duplicate names, aliased
document IDs, undeclared files/directories and missing artifacts, streams the
declared artifact lengths and hashes, and rechecks the manifest, parsed plan
bytes and the directory snapshot. It validates fingerprints against the
chosen local recording and expected segment, including the complete source
index checks above. Partial/recovered status is retained.

No package staging copy, arbitrary binary byte quota, persisted URI
permission or broad storage permission is needed by the adapter. A directory
provider can be mutable or unavailable; a failed check returns an invalid
candidate, and cancellation/interruption is propagated. This is a bounded
read-only verification pass, not an atomic snapshot of a remote provider or
authentication. In debuggable builds only, Recordings offers **Preview plan**.
Use the selected source recording and unpacked candidate folder containing
`reconstruction.json`, produced by the host tools. This experimental screen
shows the limits rather than treating verification as acceptance; release builds
do not offer it until geometry and workflow validation. Provider errors at the
screen boundary report an invalid candidate; coroutine cancellation still propagates.
The chosen recording is matched against the candidate's declared segment
(the segment is shown, not silently applied). Canvas uses equal aspect in
anchor X/Z coordinates, shows numeric candidate extents, and distinguishes
wall and door candidates. Optional declared coverage is inspectable by
span/height band, retaining surface and free-space counts and provenance.
The preview itself creates nothing. In debuggable builds, **Save as new
editable floor** requires explicit confirmation, a complete matched recording
index and a plan with wall geometry. It rechecks local recording fingerprints
while reserving that recording against export or deletion. The verified
in-memory plan is copied into a new floor under **Reconstructed plans** with
a new identifier, empty survey, estimated wall/door flags and metric X/Z
mapped to plan X/Y without snapping or scaling. Existing opening precedence
and editable floor size bounds apply. Its display name records the candidate segment and a short plan artifact digest; the floor keeps structured engine, evidence, model weight hashes, full artifact digest, segment, pose basis and partial/complete provenance in Details and version-2 backups; gravity-aligned frame provenance is retained in version-3 backups. Older backups remain readable. It does not keep the recording identity or local path.
Measured comparison packages explicitly mark
`experimental_unvalidated_geometry: true` in result settings. They may be
inspected but cannot be copied to an editable floor until the engine is
validated. The database transaction must succeed before the new floor is listed.
Verification is cancellable before the transaction. This is a separate
editable estimate, not geometry acceptance, registration or replacement of
an existing plan; no Wi-Fi readings or original recording are changed. Old floor records and version-1 backups remain readable. The preview and copy remain internal-test-only.
