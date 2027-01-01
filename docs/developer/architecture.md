# Architecture and data flow

All application code is under [app/src/main/java/dev/datapagan/heatmap](https://github.com/datapagan1/wifi-heatmap/tree/main/app/src/main/java/dev/datapagan/heatmap); native code under [app/src/main/jni](https://github.com/datapagan1/wifi-heatmap/tree/main/app/src/main/jni). This is an app architecture guide, not a published library API contract.

![Data flow from Compose survey actions and optional AR tracking through Maps to on-device storage, field rendering and exports.](architecture-flow.svg)

In text: Compose screens collect state from Maps, the persistence-oriented ViewModel. Diagnostics supplies measurement samples with connection identity and uncertainty. Optional AR tracking supplies positions and estimated walls. Maps persists floor snapshots, then the active survey's readings and walls drive the heatmap renderer and export. No remote server is needed to store projects.

## Responsibilities

| Area | Source | Responsibility |
| --- | --- | --- |
| App navigation | MainActivity.kt, Workspace.kt | Create/open floor, settings, permission requests, editing, survey controls and lifecycle-sensitive UI. |
| Model & interpolation | Model.kt, rendering/Field.kt, network/Connection.kt, network/RssiTracker.kt | Floor/survey/sample/wall data, SSID policy, freshness flags, metric layers and inverse-distance field. |
| Measurement | `network/Diagnostics.kt`, `network/Connection.kt`, `network/RssiTracker.kt` | Connected Wi-Fi readings, SSID/AP identity, stale-RSSI warnings and network-bound ping/throughput; reject changed connections. |
| Camera mapping | `walk/`: WalkSupport.kt, Walk.kt, WalkScreen.kt | Optional ARCore compatibility, lifecycle and frame tracking, plane/depth capture, fresh pose gating and alignment. |
| Tracking & diagnostics | `tracking/` | Pose freshness, frame and tracking durations, same-mark loop displacement, local IMU listener delivery counts. |
| Geometry | `walk/Mapping.kt`, `evidence/`, `walk/WalkGaps.kt`, WalkDraft.kt, DepthWalls.kt, native evidence.cpp | Separate survey cloud and evidence grid, wall fitting, path vetoes, conservative preview gaps, plan transform and drafts. |
| Rendering | plan/PlanCanvas.kt, rendering/Raster.kt | Compose plan canvas, accessibility controls and legend, off-main heat raster and export rendering. |
| AR signal overlay | `overlay/` | Anchor-local measured signal marks, observed-floor field tiles, placement, background raster work and GL rendering. |
| Persistence | Store.kt, FloorWrite.kt, SaveStatus.kt | Room storage, immutable floor snapshots, ordered writes/retries, file ownership, durable recovery/deletion and UI save status. |
| Exports | Export.kt, rendering/Raster.kt | CSV/PLY text and PNG layout using shared metric/geometry interpretation. |

![Diagram contrasting visible in-memory survey edits, checkpoints, successful database writes, retry and explicit sharing.](../images/save-lifecycle.svg)

*The latest visible snapshot is not necessarily durable. Recovery, export and backup are separate operations.*

## Important algorithm and lifecycle contracts

**Measurements:** read the currently connected Wi-Fi transport; validate RSSI and frequency. Preserve the sample identity while awaiting a probe. Bind sockets, DNS and probes to the relevant network. If network/AP/frequency changes, do not attach results that can no longer be attributed to the sample. Unknown AP identity and stale RSSI are uncertainty indicators, not permission to invent a value.

**Tracking:** ARCore camera frames are throttled to roughly 150 ms for status, and depth collection is additionally rate-limited (about 350 ms when available). Ignore old session-generation callbacks and invalid/stale frames; a pose is fresh for up to 750 ms. Automatic Wi-Fi sampling uses fresh tracking, roughly once a second when active. Registration is a rigid transform; loss before the second landmark invalidates the first mark.

**Geometry:** A standalone depth walk has two separate representations. The survey captures smoothed depth into a bounded 180,000-point voxel cloud for the saved geometry and PLY export. That cloud is not the wall fitter's input. The separate evidence estimator uses the camera pose with raw depth and its confidence, and with smoothed depth at the lowest accepted confidence, because raw depth is often empty on blank walls. Each source is tried on its own, accepts a newer timestamp only once and keeps its own grid. The depth timestamp need not equal the camera timestamp. Sampling is bounded; one worker integrates evidence off the camera thread, with no pending frame queue.

![Two independent depth paths: raw depth with confidence, and more weakly smoothed depth, feed a transient hit and free-space grid for wall estimates; smoothed depth feeds a saved point cloud for PLY export.](depth-evidence-flow.svg)

- **Evidence:** sparse 5 cm cells in AR world X/Z contain eight 25 cm floor-relative hit bands and a weighted ray-pass accumulator. Reject invalid or low-confidence pixels; unknown space is not free. One image contributes at most its maximum weight per cell/band and per pass. The floor reference is established from plausible camera height above observed surfaces; a confirmed large downward shift restarts this grid.
- **Two sources:** the fitter runs on the raw grid and on both grids together. Every wall that raw depth gives alone is kept, so free space seen by smoothed depth only counts against walls that need smoothed depth. Smoothed depth can also not move a raw wall; it only adds the parts that no raw wall covers. Raw free space and the walked path count against every wall. Both grids follow every floor change, even while one of them gets no images. Smoothed depth can invent surfaces, so its walls are counted separately in the report.
- **Three plans:** `wallCandidates` computes the plans from surfaces, from depth and combined from one snapshot. Combined takes exact depth, then surfaces that no exact wall runs along, then smoothed-only walls. No source may fill a gap of doorway width between two walls from better sources. A parallel part within 40 cm of a better source is dropped: a heuristic, which can also remove a real second wall that close. On a new depth-capable floor, the Finish dialog uses a single stopped evidence snapshot. Combined is initially selected; surface-only and depth-only share the same bounds and walked path. Only the explicitly selected estimate is saved. On other walks the existing fallback remains. Before opening the comparison, persist an unfinished draft with Combined walls and geometry=false (the cloud is not yet written); recovery remains an explicit Keep/Discard choice. A failed checkpoint is disclosed. Save failure retains the comparison for retry; continuing discards candidates and refreshes the normal checkpoint, not survey readings, and any recording ended at Finish. How good ARCore's surfaces are can only be judged on a phone: no simulation or public recording here contains them.
- **Wall fitting:** stop admission and drain the worker before JNI extraction. The fitter requires tall structural support and penalizes ray-pass evidence. The sampled walking path is segmented at tracking gaps; wall tidy is followed by a path-intersection veto. If no depth walls survive, detected vertical planes provide rough estimates, with free-space openings split and path conflicts removed. Transform endpoints to plan coordinates after fitting. No semantic room understanding or guaranteed closed rooms; never replace existing plan walls on an aligned walk.
- **Conservative joins and preview:** merge collinear projections without bridging doorway-sized gaps; join corners only when their ends are close and straighten only nearly aligned angles. Live preview ends are provisional; unmatched ends indicate possible gaps rather than missing walls that must be closed. Never silently add a wall just to close a room.
- **Limits:** each evidence grid has a 200,000-cell budget and a 100,000-point path budget. Saturation is reported; path saturation disables estimates. The tracking report distinguishes accepted depth images, pixel qualification/integration, cells, floor changes, lag and wall source counts. Incomplete evidence can legitimately produce missing walls. The transient grid is not a saved point cloud or an opt-in research recording.

The [full recording format](capture-format.md) is a separate, manually started source stream; ordinary wall estimation does not save raw frames.

**3D viewer:** The `viewer/` package owns the read-only model and display. PlanModel builds a finite, read-only mesh from the selected floor's resolved wall segments (doors are openings, not extrusions), centered in metre-based X/Z coordinates with Y up. Wall height is explicitly assumed and viewer-only. ModelTexture composes the same heat raster over the plan image when present. ModelRenderer has its own GLES2 surface and depth buffer, with orbit/pan/zoom controls; it never creates an ARCore session. Saved XYZ points can be displayed separately in the same frame; neither the plan nor the point cloud is changed. Rendering uses bounded display buffers and reports unavailable geometry rather than silently deleting it.

**Heatmap:** Field groups valid values spatially by bounded reach. At measured positions use the mean of coincident readings; elsewhere use inverse-distance-squared weights at the configured radius and a smooth 15% shoulder to zero. Confirmed solid walls block; an estimated wall reduces influence to one quarter (even if duplicated), and doors do not block. The strongest contributing sample sets visual opacity, and comparisons use the weaker of both supports. No candidates yields null, not zero. Raster generation uses a cancellable background coroutine; the display and PNG share metric scale/color and band-label logic. This is a local interpolation heuristic, not a physical propagation simulation.

**Threading and persistence:** UI must remain responsive. IO/probes/native processing and raster computation run off the main thread as appropriate. Do not treat optimistic UI state as durable. An ordered full-floor write supersedes older snapshots; per-attempt tokens prevent stale completion from clearing a newer pending write. Keep file cleanup conservative when storage or references are uncertain.

See [data-model contracts](data-model.md) and [validation](testing-release.md) for units, schema and tests.
