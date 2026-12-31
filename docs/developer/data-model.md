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

ARCore uses Y-up world coordinates. App horizontal points map AR X/Z to plan X/Y; vertical height is relative to detected ground when available. `Registration.between` aligns two landmarks using rotation and translation, with distance consistency checks, not scale fitting. Standalone app coordinates are ARCore X/Z; the separate offline validation route chooses a reference frame with X from A toward B and Y to the right while facing B. Imported plan coordinates stay in that plan's frame. The PLY export stores height on Z and projects unknown heights to zero. PLY Y has the opposite sign to plan and CSV Y: the plan has Y down, and negating it keeps the export right-handed so that 3D viewers do not mirror it. Preferences for feet change display/entry conversion only, not canonical stored metres.

![Coordinate conversion diagram: standalone AR X/Z becomes plan X/Y; PLY negates plan Y and uses Z for height.](../images/coordinate-frames.svg)

Scale changes rescale floor dimensions, origin, wall endpoints and the horizontal sample positions of all surveys on the floor. A depth-geometry survey locks the floor scale. Preserve IDs and metric values. Do not use manual rescaling to mask camera drift.

## Persistence

- Room database `MapsDb`, version 1, stores `Part(floorId,position,payload)`, ordered pieces of JSON for a complete floor. Parts stay small to avoid Android CursorWindow limits. `decodeFloor` checks contiguous part indices, matching IDs and non-empty surveys, and resolves openings.
- `Plans.replace` performs transactional delete/insert for a full floor snapshot. Per-floor pending write tracking distinguishes visible optimistic state, failed/retrying writes and durable storage. Failed writes are not reported as durable; retry uses the latest snapshot.
- DataStore `options` stores serialized preferences. PNG files are named by floor ID; binary XYZ depth files by survey ID, in app-private storage.
- `WalkDraft` records the projected survey and optional estimated walls/bounds. Standalone walks can update the plan; aligned walks preserve the imported/drawn plan. On recovery or normal finish, merge the draft with the appropriate survey history and clear it. Checkpoints do not promise recovery of live AR tracking or unsaved depth geometry.
- Deletion writes database state first, then removes only unreferenced private assets after considering committed and local references. Markers support deferred deletion. Unreadable records protect potentially shared data. On corrupt DB, keep original files; successive fresh starts use new numbered database files rather than wiping history.

## Floor backup format

`backup/Backup.kt` packs one floor into a ZIP and always writes it [encrypted](#encrypted-format). Nothing decrypted is written to disk before the floor is restored. Plain ZIP backups from earlier builds are recognised by their first bytes and still restore without a passphrase.

| Entry | Contents | Limit (decompressed) |
| --- | --- | --- |
| `floor.json` | `{"version":1 or 2,"floor":Floor}`, the same serialized model as the database | 16 MiB |
| `plan.png` | The plan image, present only if `floor.image` | 32 MiB, at most 2400 pixels per side |
| `geometry-<n>.xyz` | Depth points of `floor.surveys[n]` (from 0), present only if its `geometry` is true; big-endian float triples | 180,000 points x 12 bytes |

The whole archive is limited to 64 MiB and 256 entries. A floor may have at most 2,000 walls after openings are cut, 100,000 samples and 1,000 surveys. Backup applies the same checks as restore.

Backup removes `Sample.bssid`, `Sample.target`, `Survey.ssid` and `walkDraft`, and sets `hasUnverifiedReadings` on surveys with readings. It refuses a floor with an unfinished walk draft. App settings are not included.

Restore validates every entry before writing, removes the same private fields again in case the file was edited, gives the floor and surveys new IDs, writes the files and then the record, and removes its own files if the record is not stored. Entry names are only compared with the expected ones, never used as paths. Other entries are ignored, except that path-like names (`..`, a leading `/` or a backslash) and duplicates are rejected. If the process is killed during a restore, unused files can remain in private storage; no floor appears.

Version 2 adds optional reconstruction provenance (engine/version, segment, pose basis, result status, evidence, artifact SHA-256 and model names/weights hashes), without recording identifiers or paths. Ordinary floors remain version 1; both versions restore. The encryption container version is unchanged.

Raise `version` when an older app could not read a new backup, including when a serialized field is added. Keep reading older versions.

When changing serialized fields, maintain defaults and test historical records. If schema changes become necessary, plan an explicit migration with regression tests; never silently drop private data. Do not persist BSSID or probe destinations unless identifiers are enabled. See [user privacy](../user-guide/privacy-and-recovery.md).

The separate experimental [multimodal capture format](capture-format.md) defines raw depth, observed poses, Wi-Fi events and recovery for acquisition runs; it is not the normal stored survey model.

### Encrypted format

`SealedBackup.kt` encrypts the backup ZIP with a passphrase. The file is named `wifi-heatmap backup <date>.whbackup` and typed `application/octet-stream`, so that the file picker keeps the extension. The restore picker accepts any type.

The app offers a generated passphrase: 28 characters of Crockford's Base32 from `SecureRandom` (140 bits), in groups of 4 joined by hyphens, sealed exactly as shown. On restore, text that could be one (28 such characters once spaces and dashes are removed, any case, `O` read as `0`, `I` and `L` as `1`) is first tried in that form and, only if that passphrase is wrong, then exactly as typed. A person's own passphrase is sealed as typed (after NFC). If it happens to equal a generated one exactly, it therefore also opens in those other spellings. Once the app has asked for a passphrase, it accepts only an encrypted file, even if the chosen file was replaced meanwhile. No passphrase is stored.

| Bytes | Contents (version 1) |
| --- | --- |
| 0-6 | ASCII `WIFIHMB` |
| 7 | Version, 1 |
| 8-23 | Random salt |
| 24-35 | Random nonce |
| 36- | AES-256-GCM ciphertext of the ZIP, then the 128-bit tag |

Bytes 0-35 are the associated data. Sealing requires at least 12 characters (Unicode code points after NFC) and a ZIP of at most 65 MiB. A passphrase is at most 1,024 bytes in UTF-8. A wrong passphrase and a damaged file cannot be told apart.

The 256-bit key is Argon2id, version 0x13, of the NFC-normalized passphrase in UTF-8 and the salt, with 256 MiB of memory, 3 passes and 4 lanes. These are the fixed cost of format version 1: they are not stored in the file, and there is no fallback or per-device setting. The app fills the lanes on one thread, which gives the same key. A phone that cannot allocate the memory is told so and nothing is produced; Android may instead end the app when memory runs out. The ZIP is encrypted in memory, where the platform cipher keeps a second copy of it, so the manifest asks for a large heap; `BackupDeviceTest` checks the largest size.

Argon2 is the [reference C code](https://github.com/P-H-C/phc-winner-argon2), tag `20190702` (commit `62358ba2123abd17fccf2a108a301d4b52c01a7c`), unmodified in `app/src/main/jni/argon2/` and built with `ARGON2_NO_THREADS`, used under CC0 1.0 or Apache 2.0. `ci/quality` fails if a file differs from `SHA256SUMS`. To update, copy the same files from the new tag (`thread.c` is not used), regenerate `SHA256SUMS`, and update the tag here, in `ci/sbom.py` and, if the licence changed, `compliance/notices/Argon2-LICENSE.txt`. The known vector and an independently computed one must still pass.
