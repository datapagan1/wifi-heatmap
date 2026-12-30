# Manual surveys and imported plans

## Draw a plan

In New survey select **Draw**, then open **Edit**. One finger draws or moves. Two fingers always move and zoom the plan.

| Tool | What to do |
| --- | --- |
| **Room** | Drag from one corner to the opposite one. The label shows both sides. |
| **Wall** | Drag from one end to the other. The label shows length and angle. |
| **Select** | Tap a wall, or inside a room. Drag it to move it, or drag a round handle to move a corner. |
| **Door** | Tap a wall to add a 90 cm door. |
| **Erase** | Tap a wall or door within 40 cm to remove it. A door becomes wall again. |

![Drawing a room in Edit. A label above the finger shows 3.25 m by 3.25 m.](../images/plan.png)

*Simulated example: dragging out the last room of a floor.*

- **Snapping:** ends catch nearby corners first, then walls, then straight and 45 degree lines, then the grid. A ring and a word such as **Corner** show what was caught. The grid is 25 cm, or 5 cm when you zoom in.
- **Exact sizes:** after drawing or selecting, choose **Set size** to type a length and angle, or both sides of a rectangular room. The arrows move the selection by 5 cm.
- **Joined walls move together.** A door keeps its width and its place in the wall. If a change would squeeze out a door or cross another wall, the plan shows **Does not fit here**, and letting go changes nothing.
- **Without dragging:** tap two opposite corners of a room, or both ends of a wall. In Select, tap a corner, then its new place.
- A room can share part of a longer wall. It then moves along that wall, but not away from it. A room is recognised only when its walls close and no other wall stands inside it. Otherwise select its walls one by one. Deleting a room keeps the walls it shares with the next room.
- **Scan estimates:** select an orange wall to correct it, then choose **Mark as correct**. If most of them are wrong, choose **Delete all orange walls**. Walls you drew or marked as correct stay, and so do all readings. **Undo** brings the orange walls back.
- Undo/Redo edits. When a save fails, wait for the persistent warning to clear before relying on the operation as durable.

## Import and calibrate

Choose Import; select a PNG, JPEG or PDF file/page. Confirm a meaningful scale by choosing Edit → Scale, marking two points a known distance apart, entering the actual length in the configured units and applying. Trace walls so the interpolation can account for them. The file is stored as a private plan image, not parsed into authoritative wall geometry.

![An imported floor plan in Edit with Scale selected. The first point is marked at one end of a 5.00 m dimension line.](../images/scale.png)

*Simulated example: the first point marks one end of a known 5 m length. Tap the other end, then enter the length.*

Scale calibration changes the floor's dimensions, origin, wall endpoints and historical horizontal sample positions together. Changing the units preference to feet changes the displayed numbers, not stored metric coordinates. A floor with a depth-geometry survey cannot be rescaled.

## Measure manually

Open Survey, tap your position, choose Measure, and stand still until the reading completes. Tap a dot to inspect a reading; if multiple readings share a position, check the details before removing one. Use the same network name across a survey. Do not rely on an AP identity when Android has hidden it.

For Download and Upload, select a surveyed position, tap **Speed test**, read the consent information, then tap **Agree & test**. Stand still until it finishes. These metrics come from active speed tests, not automatic signal sampling. Gateway ping probing is enabled by default even during walking; turn probing off in Settings for a passive signal-only survey.

Use Details to create a fresh survey on the same floor to record a changed AP placement, channel configuration or another band. This preserves existing survey history. Choose the active metric in Layers; see [interpretation](metrics.md).

## Use the floor plan with TalkBack

1. Open a drawn plan and select **Edit** and **Wall**. Move TalkBack focus to **Floor plan**. Listen for the cursor coordinates in metres.
2. Double-tap to select the first endpoint. Listen for **First point set**. Open the TalkBack actions menu and choose **Right 25 centimeters** four times. Double-tap again to finish a one-metre wall. **Undo** and **Redo** let you check the edit.
3. Choose **Survey**. Move the cursor with the directional actions, double-tap to select the spot, then choose **Measure**. Selecting a spot alone does not run a test.
4. To inspect an existing reading, choose the metric in **Layers**. Focus the plan and use **Next reading** or **Previous reading**. These actions move between recorded positions on that layer and band. When comparing surveys, the plan announces an estimated comparison instead of offering individual reading actions. Double-tap to inspect a position. Repeat at the same spot to cycle through readings stored there.
5. Choose **Fit** to reset the view and cursor.

For a device check, repeat in portrait and landscape with the system font size at 200%. Check that you can reach each control in order, hear the coordinates and measurement units, and scroll to **Clear point**, **Undo** and **Redo** without losing the selected endpoint. Record the device, Android version and TalkBack version with any issues.
