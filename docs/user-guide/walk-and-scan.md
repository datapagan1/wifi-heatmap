# Camera mapping: Walk & Scan

## Before starting

Use a supported ARCore phone and a safe, well-lit indoor space with visible texture. Keep the phone directed at walls and floor while walking slowly; do not stare at the screen while moving. Do not enter areas where you do not have permission. Keep the phone connected to the intended Wi-Fi SSID.

Stand-alone Walk & Scan estimates wall lines in the AR frame and samples the connection once per second while tracking is fresh. On the existing plan workflow (a floor that already has walls or readings, including a previous scan), the plan stays as saved: choose two recognizable landmarks at least 75 cm apart and mark the phone positions at A and B in order. The alignment checks the measured and plan separations; if it rejects them, check the plan scale and use more widely separated landmarks. The transformation rotates/translates rather than rescaling your measured distances.

![Diagram showing how corresponding landmarks A and B on the plan and in the room establish a rigid alignment.](../images/landmark-alignment.svg)

*Mark the same two locations on the saved plan and in the room. The alignment does not change plan scale.*

## During a walk

![The app's guide: face a wall and step slowly sideways, tilt gently between the floor and the wall, and show corners and doorways from two sides.](../images/scan-guide.png)

*The app shows this, animated, when you map a new floor. While it is open, no readings or walls are collected. Tap **How to scan** to see it again; that interrupts the walk and a loop check, but not a recording.*

- Move slowly, look toward textured surfaces, and revisit areas that appear incomplete. The live preview shows detected planes; rings flag unmatched wall ends on standalone walks only. These may be doorways, not missing walls that must be closed.
- On a new floor, the small map shades where the app keeps depth evidence for walls, paler where only smoothed depth reached. **Blank means unknown:** the phone may not have looked there, or its depth was missing or not usable. Before you finish, revisit places you can reach and meant to survey if they are still blank. Shaded does not mean that a wall was found or that a room is complete. After a few seconds in which no new depth was used, a line tells you so: step sideways, facing a wall.
- The final wall estimates can differ from the live planes. On a new depth-capable floor, the extractor uses depth and free-space evidence from the walk. Exact depth is often missing on blank walls, so smoothed depth fills in with less weight. Some walls may still lack enough evidence. An incomplete map is preferable to false walls. On a phone without Depth, the plan uses the flat surfaces the camera found, unless depth saw through them. These walls are rougher. On a new depth-capable floor, Finish shows three estimates from the same walk: Combined (first shown), Surfaces and Depth. Switch between them at the same scale; no option is known to be accurate. Save the selected plan, even if it has no walls, or continue scanning. Finishing ends any active recording; start another recording if you continue. If interrupted while comparing, Keep recovers the Combined estimate and readings, without a saved depth cloud; Discard preserves the earlier floor. The tracking report counts all three estimates and the selected one. Review and correct the saved plan manually.
- Readings pause when tracking is lost or stale. Reacquire tracking by facing a textured area and moving slowly. If tracking was interrupted before alignment is complete, mark A again, then B, with a fresh pose.
- For a local loop check, stand at a reproducible physical mark with the phone at a known height, wait for tracking, and tap **Mark loop start**. Walk a loop, physically return to that same mark and phone height, and tap **Mark loop return**. The report shows only the horizontal, vertical and 3D estimated endpoint distances and trial duration. After a tracking loss the distance is still shown, marked as not verified, with the number and length of the losses. Pausing, opening the guide or leaving the app cancels the trial; start it again. This is a same-session AR estimate, not proof of actual drift unless you return accurately. The two positions are not saved or exported by the diagnostic.
- If tracking is lost often, open **Tracking report** to see how often, for how long and why. Camera walks request motion listeners to help keep AR tracking stable; the report includes their registration and event rates. The tracking listeners do not save sensor readings (research recording below is separate). A phone with unavailable listeners can still attempt a walk. To check whether the app's own work is the cause, turn on **Light camera walk** in Settings and repeat the same route. A light walk measures signal only: it maps no walls or depth, draws no dots or field, does not ping and cannot record. It is a test, so turn it off again to map a floor.
- If the connection changes to another known SSID, sampling pauses. Roaming between APs on the same SSID is supported, though AP identity may be unavailable.
- Use Pause/Resume as needed. Check live status and reading count. To keep existing readings before switching to manual, finish the walk instead of discarding it.

The optional [live AR signal view](../ar-overlay.md) overlays color-coded measured RSSI dots and a translucent estimated field on the detected floor. Use the separate Dots and Field on/off chips. Dots are actual samples; hollow marks may be stale. Field color is an estimate based on nearby fresh readings and detected floor/walls; transparent areas have no estimate. Neither view claims depth occlusion, directional RF imaging or floor recognition accuracy.

## Record data

**Record data** on the walk screen saves what the phone observes for later analysis. It is separate from your survey and starts only when you tap **Start recording**.

It saves **video of your home** as the camera sees it (no sound), camera positions, depth, feature points, detected surfaces, motion and pressure sensors, light, camera calibration, Wi-Fi readings, and the names and IDs of your network and of nearby ones. Each source has its own switch and is on unless your phone lacks it; switch off **Camera video** to record without video. Video stays on the phone unless you export the recording. Network names and nearby networks need precise location, with location turned on in Android; without it the rest is still recorded. If the camera cannot start, only Wi-Fi and phone sensors are recorded. Without camera positions, depth cannot be joined into one 3D map.

The recording stops when you tap **Stop recording**, leave or finish the walk, or leave the app. Pausing the walk does not stop it. If the phone runs out of storage, it stops and keeps what it has. A message then tells you how it ended and whether any data was missed.

Recordings stay in the app, unencrypted, until you delete them. Find them under **Settings, Recordings**, with their date, length, size and whether they are complete.

- **Export** saves one recording as a ZIP file where you choose. The file is not encrypted: it holds video of your home, its shape, network names and IDs, times and phone details, and anyone who has it can read it. A cancelled or failed export removes the partial file, or tells you to.
- **Delete** removes one recording for good. It cannot be undone.

A recording still being saved can be neither exported nor deleted. Clearing the app's storage or uninstalling removes all recordings, along with your surveys.

## Finish, check, and correct

Tap **Finish** to save. Inspect the orange estimated walls in Edit, compare actual room shape and doorway widths, and correct errors manually. If the scan is mostly wrong, delete all orange walls in one step: the readings stay, and you can draw the walls yourself. Corner joining and straightening can resolve nearby wall ends but do not guarantee closed rooms or real dimensional accuracy. In Edit, a proposed straight gap is dashed on the plan: choose Add wall, Add opening or Leave gap. Where two walls would meet at a missing corner, both legs are dashed: choose Add walls or Leave gap. Use Undo if needed. The app does not automatically recognize actual openings, and other geometry may still need manual editing. Existing floor plans (drawn, imported or already scanned) are not changed by wall estimation on a subsequent aligned walk. A depth scan locks the floor's physical scale; avoid overriding a measured depth model using arbitrary plan scaling.

![App map showing a dashed gap and choices to add a wall, add an opening or leave the gap.](../images/gap.png)

*Simulated example: inspect the proposed gap before deciding; the app never silently closes it.*

Recovery keeps readings through the last successful checkpoint, and plane-only estimates where Depth is unavailable. Raw-depth wall evidence is in memory until the walk finishes; an interrupted depth walk cannot restore that evidence or unsaved point clouds. See [storage and recovery](privacy-and-recovery.md).

For physical accuracy, use the [tape-measured trial protocol](../walk-validation.md). Simulated tests are not physical-phone measurements.
