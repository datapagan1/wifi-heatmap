# RGB-D revisits and trajectory correction

This computer-side experiment asks whether returning to a previously observed
place can reduce accumulated pose drift **without deforming a reliable part of
the walk**. It is not the Android tracking implementation. Neither the
recognizer nor the graph may read reference poses; an independent scorer
receives the original reference only after the candidate result is hashed.

## Development experiment

The public [TUM RGB-D freiburg1/room sequence](https://cvg.cit.tum.de/data/datasets/rgbd-dataset)
contains registered RGB and metric depth images plus independent motion-capture
poses. The camera-only baseline uses adjacent native-rate RGB-D factors
(KLT tracking and robust metric pose estimation) with the published camera
calibration. A missing factor or a gap over 100 ms loses the global anchor;
we do not invent a bridge. From the 1,362 RGB timestamps, 1,327 frames have
paired depth (35 duplicates refused); all 1,326 attempted adjacent factors
were accepted. Forty-five of 46 fixed 1 Hz keyframes have anchored poses.

Place recognition uses SIFT and measured depth, with a minimum 20-second
separation, neighbor agreement and consistency with the estimated travelled
distance and turn. The original development recognition used a 15% relative
jump cap and a 1.5 m absolute cap. The later 10% cap produced identical
decisions on these locked numeric factors; the original recognition was not
rerun or rewritten. Five of 345 eligible pairs were accepted, all correct
against the reference, with one correlated group. Only the strongest
representative of that group enters the graph.

The graph uses first-order transported local covariance, an entire-factor
innovation gate and relative SE(3) least squares anchored to the original
first camera. It never silently applies a result to a floor plan. Development
noise scales come from 43 usable non-overlapping adjacent 1 Hz intervals
(logarithmic relative pose residuals divided by the square root of the actual
interval, mean retained). Pooled per-axis RMS is 2.98 cm and 1.24° per square
root second. Longer blocks have few observations, so the model and gate are
provisional rather than calibrated guarantees. Loop noise is 5 cm / 2° and
the squared innovation cutoff is 16.8. The admitted representative is
pair (4,36), which has 181 inliers and squared innovation 3.46.

## Locked result

| Metric | Baseline | Graph candidate |
| --- | ---: | ---: |
| Keyframe coverage | 45/46 | 45/46 |
| Position RMS | 29.10 cm | 19.14 cm |
| Position p95 | 46.33 cm | 27.46 cm |
| Position maximum | 48.29 cm | 30.14 cm |
| Endpoint position error | 34.84 cm | 24.40 cm |
| Rotation RMS | 11.71° | 5.87° |
| Endpoint rotation error | 16.33° | 6.73° |
| 2 m piece position RMS | 13.06 cm | 12.64 cm |
| 2 m piece rotation RMS | 5.32° | 4.84° |

![Position RMS and endpoint error improve after correction; the second of seven complete 2 m reference-arc pieces worsens by 1.67 cm, exceeding the 1 cm limit.](revisit-fr1-result.svg)

**The strict local harm gate fails on this development sequence.** The
6–10 keyframe piece (reference arc 2.02 m) worsens from 16.00 to 17.67 cm:
+1.67 cm against a +1 cm limit. Worst piece rotation harm is +0.34°,
within the +0.5° limit. Seven complete pieces are scored. The candidate
preserves the original timestamp and pose availability. All five accepted
transforms and the single applied transform are correct; none are false,
imprecise or unscored. No same-mark or wall/door score is available from
these poses. The global improvement does not justify loosening the gate.

## Reproducibility

Use the published [source archive](https://webshare.cvg.cit.tum.de/g/rgbd/dataset/freiburg1/rgbd_dataset_freiburg1_room.tgz)
and the exact source revisions in the [locked protocol](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8267186225).
The first two steps intentionally read no mocap poses:

```sh
# Exact original export revision: 7fbb082194aba53454b30617a3b59643dd53fb7119246ebc18c967fc37a0c73d
python -m tools.reconstruction.rgbd_export freiburg1_room.tgz fr1-export
# Exact original recognition revision: 8b34be8b1cf907dedccb97251dd407c225b096fc26f8e2cf9b7badaee7fafdd1
python -m tools.reconstruction.revisit fr1-export MANIFEST_SHA revisits.json
```

On clean merged revision
[a69bf93](https://github.com/datapagan1/wifi-heatmap/commit/a69bf93cce4f37b023689c949305afd8d5e71f8ea07d35eecefc6b58632cc5cb),
pass the locked settings file and original recognition to the numeric graph
harness. Here the capitalized arguments stand for the full digests below.

```sh
python -m tools.reconstruction.revisit_run fr1-export MANIFEST_SHA \
  revisits.json REVISITS_SHA settings.json SETTINGS_SHA graph.json
# Publish/verify the graph digest before accessing reference poses.
tar -xOf freiburg1_room.tgz rgbd_dataset_freiburg1_room/groundtruth.txt > fr1-reference.txt
python -m tools.evaluation.revisit_score fr1-export revisits.json REVISITS_SHA \
  settings.json SETTINGS_SHA graph.json GRAPH_SHA fr1-reference.txt score.json
```

Exact settings JSON, with a trailing LF:

```json
{"local_translation_m":0.02976214674531222,"local_rotation_rad":0.0216400535163002,"loop_translation_m":0.05,"loop_rotation_rad":0.03490658503988659,"max_innovation_squared":16.8}
```

| Locked file | SHA-256 |
| --- | --- |
| Source archive | `5ace47a1d2e53696bc939a84999293a04a7226958e848a609666691fd3cc38da` |
| Manifest | `4dc70019bb1e005c8877eb0e1af15ecf3bfebed429b584fa0257694148add451` |
| Native factors | `50bfaaac74c1590ec18d8f5e3e6f15ceed3bb1c890c0f73ef0dea56366955f54` |
| Recognizer | `41204adf667730c4e0dfd15a5b1721bd70b7d426297cc5b47b058ffd41429992` |
| Settings | `e4d53e80eb3df80ea695676b97c65710736400d27c429fdcedff2877d07e11e5` |
| Graph | `4c33e2590e9834fba5226e82186e6d667ff40d0cdad710a3b45745756b1e5a0a` |
| Reference | `66b6770d887a5a3b69c94c3b186c3f76fe092ca25399772177f41aed984bd1b0` |
| Independent score | `55fbd585cfae09de1787cd4d759e90e57c4714ca03c3867403b7c558cc410c0e` |

The original runs used OpenCV 5.1.0, NumPy 2.3.5 and SciPy 1.17.0; the graph
and scorer use the numeric results with NumPy and SciPy. Reference interpolation
requires a strict less-than-50 ms bracket (exact reference samples are allowed);
there is no trajectory-fit alignment or scale adjustment. See the [result
lock](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8267189242)
and [complete aggregate score](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8267194313).

This is a single development sequence, not a held-out test. None of these
results establishes accuracy on a phone.

## Held-out test v3: failed

**All three parts failed, so the correction is not accepted and is not in the
app.** Rules, code and sources were signed before any picture was made or read.
Each part was scored once. Everything used here is now development data.

| Part | What it tested | Why it failed |
| --- | --- | --- |
| A | Public TUM RGB-D recordings, our own tracking | In the office recording one tracking step broke; 42 of 88 keyframes kept a pose and nothing could be corrected |
| B | Six simulated homes with revisits, ten drifted paths each | 9.5 points more wall found, 10 required; one doorway newly closed |
| C | The same homes, our own tracking | Walls worse by more than 5 points in two of six homes |

What the runs showed beside the verdict:

- No false match was accepted in B or C. Homes with look-alike rooms or without
  a revisit stayed unchanged.
- In the textured recording of part A, position RMS fell from 24.8 to 10.3 cm. In
  the recording almost without texture only 3 of 38 poses survived. Correction
  cannot repair that.
- In C the position RMS fell in all six corrected homes, for example from 17.1
  to 11.1 cm.

Full results: [signed rules](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8271003735)
and [part C with all three verdicts](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8272630004).

## Why walls got worse on a better path

This was examined after the scores were known. **It explains part C and does not
change any verdict.**

The rule compared a drawn wall with the centre line of the true wall and allowed
15 cm. A camera measures the surface. In the two homes that failed, inner walls
are 30 cm thick, so a perfect surface already lies on the limit.
`tools/evaluation/wall_faces.py` measures the distance to the faces instead:

| Mean share, before → after correction | 5 cm | 10 cm | 15 cm |
| --- | ---: | ---: | ---: |
| C: drawn wall that is correct | 43 → 72% | 78 → 88% | 90 → 94% |
| C: walls found | 45 → 76% | 83 → 92% | 94 → 96% |
| B: drawn wall that is correct | 15 → 24% | 29 → 44% | 39 → 59% |
| B: walls found | 16 → 25% | 31 → 46% | 42 → 61% |

C is the six corrected homes, B the 31 corrected paths of 60. In C no home lost
more than 5 points on any of these measures. In B, two to four paths did, by up to 18
points, so correction can still do harm.

How to read the new measure:

- A drawn line counts as one face. A line along the middle of a thick wall is
  half a thickness wrong.
- "Walls found" needs one face per wall. "Faces found" is the coverage of every
  modelled face, seen by a camera or not, corners included. Which faces a camera
  really saw is not modelled yet.
- All three tolerances are always reported. Limits for a next test must be
  agreed before new homes are drawn.
- Doorways and wall topology are still scored by `plan_score.py`.

The table can be recomputed from the two stored scores. Each output starts with
the hash of its input and holds one row per corrected walk:

```sh
python -m tools.evaluation.wall_faces B-score.json > B-faces.json
python -m tools.evaluation.wall_faces C-score.json > C-faces.json
```

| Input | SHA-256 |
| --- | --- |
| B score | `5eabb734e108d45b349b27ab74e3240d606456dec025a52d2f8f240841097516` |
| C score | `9594c622ddcf7431b30c0bb43f1553047607437b38af2185dd02a5b000cf913c` |

The [per-walk numbers](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8273324018) with
the output hashes are in the issue.

## Rules for the next correction test

**Agreed, but not signed and not run.** A correction that avoids the harm above
comes first. No new home may be drawn before the signed version names the code,
the rooms and every limit. Passing would be a result for simulated homes, not for
phones.

**Which walks count** comes from the true geometry, never from the method.
`tools/evaluation/eligible.py` lists them: at least one pair of pictures, 20
seconds or more apart, in which each shows at least 60% of the other. Its output
and its own code are hashed and signed before any method runs, and no method may
read it. The exact point, depth and pixel rule is in the file.

On the used v3 homes, raw picture matches were right for 48% of the pairs with
60–70% overlap, for 82% above that and for almost none below 30%. All six homes
with a return are listed; the three look-alike homes and the three without a
return are not. The list also names separate returns, more than 20 seconds from
each other. Walks with one and with several are reported separately. Returns can
share their first picture, so they are not independent evidence.

| Measure, over all eligible walks | Large drift, as in B | Small drift, as in C |
| --- | --- | --- |
| Walls found within 10 cm of a face, mean | at least 10 points more | not worse |
| Drawn wall that is correct within 10 cm, mean | not worse | not worse |
| Either one, in any single walk | at most 5 points worse | at most 5 points worse |
| Doorways newly closed | none | none |

- **A walk the method declines counts as no gain.** With large drift, declining
  everything therefore fails. With small drift it can pass: that part shows
  safety, not benefit. The result must say which of the two was shown.
- The share of corrected walks is always reported. There is no minimum, because
  that would reward risky corrections.
- No false match and no match that could not be scored. In the homes named
  beforehand as having no return, no accepted match at all. An ordinary walk
  below 60% overlap may still hold a true return, so a right match there is no
  failure.
- A walk without an accepted match stays byte-identical.
- Path rules stay as in v3. Shares at 5 and 15 cm and every face are reported and
  decide nothing.

```sh
python -m tools.evaluation.eligible HOME... > eligible.json
```

## Joining pieces after tracking breaks

This needs its own test. Agreed so far:

- **Matching pictures alone never join two pieces, however many agree.** If only
  the look-alike room was recorded, every match is wrong and still fits within a
  centimetre (`tools/evaluation/segment_context_stress.py`).
- Evidence from the path must exclude the other plausible places. Being
  consistent with one is not enough.
- A place confirmed by the user is a separate, manual way.
- Otherwise the pieces stay separate, and the person is asked to walk on to a
  corner that looks different.

**Tried and dropped:** asking whether a match would mean looking through a
measured surface. On the used homes it did not separate 51 right from 159 wrong
matches. Look-alike rooms hardly contradict, and depth errors and drift make
right matches contradict too. Script and numbers are
[in the issue](https://github.com/datapagan1/wifi-heatmap/issues/239#issuecomment-8274850867).
