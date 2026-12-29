# Architecture and data flow

All application code is under [app/src/main/java/dev/datapagan/heatmap](https://github.com/datapagan1/wifi-heatmap/tree/main/app/src/main/java/dev/datapagan/heatmap); native code under [app/src/main/jni](https://github.com/datapagan1/wifi-heatmap/tree/main/app/src/main/jni). This is an app architecture guide, not a published library API contract.

```mermaid
flowchart TD
    UI[Compose MainActivity / Workspace / WalkScreen] --> VM[Maps ViewModel]
    UI --> D[Diagnostics / Connection / RssiTracker]
    D --> S[Sample with readings and uncertainty]
    AR[Optional ARCore Walk GLSurfaceView] --> T[Tracking and Registration]
    T --> S
    T --> F[Plane merge / optional native depth wall fit]
    F --> VM
    S --> VM
    VM --> DB[Room floor snapshots + private PNG / XYZ]
    VM --> M[Field / Raster]
    M --> UI
    VM --> E[CSV / PNG / PLY export]
```

In text: Compose screens collect state from Maps, the persistence-oriented ViewModel. Diagnostics supplies measurement samples with connection identity and uncertainty. Optional AR tracking supplies positions and estimated walls. Maps persists floor snapshots, then the active survey's readings and walls drive the heatmap renderer and export. No remote server is needed to store projects.

## Responsibilities

| Area | Source | Responsibility |
| --- | --- | --- |
| App navigation | MainActivity.kt, Workspace.kt | Create/open floor, settings, permission requests, editing, survey controls and lifecycle-sensitive UI. |
| Model & interpolation | Model.kt, Connection.kt, RssiTracker.kt | Floor/survey/sample/wall data, SSID policy, freshness flags, metric layers and inverse-distance field. |
| Measurement | Diagnostics.kt | Android Wi-Fi connection readings and network-bound ping/active throughput; reject changed connection results. |
| Camera mapping | WalkSupport.kt, Walk.kt, Tracking.kt, WalkScreen.kt | Optional ARCore compatibility, lifecycle and frame tracking, plane/depth capture, fresh pose gating and alignment. |
| Geometry | Mapping.kt, WalkGaps.kt, WalkDraft.kt, native walls.cpp | Rigid pose registration, voxel accumulation, depth wall fitting, plane merge/corner tidy, conservative preview gaps and drafts. |
| Rendering | PlanCanvas.kt, Raster.kt | Compose plan canvas, accessibility controls and legend, off-main heat raster and export rendering. |
| Persistence | Store.kt, FloorWrite.kt, SaveStatus.kt | Room storage, immutable floor snapshots, ordered writes/retries, file ownership, durable recovery/deletion and UI save status. |
| Exports | Export.kt, Raster.kt | CSV/PLY text and PNG layout using shared metric/geometry interpretation. |

## Important algorithm and lifecycle contracts

**Measurements:** read the currently connected Wi-Fi transport; validate RSSI and frequency. Preserve the sample identity while awaiting a probe. Bind sockets, DNS and probes to the relevant network. If network/AP/frequency changes, do not attach results that can no longer be attributed to the sample. Unknown AP identity and stale RSSI are uncertainty indicators, not permission to invent a value.

**Tracking:** ARCore camera frames are throttled to roughly 150 ms for status, and depth collection is additionally rate-limited (about 350 ms when available). Ignore old session-generation callbacks and invalid/stale frames; a pose is fresh for up to 750 ms. Automatic Wi-Fi sampling uses fresh tracking, roughly once a second when active. Registration is a rigid transform; loss before the second landmark invalidates the first mark.

**Geometry:** AR planes are approximate. Depth samples are voxelized (bounded at 180,000 points), projected to horizontal X/Z and height, and fitted by the JNI wall routine. The fitter uses structural point evidence, not semantic room understanding. Merge collinear projections conservatively; preserve doorway-sized gaps against plane bridging; join nearby corners and straighten sufficiently close angles. Never silently insert a wall merely to create a closed room. Live preview ends are provisional and can differ from the final fit. Imported floor geometry is preserved.

**Heatmap:** Field groups valid values spatially by radius. At measured positions use the mean of coincident readings; elsewhere use inverse-distance-squared weights within radius, excluding readings blocked by a solid wall. No candidates yields null, not zero. Raster generation uses a cancellable background coroutine; the display and PNG share metric scale/color and band-label logic. This is a local interpolation heuristic, not a physical propagation simulation.

**Threading and persistence:** UI must remain responsive. IO/probes/native processing and raster computation run off the main thread as appropriate. Do not treat optimistic UI state as durable. An ordered full-floor write supersedes older snapshots; per-attempt tokens prevent stale completion from clearing a newer pending write. Keep file cleanup conservative when storage or references are uncertain.

See [data-model contracts](data-model.md) and [validation](testing-release.md) for units, schema and tests.
