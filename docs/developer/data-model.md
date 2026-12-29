# Data and coordinate contracts

## Model and identity

`Floor` has a random ID, property/name, dimensions and origin, optional private imported PNG, wall segments, surveys and an optional `WalkDraft`. The ID is the stable persistence key, not the display name. A floor always retains at least one survey slot. `Wall` contains two horizontal points plus door/estimated flags; estimated walls are editable and doors do not block interpolation.

`Survey` has a random ID, start timestamp, sample list, optional depth-geometry flag and the locally bound SSID. SSID binds to the first known network; an observation with no usable SSID remains network-not-verified even if a later reading is known. SSID is local metadata and is omitted from exported rows. Do not treat matching SSID as proof of the same access point.

`Sample` is a position and optional metric values. It includes the capture time, automatic/manual flag, frequency and link rate, optional AP BSSID and target based on identifier preference, uncertainty flags and ping outcome. Empty or unavailable data must remain nullable; do not use zero as a missing sentinel. Floor and survey IDs and sample timestamps must survive persistence/editing as intended; Sample itself has no independent ID.

| Field | Unit / meaning |
| --- | --- |
| Pt.x, Pt.y; origin, width, height | Horizontal metres; plan X to right, Y down. |
| Sample.height | Metres relative to detected floor when known, nullable. |
| Sample.time; Survey.started | Unix epoch milliseconds (persisted). |
| frequency | MHz; unavailable older/invalid means unknown band. |
| rssi | dBm (connected Wi-Fi signal). |
| link | Mbps, link rate reported by platform; not application throughput. |
| ping, loss | Round-trip ms; packet loss percent. |
| down, up | Mbps of active throughput test. |
| rssiUnchangedMs | Elapsed duration ms of unchanged observed RSSI; nullable for old data. |
| apIdentityAvailable, pingOutcome | Uncertainty and probe provenance; nullable for old records. |

ARCore uses Y-up world coordinates. App horizontal points map AR X/Z to plan X/Y; vertical height is relative to detected ground when available. `Registration.between` aligns two landmarks using rotation and translation, with distance consistency checks, not scale fitting. Standalone app coordinates are ARCore X/Z; the separate offline validation route chooses a reference frame with X from A toward B and Y to the right while facing B. Imported plan coordinates stay in that plan's frame. The PLY export stores height on Z and projects unknown heights to zero. The current export has a known handedness problem pending [#93](https://github.com/datapagan1/wifi-heatmap/issues/93); do not assume the PLY Y axis is directly interchangeable with the plan/CSV Y axis after the fix. Preferences for feet change display/entry conversion only, not canonical stored metres.

Scale changes rescale floor dimensions, origin, wall endpoints and the horizontal sample positions of all surveys on the floor. A depth-geometry survey locks the floor scale. Preserve IDs and metric values. Do not use manual rescaling to mask camera drift.

## Persistence

- Room database `MapsDb`, version 1, stores `Part(floorId,position,payload)`, ordered pieces of JSON for a complete floor. Parts stay small to avoid Android CursorWindow limits. `decodeFloor` checks contiguous part indices, matching IDs and non-empty surveys, and resolves openings.
- `Plans.replace` performs transactional delete/insert for a full floor snapshot. Per-floor pending write tracking distinguishes visible optimistic state, failed/retrying writes and durable storage. Failed writes are not reported as durable; retry uses the latest snapshot.
- DataStore `options` stores serialized preferences. PNG files are named by floor ID; binary XYZ depth files by survey ID, in app-private storage.
- `WalkDraft` records the projected survey and optional estimated walls/bounds. Standalone walks can update the plan; aligned walks preserve the imported/drawn plan. On recovery or normal finish, merge the draft with the appropriate survey history and clear it. Checkpoints do not promise recovery of live AR tracking or unsaved depth geometry.
- Deletion writes database state first, then removes only unreferenced private assets after considering committed and local references. Markers support deferred deletion. Unreadable records protect potentially shared data. On corrupt DB, keep original files; successive fresh starts use new numbered database files rather than wiping history.

When changing serialized fields, maintain defaults and test historical records. If schema changes become necessary, plan an explicit migration with regression tests; never silently drop private data. Do not persist BSSID or probe destinations unless identifiers are enabled. See [user privacy](../user-guide/privacy-and-recovery.md).
