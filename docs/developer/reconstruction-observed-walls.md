# Walls from observed height

`tools/reconstruction/observed_walls.py` turns posed depth pictures into wall
candidates for furnished rooms. The older [wall-face
proposals](reconstruction-wall-proposals.md) look at a finished surface and draw
lines along tables and sofas. This step also uses the rays: a wall must fill
most of the height that was seen, and every picture that looks past a line
counts against it.

It is a host experiment, not an app feature. It needs NumPy.

```python
from tools.reconstruction.observed_walls import observed_walls

walls = observed_walls(frames, floor_y)  # [((x, z), (x, z)), ...] in metres ```

Each frame is axial depth in metres (0 where unknown), its intrinsics and a
camera-to-world pose with Y up. The caller supplies the floor height.

## Rules

1. The main room direction comes from upright surfaces.
2. On a 5 cm plan grid with 20 height bands from 0.2 to 2.2 m, a band is filled
   if at least as many pictures hit it, or a cell beside it, as see past it. At least 60% of the
   **observed** bands must be filled, at least five of them, and one above 1.2 m
   if that height was seen. Unseen bands count neither way.
3. One side must be open: rays pass most bands 15 to 30 cm in front.
4. The strongest line wins within 25 cm of thickness. Gaps up to 30 cm are
   bridged, and pieces under 40 cm are dropped.

## Results so far

Depth from Depth Anything 3 BASE, a learned model, using pictures and poses
only. Lines count within 0.15 m and 15°.

| Scene | Used for tuning | Walls found | Walls correct |
| --- | --- | ---: | ---: |
| ETH3D office | yes | 79% | 100% |
| ETH3D pipes | yes | 80% | 75% |
| ETH3D kicker, furnished | yes | 81% | 75% |
| Simulated home 11000 | no | 70% | 98% |
| Simulated home 11001 | no | 73% | 82% |
| Simulated home 11002 | no | 53% | 70% |
| Simulated home 11004 | no | 81% | 99% |

The older step on the same kicker depth gave 75% found and 26% correct. The
reference walls for the ETH3D rooms were marked by hand from laser points before
this step was written. No rule or threshold was chosen on the simulated homes,
but a rounding fault in the room direction was found and fixed there. The
simulated homes use the `walking` camera, `material` surfaces and `gradient`
light. No wall crossed the walked path in them, and at most 10% of a doorway was
covered.

With perfect depth the simulated homes still reach only 69 to 81% found, because
the camera never faced the rest. Poses that drift 10 cm along the walk cost up
to 10 points found and 15 points correct. At 25 cm the worst home falls to 38%
found and 54% correct.

## Limits

- Only two perpendicular directions. Walls at other angles are missed.
- Tall cupboards can pass as walls.
- A gap means "no evidence". It is not a doorway.
- Walls are the seen faces, not centre lines.
- All poses are exact except in the drift check. Nothing here was measured on a phone.
