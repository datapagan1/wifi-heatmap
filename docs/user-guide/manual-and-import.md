# Manual surveys and imported plans

## Draw a plan

- In New survey select **Draw**. In Edit choose Room and tap opposite corners of a rectangle.
- Use Wall for two endpoints, Door for an opening in a wall (nominal width 90 cm), and Erase to remove the nearest wall or door within 40 cm of a tap. Undo restores it. The drawing grid snaps in 25 cm steps. A shared wall opening should apply to the shared wall.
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
