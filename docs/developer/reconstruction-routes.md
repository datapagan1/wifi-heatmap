# Which way to walk

Does a different route through the same home find more wall? Only the route and
the viewing direction change here; the wall finder is the one in the app. From
[#407](https://github.com/datapagan1/wifi-heatmap/issues/407).

**Simulation only.** Visiting the corners of each room while turning the phone to
both sides found more wall than walking through the middle. Following the walls
was no better than crossing the room from corner to corner.

| Share of the true wall length found | Sweeping to both sides | Facing the nearest wall all the time |
| --- | ---: | ---: |
| Through the middle of every room, repeated | 79.5% | 44.4% |
| From corner to corner through every room | 93.3% | 62.1% |
| Around every room, 1 m from the walls | 94.4% | 65.0% |

This is with 30% of the depth missing. With other losses, drift, or depth only
from sideways movement the values change, but the order of the three routes while
sweeping stays within about 1 percentage point of this for the last two, and the
middle stays 13 to 17 points behind.

- Sweeping routes drew 0 to 4% false wall, and closed none of 198 doorways.
- Facing the nearest wall misses the corners: the picture is only about 63° wide.

## What was compared

- 36 generated homes, seeds 1001 to 1036, with 15 pieces of furniture each. They
  are **used up** for this question; a new claim needs new seeds, fixed first.
- Every route gets as many images as one round along the walls. The middle route
  is shorter, so it is repeated. Corner to corner is longer and was cut off in 29
  of 36 homes, so it did not see every room in full.
- Furniture is generated clear of the middle route by construction, so obstacle
  exposure is not symmetric. Nobody walks through furniture. Blocked steps are
  left out (9% from corner to corner, 12% around), the way around is not
  simulated, and the route counts as interrupted there.
- Found and false use 20 cm, or 30 cm with drift.

**What it leaves out:** tracking lost in front of a blank wall, ARCore's own wall
surfaces, real gaps in depth like the two minutes seen on a phone, and how people
really walk. It can suggest what to try, not how much it gains.

## Run it again

```sh
ci/test-host
g++ -O2 -std=c++17 app/src/main/jni/evidence.cpp \
  app/src/test/cpp/evidence_test.cpp -o app/build/host/routes
app/build/host/routes routes 1001 36 > app/build/host/routes.csv
```

The second argument is the first seed, the third the number of homes. It prints a
line for each home with the images, steps, blocked steps, stretches, evidence
cells and results, then the means after `#`. The additional sampled-route columns
separate the full available route from what the fixed image budget actually sees:
`unique_steps_sampled` counts distinct route indices (not distinct coordinates),
`repeated_samples` counts subsequent passes, `sampled_stretches` counts only
sampled continuous stretches, and `within_stretch_metres` sums true simulated
travel within them. It excludes unknown detours, gaps and connections between
repeats and is therefore a lower bound, not matched walking time or distance.
`all_admitted_steps_sampled` does not mean the whole planned path was traversed;
`all_planned_steps_sampled` additionally requires no steps skipped for furniture.

All 36 homes take about 12 minutes on one core.
