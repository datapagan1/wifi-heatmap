# Manual surveys and imported plans

## Draw a plan

- In New survey select **Draw**. In Edit choose Room and tap opposite corners of a rectangle.
- Use Wall for two endpoints, Door for an opening in a wall (nominal width 90 cm), and Erase to remove the nearest wall or door within 40 cm of a tap. Undo restores it. The drawing grid snaps in 25 cm steps. A shared wall opening should apply to the shared wall.
- Undo/Redo edits. When a save fails, wait for the persistent warning to clear before relying on the operation as durable.

## Import and calibrate

Choose Import; select a PNG, JPEG or PDF file/page. Confirm a meaningful scale by choosing Edit → Scale, marking two points a known distance apart, entering the actual length in the configured units and applying. Trace walls so the interpolation can account for them. The file is stored as a private plan image, not parsed into authoritative wall geometry.

Scale calibration changes the floor's dimensions, origin, wall endpoints and historical horizontal sample positions together. Changing the units preference to feet changes the displayed numbers, not stored metric coordinates. A floor with a depth-geometry survey cannot be rescaled.

## Measure manually

Open Survey, tap your position, choose Measure, and stand still until the reading completes. Tap a dot to inspect a reading; if multiple readings share a position, check the details before removing one. Use the same network name across a survey. Do not rely on an AP identity when Android has hidden it.

For Download and Upload, select a surveyed position, tap **Speed test**, read the consent information, then tap **Agree & test**. Stand still until it finishes. These metrics come from active speed tests, not automatic signal sampling. Gateway ping probing is enabled by default even during walking; turn probing off in Settings for a passive signal-only survey.

Use Details to create a fresh survey on the same floor to record a changed AP placement, channel configuration or another band. This preserves existing survey history. Choose the active metric in Layers; see [interpretation](metrics.md).
